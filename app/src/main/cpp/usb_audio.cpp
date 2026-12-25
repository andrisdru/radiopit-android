// Isochronous PCM streamer for USB audio DACs, driven straight through the kernel's usbfs.
//
// Android hands an app an open file descriptor to /dev/bus/usb/BBB/DDD once the user has granted
// USB permission. The Java API cannot submit isochronous transfers, but the descriptor accepts the
// same ioctls any Linux program uses, so this file does what libusb would do, in ~400 lines:
// keep a ring of isochronous URBs in flight, refill each one as it completes, and (for DACs with
// their own clock) read the explicit feedback endpoint to learn how many samples to send per packet.
//
// Interface claiming, alternate-setting selection and the sample-rate control request are done on
// the Java side (UsbDeviceConnection); this file only moves audio.

#include <jni.h>
#include <android/log.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <poll.h>
#include <unistd.h>
#include <errno.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <stdint.h>
#include <algorithm>
#include <atomic>
#include <mutex>
#include <thread>
#include <vector>
#include <chrono>

#define TAG "UsbAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif

namespace {

constexpr int kUsbSpeedFull = 2;
constexpr int kUrbMillis = 5;          // audio carried by one URB
// How far ahead of the DAC audio is queued. This is the time the sender thread may be late before
// the DAC runs dry and goes silent: starting another app can keep it off the CPU for half a second
// (measured on a phone: 560 ms), which an 80 ms queue could not ride out. The ring is full ahead of
// this and cannot underrun, so the queue is the only thing between a late thread and a gap.
// The price is the same amount of delay: audio already queued plays out after a pause or a station
// change, and a resume is heard that much later.
constexpr int kPipelineMillis = 600;
constexpr int kUrbCount = kPipelineMillis / kUrbMillis; // URBs kept in flight on the data endpoint
constexpr int kLateWarnMillis = 40;    // a completion this long after the last one means the thread stalled
constexpr int kFeedbackUrbCount = 2;
constexpr int kFeedbackPackets = 4;
constexpr size_t kRingBytes = 1 << 20; // 1 MiB: about 3 s of 24-bit stereo at 48 kHz
// Visualizer tap: the mono mix, kept long enough to reach back past the whole URB queue. The tap is
// written when a URB is filled, but the DAC plays that audio kPipelineMillis later, so the
// visualizer reads from where the DAC is, not from the newest sample (see Stream::snapshot).
// 2^18 samples is about 1.4 s at 192 kHz, against a 0.6 s queue; a power of two keeps the index a mask.
constexpr size_t kVizSamples = size_t{1} << 18;

struct UrbBox {
    usbdevfs_urb* urb = nullptr;
    uint8_t* buffer = nullptr;
    bool feedback = false;
    bool submitted = false;
    uint32_t frames = 0;    // real (non-silence) audio frames this URB carries, for latency accounting
    uint64_t vizEnd = 0;    // visualizer samples pushed up to and including this URB's audio
};

usbdevfs_urb* allocUrb(int packets) {
    size_t size = sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * packets;
    auto* urb = static_cast<usbdevfs_urb*>(calloc(1, size));
    return urb;
}

class Stream {
public:
    Stream(int fd, int endpoint, int maxPacket, int interval, int channels, int srcSub, int dstSub,
           int rate, int fbEndpoint, int fbMaxPacket)
        : fd_(fd), ep_(endpoint), maxPacket_(maxPacket), interval_(interval), channels_(channels),
          srcSub_(srcSub), dstSub_(dstSub), rate_(rate), fbEp_(fbEndpoint), fbMax_(fbMaxPacket),
          ring_(kRingBytes) {
        srcFrame_ = channels_ * srcSub_;
        dstFrame_ = channels_ * dstSub_;
    }

    ~Stream() { stop(); }

    bool start() {
        if (running_.load()) return true;

        int speed = ioctl(fd_, USBDEVFS_GET_SPEED);
        highSpeed_ = speed > kUsbSpeedFull;
        // Service interval: bInterval counts frames (1 ms) at full speed, microframes (125 us) otherwise.
        int exp = interval_ > 0 ? interval_ - 1 : 0;
        intervalMicros_ = (highSpeed_ ? 125 : 1000) << exp;
        packetsPerSecond_ = 1000000 / intervalMicros_;
        // Samples per packet in 16.16 fixed point.
        nominal16_ = (static_cast<uint64_t>(rate_) << 16) / packetsPerSecond_;
        feedback16_.store(static_cast<uint32_t>(nominal16_));
        packetsPerUrb_ = std::max(1, (kUrbMillis * 1000) / intervalMicros_);
        phase_ = 0;
        LOGI("start: speed=%d interval=%dus pps=%d rate=%d nominal=%.4f ppu=%d maxPacket=%d fb=0x%02x",
             speed, intervalMicros_, packetsPerSecond_, rate_, nominal16_ / 65536.0,
             packetsPerUrb_, maxPacket_, fbEp_);

        for (int i = 0; i < kUrbCount; i++) {
            UrbBox box;
            box.urb = allocUrb(packetsPerUrb_);
            box.buffer = static_cast<uint8_t*>(calloc(1, static_cast<size_t>(packetsPerUrb_) * maxPacket_));
            if (!box.urb || !box.buffer) return false;
            data_.push_back(box);
        }
        if (fbEp_ != 0) {
            for (int i = 0; i < kFeedbackUrbCount; i++) {
                UrbBox box;
                box.feedback = true;
                box.urb = allocUrb(kFeedbackPackets);
                box.buffer = static_cast<uint8_t*>(calloc(1, static_cast<size_t>(kFeedbackPackets) * fbMax_));
                if (!box.urb || !box.buffer) return false;
                feedbackBoxes_.push_back(box);
            }
        }

        // A restarted stream must not show the previous run's audio until its first URB completes.
        vizPlayed_.store(vizTotal_.load(std::memory_order_relaxed), std::memory_order_release);
        running_.store(true);
        failed_.store(false);
        worker_ = std::thread([this] { run(); });
        return true;
    }

    void stop() {
        running_.store(false);
        if (worker_.joinable()) worker_.join();
        freeUrbs();
    }

    // Producer side. Returns how many source bytes were accepted (whole frames only).
    size_t write(const uint8_t* src, size_t len) {
        std::lock_guard<std::mutex> lock(mutex_);
        size_t free = ring_.size() - size_;
        size_t take = std::min(len, free);
        take -= take % srcFrame_;
        size_t first = std::min(take, ring_.size() - tail_);
        memcpy(ring_.data() + tail_, src, first);
        memcpy(ring_.data(), src + first, take - first);
        tail_ = (tail_ + take) % ring_.size();
        size_ += take;
        return take;
    }

    void setPaused(bool paused) { paused_.store(paused); }

    // Copies the n samples (mono mix, 16-bit) that the DAC has just played, for the on-screen
    // visualizer. Not the newest samples: those were queued up to kPipelineMillis ago and are still
    // waiting in URBs, so the picture would lead the sound by that much. vizPlayed_ is where the last
    // completed URB ended, which is the sample the DAC is on now (the same notion of "played" as
    // positionFrames()). Returns false until n samples have played, or if they have already been
    // overwritten (a queue longer than the tap).
    bool snapshot(int16_t* out, size_t n) {
        std::lock_guard<std::mutex> lock(mutex_);
        const uint64_t end = vizPlayed_.load(std::memory_order_acquire);
        if (n > kVizSamples || end < n) return false;
        const uint64_t first = end - n;
        if (vizTotal_.load(std::memory_order_relaxed) - first > kVizSamples) return false;
        for (size_t i = 0; i < n; i++) out[i] = viz_[(first + i) & (kVizSamples - 1)];
        return true;
    }

    void flush() {
        std::lock_guard<std::mutex> lock(mutex_);
        head_ = tail_ = size_ = 0;
        everFilled_ = false;
        consumedFrames_.store(0);
    }

    // Source bytes not yet played: still in the ring, or already handed to the kernel in a URB.
    size_t buffered() {
        std::lock_guard<std::mutex> lock(mutex_);
        return size_ + static_cast<size_t>(inFlightFrames_.load()) * srcFrame_;
    }

    // Frames that have actually left the phone and are (or soon will be) audible.
    int64_t positionFrames() const {
        int64_t p = consumedFrames_.load() - inFlightFrames_.load();
        return p < 0 ? 0 : p;
    }

    bool failed() const { return failed_.load(); }
    int64_t underruns() const { return underruns_.load(); }

private:
    // --- worker thread ---

    void run() {
        // Best effort; apps are allowed down to -20. Whether it took is logged, because a thread that
        // stayed at normal priority is the first suspect when audio drops as another app starts.
        if (setpriority(PRIO_PROCESS, gettid(), -19) == 0) {
            LOGI("sender thread priority: nice %d", getpriority(PRIO_PROCESS, gettid()));
        } else {
            LOGW("sender thread priority NOT raised (%s); nice stays %d", strerror(errno),
                 getpriority(PRIO_PROCESS, gettid()));
        }

        // Start the feedback endpoint first and give the DAC a moment to report its rate before any
        // audio goes out, the way the kernel's own USB audio driver does. Sending audio blind into a
        // DAC that has not yet reported its clock is a recipe for it staying silent.
        if (!feedbackBoxes_.empty()) {
            for (auto& box : feedbackBoxes_) submitFeedback(box);
            auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(250);
            while (running_.load() && !gotFeedback_.load() &&
                   std::chrono::steady_clock::now() < deadline) {
                struct pollfd pfd = {fd_, POLLOUT, 0};
                poll(&pfd, 1, 10);
                if (!reapCompleted()) return;
            }
            LOGI("feedback %s before start (fb=%.4f)", gotFeedback_.load() ? "received" : "NOT received",
                 feedback16_.load() / 65536.0);
        }
        for (auto& box : data_) fillAndSubmit(box);

        auto lastStats = std::chrono::steady_clock::now();
        while (running_.load()) {
            auto now = std::chrono::steady_clock::now();
            if (now - lastStats > std::chrono::seconds(2)) {
                lastStats = now;
                LOGI("stats: consumed=%lld underruns=%lld fb=%.4f ring=%zu paused=%d peak=%d/32768 maxgap=%dms",
                     static_cast<long long>(consumedFrames_.load()),
                     static_cast<long long>(underruns_.load()), feedback16_.load() / 65536.0,
                     buffered(), paused_.load() ? 1 : 0, peak_.exchange(0), maxGapMs_);
                maxGapMs_ = 0;
            }
            struct pollfd pfd = {fd_, POLLOUT, 0};
            int pr = poll(&pfd, 1, 20);
            if (pr < 0 && errno != EINTR) { fail("poll"); break; }
            if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) { fail("poll revents"); break; }

            if (!reapCompleted()) return;
        }
    }

    // Collects every URB the kernel has finished. False means the stream has failed.
    bool reapCompleted() {
        for (;;) {
            usbdevfs_urb* done = nullptr;
            if (ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done) < 0) {
                if (errno == EAGAIN) return true;
                if (errno == EINTR) continue;
                fail("reap");
                return false;
            }
            handleCompleted(done);
            if (failed_.load()) return false;
        }
    }

    void fail(const char* what) {
        LOGE("stream failed in %s: %s", what, strerror(errno));
        failed_.store(true);
        running_.store(false);
    }

    void handleCompleted(usbdevfs_urb* urb) {
        auto* box = static_cast<UrbBox*>(urb->usercontext);
        box->submitted = false;
        if (urb->status == -ENODEV || urb->status == -ESHUTDOWN || urb->status == -ENOENT) {
            if (!running_.load()) return;
            LOGE("device gone (urb status %d)", urb->status);
            failed_.store(true);
            running_.store(false);
            return;
        }
        if (box->feedback) {
            readFeedback(*box);
            submitFeedback(*box);
        } else {
            noteCompletion();
            inFlightFrames_.fetch_sub(box->frames);
            // This URB has played, so the visualizer may now show everything up to its end. Read
            // before fillAndSubmit() reuses the box and overwrites vizEnd.
            vizPlayed_.store(box->vizEnd, std::memory_order_release);
            fillAndSubmit(*box);
        }
    }

    // URBs complete every kUrbMillis while the thread keeps up, so a long gap since the last one is
    // the thread having been kept off the CPU. The gap is not an underrun (the ring is full) and so
    // shows in no other counter; only a gap longer than kPipelineMillis is audible.
    void noteCompletion() {
        auto now = std::chrono::steady_clock::now();
        if (haveLastDone_) {
            int gap = static_cast<int>(
                std::chrono::duration_cast<std::chrono::milliseconds>(now - lastDone_).count());
            if (gap > maxGapMs_) maxGapMs_ = gap;
            if (gap >= kLateWarnMillis) {
                LOGW("sender thread late: %d ms since the last URB completed (queue holds %d ms)", gap,
                     kPipelineMillis);
            }
        }
        lastDone_ = now;
        haveLastDone_ = true;
    }

    // --- data endpoint ---

    void fillAndSubmit(UrbBox& box) {
        usbdevfs_urb* urb = box.urb;
        urb->type = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint = static_cast<unsigned char>(ep_);
        urb->flags = USBDEVFS_URB_ISO_ASAP;
        urb->buffer = box.buffer;
        urb->number_of_packets = packetsPerUrb_;
        urb->usercontext = &box;
        urb->status = 0;
        urb->error_count = 0;

        const bool paused = paused_.load();
        uint32_t cur = feedback16_.load();
        uint32_t offset = 0;
        uint32_t realFrames = 0;
        uint32_t silentFrames = 0;
        for (int i = 0; i < packetsPerUrb_; i++) {
            phase_ += cur;
            uint32_t n = static_cast<uint32_t>(phase_ >> 16);
            phase_ &= 0xFFFF;
            uint32_t bytes = n * dstFrame_;
            if (bytes > static_cast<uint32_t>(maxPacket_)) {
                n = maxPacket_ / dstFrame_;
                bytes = n * dstFrame_;
            }
            uint8_t* out = box.buffer + offset;
            if (n > 0) {
                if (paused || !pull(out, n)) {
                    memset(out, 0, bytes);
                    silentFrames += n;
                } else {
                    realFrames += n;
                }
            }
            urb->iso_frame_desc[i].length = bytes;
            urb->iso_frame_desc[i].actual_length = 0;
            urb->iso_frame_desc[i].status = 0;
            offset += bytes;
        }
        urb->buffer_length = offset;
        box.frames = realFrames;
        if (silentFrames) pushVizSilence(silentFrames);
        box.vizEnd = vizTotal_.load(std::memory_order_relaxed); // only this thread writes vizTotal_

        consumedFrames_.fetch_add(realFrames);
        inFlightFrames_.fetch_add(realFrames);

        if (ioctl(fd_, USBDEVFS_SUBMITURB, urb) < 0) {
            inFlightFrames_.fetch_sub(realFrames);
            fail("submit");
            return;
        }
        box.submitted = true;
    }

    // Pulls n frames from the ring, widening each sample to the device's subframe size
    // (zero-padded at the low end, so a 16-bit source is still exact in a 24/32-bit slot).
    // Returns false (and consumes nothing) when the ring holds less than n frames: an underrun.
    bool pull(uint8_t* out, uint32_t frames) {
        std::lock_guard<std::mutex> lock(mutex_);
        size_t need = static_cast<size_t>(frames) * srcFrame_;
        if (size_ < need) {
            if (size_ == 0 && !everFilled_) return false;
            underruns_.fetch_add(1);
            return false;
        }
        everFilled_ = true;
        const size_t cap = ring_.size();
        const int pad = dstSub_ - srcSub_;
        size_t total = static_cast<size_t>(frames) * channels_;
        uint8_t* const outStart = out;
        int peak = peak_.load(std::memory_order_relaxed);
        int frameSum = 0;
        int chan = 0;
        for (size_t s = 0; s < total; s++) {
            for (int p = 0; p < pad; p++) *out++ = 0;
            uint8_t tmp[4] = {0, 0, 0, 0};
            for (int b = 0; b < srcSub_; b++) {
                tmp[b] = ring_[head_];
                *out++ = tmp[b];
                head_ = (head_ + 1) % cap;
            }
            // Level of the sample's top 16 bits, for the diagnostics only.
            int v = static_cast<int16_t>(tmp[srcSub_ - 2] | (tmp[srcSub_ - 1] << 8));
            frameSum += v;
            if (++chan == channels_) {
                pushViz(static_cast<int16_t>(frameSum / channels_));
                frameSum = 0;
                chan = 0;
            }
            if (v < 0) v = -v;
            if (v > peak) peak = v;
        }
        peak_.store(peak, std::memory_order_relaxed);
        if (!loggedFirstAudio_ && peak > 0) {
            loggedFirstAudio_ = true;
            char hex[3 * 32 + 1];
            size_t n = std::min<size_t>(32, static_cast<size_t>(out - outStart));
            for (size_t i = 0; i < n; i++) snprintf(hex + i * 3, 4, "%02x ", outStart[i]);
            LOGI("first audio on the wire (src %d B -> slot %d B): %s", srcSub_, dstSub_, hex);
        }
        size_ -= need;
        return true;
    }

    // Caller holds mutex_.
    void pushViz(int16_t v) {
        const uint64_t t = vizTotal_.load(std::memory_order_relaxed);
        viz_[t & (kVizSamples - 1)] = v;
        vizTotal_.store(t + 1, std::memory_order_relaxed);
    }

    // Keeps the visualizer moving to silence while paused or starved, instead of freezing on the
    // last picture.
    void pushVizSilence(uint32_t frames) {
        std::lock_guard<std::mutex> lock(mutex_);
        for (uint32_t i = 0; i < std::min<uint32_t>(frames, kVizSamples); i++) pushViz(0);
    }

    // --- feedback endpoint ---

    void submitFeedback(UrbBox& box) {
        usbdevfs_urb* urb = box.urb;
        urb->type = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint = static_cast<unsigned char>(fbEp_);
        urb->flags = USBDEVFS_URB_ISO_ASAP;
        urb->buffer = box.buffer;
        urb->buffer_length = kFeedbackPackets * fbMax_;
        urb->number_of_packets = kFeedbackPackets;
        urb->usercontext = &box;
        urb->status = 0;
        for (int i = 0; i < kFeedbackPackets; i++) {
            urb->iso_frame_desc[i].length = fbMax_;
            urb->iso_frame_desc[i].actual_length = 0;
            urb->iso_frame_desc[i].status = 0;
        }
        if (ioctl(fd_, USBDEVFS_SUBMITURB, urb) < 0) {
            // Losing feedback only costs clock accuracy; keep streaming at the nominal rate.
            LOGW("feedback submit failed: %s", strerror(errno));
            feedback16_.store(static_cast<uint32_t>(nominal16_));
            return;
        }
        box.submitted = true;
    }

    void readFeedback(UrbBox& box) {
        usbdevfs_urb* urb = box.urb;
        uint32_t offset = 0;
        for (int i = 0; i < urb->number_of_packets; i++) {
            auto& d = urb->iso_frame_desc[i];
            if (d.status == 0 && (d.actual_length == 3 || d.actual_length == 4)) {
                const uint8_t* p = box.buffer + offset;
                uint32_t v = p[0] | (p[1] << 8) | (p[2] << 16);
                if (d.actual_length == 4) v |= static_cast<uint32_t>(p[3]) << 24;
                // 3 bytes = 10.14 samples/frame; 4 bytes = 16.16 samples per (micro)frame.
                uint64_t f16 = d.actual_length == 3 ? (static_cast<uint64_t>(v) << 2) : v;
                // High-speed feedback is per microframe; scale to our (possibly longer) packet.
                if (highSpeed_) f16 <<= (interval_ > 0 ? interval_ - 1 : 0);
                // Ignore garbage: a healthy clock is within a few percent of nominal.
                if (f16 > nominal16_ * 9 / 10 && f16 < nominal16_ * 11 / 10) {
                    feedback16_.store(static_cast<uint32_t>(f16));
                    gotFeedback_.store(true);
                }
            }
            offset += fbMax_;
        }
    }

    void freeUrbs() {
        if (data_.empty() && feedbackBoxes_.empty()) return;
        // Cancel what the kernel still owns, then collect every URB before freeing its memory:
        // the kernel writes results back into the URB when it is reaped.
        int pending = 0;
        for (auto* list : {&data_, &feedbackBoxes_}) {
            for (auto& box : *list) {
                if (!box.submitted) continue;
                ioctl(fd_, USBDEVFS_DISCARDURB, box.urb);
                pending++;
            }
        }
        auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(500);
        while (pending > 0 && std::chrono::steady_clock::now() < deadline) {
            usbdevfs_urb* done = nullptr;
            if (ioctl(fd_, USBDEVFS_REAPURBNDELAY, &done) == 0) {
                pending--;
            } else if (errno == EAGAIN) {
                usleep(2000);
            } else if (errno != EINTR) {
                break;
            }
        }
        if (pending > 0) {
            // The device is wedged and the kernel may still write into these. A small leak is
            // better than a use-after-free; the fd closing will cancel them for good.
            LOGE("%d URBs never came back; leaking their memory", pending);
        } else {
            for (auto* list : {&data_, &feedbackBoxes_}) {
                for (auto& box : *list) { free(box.urb); free(box.buffer); }
            }
        }
        data_.clear();
        feedbackBoxes_.clear();
        inFlightFrames_.store(0);
    }

    const int fd_, ep_, maxPacket_, interval_, channels_, srcSub_, dstSub_, rate_, fbEp_, fbMax_;
    int srcFrame_ = 0, dstFrame_ = 0;

    bool highSpeed_ = true;
    int intervalMicros_ = 125, packetsPerSecond_ = 8000, packetsPerUrb_ = 40;
    uint64_t nominal16_ = 0;
    uint64_t phase_ = 0;
    std::atomic<uint32_t> feedback16_{0};
    std::atomic<bool> gotFeedback_{false};

    std::vector<UrbBox> data_;
    std::vector<UrbBox> feedbackBoxes_;

    std::mutex mutex_;
    std::vector<uint8_t> ring_;
    size_t head_ = 0, tail_ = 0, size_ = 0;
    bool everFilled_ = false;

    std::atomic<bool> running_{false};
    std::atomic<bool> failed_{false};
    std::atomic<bool> paused_{false};
    std::atomic<int64_t> consumedFrames_{0};
    std::atomic<int64_t> inFlightFrames_{0};
    std::atomic<int64_t> underruns_{0};
    std::atomic<int> peak_{0};
    // Visualizer tap. viz_ is a ring indexed by a running sample count: vizTotal_ is how many samples
    // were ever pushed (written under mutex_ by the sender thread), vizPlayed_ how many of them the
    // DAC has played (the end of the last completed URB). The picture shows the latter.
    int16_t viz_[kVizSamples] = {};
    std::atomic<uint64_t> vizTotal_{0};
    std::atomic<uint64_t> vizPlayed_{0};
    bool loggedFirstAudio_ = false;
    // Sender-thread stall tracking; touched only by the worker thread.
    std::chrono::steady_clock::time_point lastDone_;
    bool haveLastDone_ = false;
    int maxGapMs_ = 0;
    std::thread worker_;
};

Stream* from(jlong h) { return reinterpret_cast<Stream*>(h); }

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeCreate(JNIEnv*, jobject, jint fd, jint endpoint, jint maxPacket,
                                                jint interval, jint channels, jint srcSub, jint dstSub,
                                                jint rate, jint fbEndpoint, jint fbMaxPacket) {
    if (channels <= 0 || srcSub <= 0 || dstSub < srcSub || rate <= 0 || maxPacket <= 0) return 0;
    return reinterpret_cast<jlong>(new Stream(fd, endpoint, maxPacket, interval, channels, srcSub, dstSub,
                                              rate, fbEndpoint, fbMaxPacket));
}

JNIEXPORT jboolean JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeStart(JNIEnv*, jobject, jlong h) {
    return from(h)->start();
}

JNIEXPORT void JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeStop(JNIEnv*, jobject, jlong h) {
    from(h)->stop();
}

JNIEXPORT void JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeDestroy(JNIEnv*, jobject, jlong h) {
    delete from(h);
}

JNIEXPORT jint JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeWrite(JNIEnv* env, jobject, jlong h, jobject buffer, jint offset,
                                               jint length) {
    auto* base = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (!base || length <= 0) return 0;
    return static_cast<jint>(from(h)->write(base + offset, static_cast<size_t>(length)));
}

JNIEXPORT void JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeSetPaused(JNIEnv*, jobject, jlong h, jboolean paused) {
    from(h)->setPaused(paused);
}

JNIEXPORT void JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeFlush(JNIEnv*, jobject, jlong h) {
    from(h)->flush();
}

JNIEXPORT jboolean JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeSnapshot(JNIEnv* env, jobject, jlong h, jshortArray out) {
    jsize n = env->GetArrayLength(out);
    std::vector<int16_t> tmp(static_cast<size_t>(n));
    if (!from(h)->snapshot(tmp.data(), static_cast<size_t>(n))) return JNI_FALSE;
    env->SetShortArrayRegion(out, 0, n, tmp.data());
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeBuffered(JNIEnv*, jobject, jlong h) {
    return static_cast<jint>(from(h)->buffered());
}

JNIEXPORT jlong JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativePositionFrames(JNIEnv*, jobject, jlong h) {
    return from(h)->positionFrames();
}

JNIEXPORT jboolean JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeFailed(JNIEnv*, jobject, jlong h) {
    return from(h)->failed();
}

JNIEXPORT jlong JNICALL
Java_com_radiopit_usb_UsbIsoStream_nativeUnderruns(JNIEnv*, jobject, jlong h) {
    return from(h)->underruns();
}

} // extern "C"

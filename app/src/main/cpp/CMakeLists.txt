cmake_minimum_required(VERSION 3.18.1)
project(radiopit_usb)

add_library(radiopit_usb SHARED usb_audio.cpp)

find_library(log-lib log)
target_link_libraries(radiopit_usb ${log-lib})

# Android 15 devices may use 16 KB pages; the linker must align segments accordingly.
target_link_options(radiopit_usb PRIVATE "-Wl,-z,max-page-size=16384")

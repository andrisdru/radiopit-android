package com.radiopit.data.feedback

import com.radiopit.data.model.FeedbackPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeBackend : FeedbackBackend {
    var prompt: FeedbackPrompt? = FeedbackPrompt(show = true, title = "Hi", text = "What is missing?")
    var reachable = true
    var problem: String? = null
    var gate: CompletableDeferred<Unit>? = null
    val calls = mutableListOf<String>()

    override suspend fun prompt(): Result<FeedbackPrompt> {
        calls += "prompt"
        gate?.await()
        return prompt?.let { Result.success(it) } ?: Result.failure(IllegalStateException("Server error: 404"))
    }

    override suspend fun answer(answer: String): Result<Unit> {
        calls += answer
        return if (reachable) Result.success(Unit) else Result.failure(IllegalStateException("no network"))
    }

    override suspend fun send(text: String, email: String, via: String): Result<Unit> {
        calls += "send:$via:$text:$email"
        gate?.await()
        return problem?.let { Result.failure(IllegalStateException(it)) } ?: Result.success(Unit)
    }
}

/** When the app may ask. Who may be asked is the server's business. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedbackPrompterTest {
    private val backend = FakeBackend()

    private fun TestScope.prompter() = FeedbackPrompter(this, backend)

    @Test
    fun `due after three minutes of listening, not before`() = runTest {
        val p = prompter()
        repeat(17) { p.listened(10_000) }
        assertFalse(p.state.value.due)
        p.ask()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), backend.calls)
        p.listened(10_000)
        assertTrue(p.state.value.due)
    }

    @Test
    fun `asks once per start and tells the server before showing the card`() = runTest {
        val p = prompter()
        p.listened(180_000)
        p.ask()
        advanceUntilIdle()
        assertEquals("Hi", p.state.value.card?.title)
        p.later()
        p.listened(900_000)
        p.ask()
        advanceUntilIdle()
        assertNull(p.state.value.card)
        assertEquals(listOf("prompt", "shown"), backend.calls)
    }

    @Test
    fun `no card when the server says no or cannot be told it was shown`() = runTest {
        backend.prompt = null
        val refused = prompter()
        refused.listened(180_000)
        refused.ask()
        advanceUntilIdle()
        assertNull(refused.state.value.card)
        assertEquals(listOf("prompt"), backend.calls)

        backend.prompt = FeedbackPrompt(show = false)
        val notNow = prompter()
        notNow.listened(180_000)
        notNow.ask()
        advanceUntilIdle()
        assertNull(notNow.state.value.card)
        assertEquals(listOf("prompt", "prompt"), backend.calls)

        backend.prompt = FeedbackPrompt(true, "Hi", "?")
        backend.reachable = false
        val offline = prompter()
        offline.listened(180_000)
        offline.ask()
        advanceUntilIdle()
        assertNull(offline.state.value.card)
    }

    @Test
    fun `never is told to the server`() = runTest {
        val p = prompter()
        p.listened(180_000)
        p.ask()
        advanceUntilIdle()
        p.never()
        assertNull(p.state.value.card)
        advanceUntilIdle()
        assertEquals("never", backend.calls.last())
    }

    @Test
    fun `writing from the menu means no question afterwards`() = runTest {
        val p = prompter()
        p.openForm(FeedbackPrompter.VIA_MENU)
        p.send("More jazz", " me@example.org ") {}
        advanceUntilIdle()
        assertEquals(listOf("send:menu:More jazz:me@example.org"), backend.calls)
        assertFalse(p.state.value.formOpen)
        assertEquals(1, p.state.value.sent)
        p.listened(900_000)
        assertFalse(p.state.value.due)
    }

    @Test
    fun `a card does not appear over a form opened while the server was thinking`() = runTest {
        backend.gate = CompletableDeferred()
        val p = prompter()
        p.listened(180_000)
        p.ask()
        testScheduler.runCurrent()
        p.openForm(FeedbackPrompter.VIA_MENU)
        backend.gate!!.complete(Unit)
        advanceUntilIdle()
        assertNull(p.state.value.card)
        assertTrue(p.state.value.formOpen)
    }

    @Test
    fun `a failed send keeps the form open with the reason, and blank or double sends do nothing`() = runTest {
        val p = prompter()
        var sent = 0
        p.openForm(FeedbackPrompter.VIA_CARD)
        p.send("  ", "") { sent++ }
        assertEquals("Write a few words first.", p.state.value.error)
        backend.problem = "Try again tomorrow."
        backend.gate = CompletableDeferred()
        p.send("Hi", "") { sent++ }
        testScheduler.runCurrent()
        p.send("Hi", "") { sent++ }
        backend.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("send:card:Hi:"), backend.calls)
        assertEquals("Try again tomorrow.", p.state.value.error)
        assertTrue(p.state.value.formOpen)
        assertEquals(0, sent)
    }

    @Test
    fun `the form cannot be closed while a message is on its way, so a failure is seen`() = runTest {
        val p = prompter()
        p.openForm(FeedbackPrompter.VIA_MENU)
        backend.problem = "No luck."
        backend.gate = CompletableDeferred()
        p.send("Hi", "") {}
        testScheduler.runCurrent()
        p.closeForm()
        assertTrue(p.state.value.formOpen)
        backend.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("No luck.", p.state.value.error)
        p.closeForm()
        assertFalse(p.state.value.formOpen)
    }

    @Test
    fun `logging out forgets everything, a question on its way included`() = runTest {
        backend.gate = CompletableDeferred()
        val p = prompter()
        p.listened(180_000)
        p.ask()
        testScheduler.runCurrent()
        p.reset()
        backend.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(FeedbackState(), p.state.value)
        assertEquals(listOf("prompt"), backend.calls)
        p.listened(170_000)
        assertFalse(p.state.value.due)
    }
}

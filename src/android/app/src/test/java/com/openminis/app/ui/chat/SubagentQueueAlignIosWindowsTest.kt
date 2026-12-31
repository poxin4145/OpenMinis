package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import com.openminis.app.agent.jobs.AgentCallback
import com.openminis.app.scheduled.ScheduledTaskMarker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [FIX-261127-ANDROID-ALIGN] Android's sub agent queue matches iOS
 * (3e943cb89) and Windows (0062e8fc3) on the three points that can differ:
 * the hidden resume nudge, the reminder after inserted results, and which
 * prompts a user follow-up takes along. Where the iOS / Windows sources are in
 * this checkout, the texts are compared against them directly.
 */
class SubagentQueueAlignIosWindowsTest {

    // ── fixtures: the scenario names of iOS SubAgentToolGapTests ─────────

    private fun cb(id: String, kind: AgentCallback.Kind) = QueuedPrompt(
        id = id,
        text = AgentCallback(kind = kind, jobId = "j$id", childSessionId = "s$id", title = "T$id", status = "done", body = "b$id").xml,
        origin = QueuedPromptOrigin.PROGRAMMATIC,
    )
    private fun result(id: String) = cb(id, AgentCallback.Kind.FINISHED)
    private fun progress(id: String) = cb(id, AgentCallback.Kind.PROGRESS)
    private fun expiring(id: String) = cb(id, AgentCallback.Kind.EXPIRING)
    private fun user(id: String) = QueuedPrompt(id = id, text = "u$id", origin = QueuedPromptOrigin.USER)
    private fun fire(id: String, task: String) = QueuedPrompt(
        id = id, text = ScheduledTaskMarker(task, "L", null, "p").xml,
        origin = QueuedPromptOrigin.PROGRAMMATIC, scheduledTaskId = task,
    )
    private fun gap(vararg q: QueuedPrompt) = QueuedPromptBatching.nextInsertBatch(q.toList()).map { it.id }
    private fun end(vararg q: QueuedPrompt) = QueuedPromptBatching.nextDrainBatch(q.toList()).map { it.id }

    // ── 3. batches: the same scenarios, the same answers ────────────────

    @Test fun `tool gap scenarios give the iOS and Windows answers`() {
        assertEquals("gapResults", listOf("r1", "r2"), gap(result("r1"), result("r2")))
        assertEquals("gapProgressOnly", emptyList<String>(), gap(progress("p1"), expiring("e1")))
        assertEquals("gapResultLeavesProgress", listOf("r1"), gap(progress("p1"), result("r1"), progress("p2")))
        assertEquals("gapResultThenUser", listOf("r1", "u1"), gap(result("r1"), user("u1")))
        assertEquals("gapUserProgressResult", listOf("u1", "r1"), gap(user("u1"), progress("p1"), result("r1")))
        assertEquals("gapFireThenResult", listOf("r1"), gap(fire("a1", "A"), result("r1"), fire("b1", "B")))
        assertEquals("gapFireAlone", listOf("a1"), gap(fire("a1", "A"), progress("p1")))
    }

    @Test fun `turn end scenarios give the iOS and Windows answers`() {
        assertEquals("endFireThenResult", listOf("r1"), end(fire("a1", "A"), result("r1")))
        assertEquals("endFireThenProgress", listOf("a1"), end(fire("a1", "A"), progress("p1")))
        assertEquals("endMixed", listOf("r1", "p1", "u1"), end(result("r1"), progress("p1"), user("u1"), fire("a1", "A")))
    }

    @Test fun `a user batch keeps queue order and never takes a fire`() {
        assertEquals(listOf("r1", "u1", "r2", "u2"),
            gap(result("r1"), fire("a1", "A"), user("u1"), progress("p1"), result("r2"), user("u2")))
        assertEquals(QueuedPromptBatching.InsertKind.USER,
            QueuedPromptBatching.insertKind(QueuedPromptBatching.nextInsertBatch(listOf(result("r1"), user("u1")))))
        assertEquals(QueuedPromptBatching.InsertKind.CALLBACKS,
            QueuedPromptBatching.insertKind(QueuedPromptBatching.nextInsertBatch(listOf(result("r1"), progress("p1")))))
    }

    // ── 2. the reminder after inserted results ──────────────────────────

    @Test fun `the insert reminder is the iOS and Windows text, singular and plural`() {
        assertEquals(
            "<system-reminder>A sub agent's result arrived and was inserted here — not your last tool result, " +
                "not a user request. Use it where relevant, then resume your unfinished prior task.</system-reminder>",
            ChatMessage.subAgentResultInsertReminder(1),
        )
        assertEquals(
            "<system-reminder>3 sub agents' results arrived and were inserted here — not your last tool result, " +
                "not a user request. Use them where relevant, then resume your unfinished prior task.</system-reminder>",
            ChatMessage.subAgentResultInsertReminder(3),
        )
    }

    @Test fun `results alone get the count-aware reminder, not the interrupt note`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("insertKind == QueuedPromptBatching.InsertKind.CALLBACKS -> ChatMessage.subAgentResultInsertReminder(queued.size)"))
    }

    // ── 1. the hidden resume nudge ──────────────────────────────────────

    @Test fun `the resume nudge is the iOS and Windows text and is hidden`() {
        val expected = "<system-reminder>The sub agent results above have been taken in. If the task you were " +
            "working on before they arrived is not finished yet, continue it now from where you left off; if it " +
            "is already complete, reply briefly and stop.</system-reminder>"
        assertEquals(expected, ChatMessage.SUBAGENT_RESUME_NUDGE_TEXT)
        assertTrue(ChatMessage.isInternalUserNudgeText(expected))
        assertTrue("trimmed like iOS", ChatMessage.isInternalUserNudgeText("\n $expected \n"))
        assertFalse("a reminder with more text is not the nudge", ChatMessage.isInternalUserNudgeText("$expected x"))
        assertEquals(6, ChatMessage.INTERNAL_USER_NUDGE_TEXTS.size)
        assertEquals(ChatMessage.SUBAGENT_RESUME_NUDGE_TEXT, ChatMessage.INTERNAL_USER_NUDGE_TEXTS[5])
        assertEquals(ChatMessage.SCHEDULED_RESUME_NUDGE_TEXT, ChatMessage.INTERNAL_USER_NUDGE_TEXTS[0])
    }

    @Test fun `a synced nudge row never becomes a bubble`() {
        for (t in ChatMessage.INTERNAL_USER_NUDGE_TEXTS) {
            assertTrue(t, ChatMessage(id = "x", role = "user", content = t).isInternalBridge)
            // An assistant row with the same text is not hidden by this rule.
            assertFalse(ChatMessage(id = "y", role = "assistant", content = t).isInternalBridge)
        }
        assertFalse(ChatMessage(id = "z", role = "user", content = "hello").isInternalBridge)
        // The load path drops it by exact text, before the reminder strip.
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val load = vm.substringAfter("val raw = obj.optString(\"value\", \"\")")
        assertTrue(load.indexOf("if (entity.role == \"user\" && ChatMessage.isInternalUserNudgeText(raw)) continue") in 0 until
            load.indexOf("stripAttachedFilesXml(stripSystemReminders(raw))"))
        // The UI sink filters isInternalBridge.
        assertTrue(vm.contains("raw.filterNot { it.isInternalBridge }"))
    }

}

package com.nayem.liveagent.agent

import com.nayem.liveagent.data.PlanStep
import com.nayem.liveagent.data.TaskPlan

/**
 * FastParser — rule-based command parser (v1.3.0 Worker Agent).
 *
 * Simple, unambiguous commands become a plan instantly, skipping the
 * planner-model call entirely (the biggest avoidable delay in v1.2.0).
 * Anything ambiguous, composite, or risky returns null and the caller
 * falls back to AgentOrchestrator.buildPlan (keyword routing, then the
 * planner model). Risky actions (call / SMS / shell / delete / payment)
 * are NEVER fast-parsed: they always take the orchestrator path so the
 * confirmation rules apply exactly as before.
 *
 * Pure Kotlin, no Android APIs — unit-testable on the JVM.
 */
object FastParser {

    /** Tools that never touch the screen and may run in parallel. */
    val NON_SCREEN_TOOLS = setOf("speak", "file_note", "timer", "mcp_call")

    /** True when any step in [plan] needs the phone screen (serial execution). */
    fun planNeedsScreen(plan: TaskPlan): Boolean =
        plan.steps.any { it.tool !in NON_SCREEN_TOOLS }

    /**
     * Rough pre-plan classification for queue scheduling: only clearly
     * non-screen instructions (pure research / answer / file note / timer
     * with no app/screen words) may run in parallel. Everything else is
     * treated as screen work and runs serially — the safe default.
     */
    fun instructionNeedsScreen(instruction: String): Boolean {
        val g = instruction.lowercase()
        val screenWords = listOf(
            "open", "play", "tap", "click", "scroll", "youtube", "chrome",
            "keep", "notepad", "app", "screen", "type", "back", "home",
            "খোল", "খুল", "চালা", "স্ক্রিন"
        )
        if (screenWords.any { g.contains(it) }) return true
        val nonScreenWords = listOf(
            "research", "explain", "what is", "tell me", "summarise",
            "summarize", "timer", "remind", "note down", "save a note"
        )
        return nonScreenWords.none { g.contains(it) }
    }

    /** Parse [instruction] into a plan, or null when it is not a simple command. */
    fun parse(instruction: String): TaskPlan? {
        val goal = instruction.trim()
        if (goal.isBlank()) return null
        val g = goal.lowercase()

        // Never fast-parse risky or composite work.
        val riskyWords = listOf(
            "call ", "sms", "message", "whatsapp", "telegram", "delete",
            "termux", "terminal", "command", "pay", "send"
        )
        if (riskyWords.any { g.contains(it) }) return null
        val composite = (g.contains("research") || g.contains("search")) &&
            (g.contains("note") || g.contains("keep") || g.contains("write"))
        if (composite) return null

        // --- Screen navigation (exact, short commands) ---
        when {
            g in setOf("back", "go back", "press back") ->
                return plan(goal, PlanStep("Press back", "screen_press", mapOf("action" to "back")))
            g in setOf("home", "go home", "press home") ->
                return plan(goal, PlanStep("Go home", "screen_press", mapOf("action" to "home")))
            g in setOf("recents", "recent apps", "show recents") ->
                return plan(goal, PlanStep("Show recent apps", "screen_press", mapOf("action" to "recents")))
            g in setOf("scroll down", "scroll") ->
                return plan(goal, PlanStep("Scroll down", "screen_scroll", mapOf("direction" to "down")))
            g == "scroll up" ->
                return plan(goal, PlanStep("Scroll up", "screen_scroll", mapOf("direction" to "up")))
            g in setOf("lock screen", "lock the screen", "screen off", "turn off the screen") ->
                return plan(goal, PlanStep("Lock the screen", "lock_screen"))
            g in setOf("volume up", "turn volume up", "increase volume") ->
                return plan(goal, PlanStep("Volume up", "screen_volume", mapOf("direction" to "up")))
            g in setOf("volume down", "turn volume down", "decrease volume") ->
                return plan(goal, PlanStep("Volume down", "screen_volume", mapOf("direction" to "down")))
        }

        // --- Tap / type by visible text ---
        Regex("^(?:tap|click)(?: on)?\\s+(.+)$").find(g)?.let { m ->
            val target = goal.substring(goal.length - m.groupValues[1].length).trim()
                .trim('"', '\'', '.')
            if (target.isNotBlank()) {
                return plan(goal, PlanStep("Tap \"$target\"", "a11y_tap", mapOf("text" to target)))
            }
        }
        Regex("^type\\s+(.+)$").find(g)?.let { m ->
            val text = goal.substring(goal.length - m.groupValues[1].length).trim()
            if (text.isNotBlank()) {
                return plan(goal, PlanStep("Type the text", "a11y_type", mapOf("text" to text)))
            }
        }

        // --- Timer (no YouTube/screen part) ---
        val timerMinutes = Regex("(\\d+)\\s*(?:min|minute)").find(g)?.groupValues?.get(1)?.toIntOrNull()
        if (timerMinutes != null && !g.contains("youtube") && !g.contains("play") &&
            (g.contains("timer") || g.contains("remind") || g.contains("stop") || g.contains("lock"))
        ) {
            val lock = g.contains("lock") || g.contains("screen off")
            return plan(
                goal,
                PlanStep(
                    "Register a $timerMinutes-minute timer", "timer",
                    mapOf("minutes" to timerMinutes.toString(), "lock" to lock.toString())
                )
            )
        }

        // --- Play on YouTube (intent search + tap result + verify) ---
        Regex("^play\\s+(.+?)(?:\\s+on youtube)?$").find(g)?.let { m ->
            val query = goal.substring(5).substringBefore(" on YouTube", goal.substring(5))
                .substringBefore(" on youtube").trim().trim('"', '\'')
            if (query.isNotBlank() && !query.contains(" and ")) {
                return TaskPlan(
                    goal,
                    listOf(
                        PlanStep("Open YouTube search for \"$query\"", "intent_youtube", mapOf("query" to query)),
                        PlanStep("Tap the matching result", "a11y_tap", mapOf("text" to query)),
                        PlanStep("Verify playback started", "verify_media")
                    )
                )
            }
        }

        // --- Web search in Chrome (intent only, no research round-trip) ---
        Regex("^(?:search(?: for)?|google)\\s+(.+?)(?:\\s+in chrome)?$").find(g)?.let { m ->
            val query = m.groupValues[1].trim()
            if (query.isNotBlank()) {
                val display = goal.substring(goal.length - query.length).trim()
                return plan(
                    goal,
                    PlanStep("Search Chrome for \"$display\"", "intent_chrome", mapOf("query" to display))
                )
            }
        }

        // --- Pure research / answer (non-screen, parallel-safe) ---
        Regex("^research\\s+(.+)$").find(g)?.let { m ->
            val topic = goal.substring(goal.length - m.groupValues[1].length).trim()
            if (topic.isNotBlank()) {
                return plan(
                    goal,
                    PlanStep(
                        "Research \"$topic\" with search grounding", "speak",
                        mapOf("prompt" to "Research $topic and list the key points as short bullet lines")
                    )
                )
            }
        }

        // --- File note (non-screen, parallel-safe) ---
        Regex("^(?:note down|save a note|make a note)(?:\\s+that)?\\s*:?\\s*(.+)$").find(g)?.let { m ->
            val text = goal.substring(goal.length - m.groupValues[1].length).trim()
            if (text.isNotBlank()) {
                return plan(
                    goal,
                    PlanStep("Save the note to a file", "file_note", mapOf("title" to "note", "text" to text))
                )
            }
        }

        // --- Open an app by name ---
        Regex("^open\\s+(.+)$").find(g)?.let { m ->
            val app = goal.substring(goal.length - m.groupValues[1].length).trim()
                .removeSuffix(" app").trim()
            if (app.isNotBlank() && !app.contains(" and ") && app.split(" ").size <= 4) {
                return when {
                    app.equals("keep", true) || app.equals("google keep", true) ->
                        plan(goal, PlanStep("Open Google Keep", "intent_keep"))
                    app.equals("notes", true) || app.equals("notepad", true) ||
                        app.equals("note", true) ->
                        plan(goal, PlanStep("Open the note app", "intent_note"))
                    else ->
                        plan(goal, PlanStep("Open $app", "intent_app", mapOf("name" to app)))
                }
            }
        }

        return null
    }

    private fun plan(goal: String, vararg steps: PlanStep): TaskPlan =
        TaskPlan(goal, steps.toList())
}

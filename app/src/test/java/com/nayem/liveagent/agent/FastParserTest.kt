package com.nayem.liveagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the Worker Agent fast-path rule parser (v1.3.0). */
class FastParserTest {

    @Test
    fun openAppSkipsPlanner() {
        val plan = FastParser.parse("Open Chrome")!!
        assertEquals(1, plan.steps.size)
        assertEquals("intent_app", plan.steps[0].tool)
        assertEquals("Chrome", plan.steps[0].args["name"])
        assertTrue(FastParser.planNeedsScreen(plan))
    }

    @Test
    fun navigationCommands() {
        assertEquals("screen_press", FastParser.parse("go back")!!.steps[0].tool)
        assertEquals("back", FastParser.parse("go back")!!.steps[0].args["action"])
        assertEquals("screen_scroll", FastParser.parse("scroll down")!!.steps[0].tool)
        assertEquals("lock_screen", FastParser.parse("lock the screen")!!.steps[0].tool)
    }

    @Test
    fun playOnYouTube() {
        val plan = FastParser.parse("Play relaxing music on YouTube")!!
        assertEquals(listOf("intent_youtube", "a11y_tap", "verify_media"),
            plan.steps.map { it.tool })
        assertEquals("relaxing music", plan.steps[0].args["query"])
    }

    @Test
    fun researchIsNonScreen() {
        val plan = FastParser.parse("Research artificial intelligence")!!
        assertEquals("speak", plan.steps[0].tool)
        assertFalse(FastParser.planNeedsScreen(plan))
        assertFalse(FastParser.instructionNeedsScreen("Research artificial intelligence"))
    }

    @Test
    fun timerIsNonScreen() {
        val plan = FastParser.parse("Set a timer for 10 minutes")!!
        assertEquals("timer", plan.steps[0].tool)
        assertEquals("10", plan.steps[0].args["minutes"])
        assertFalse(FastParser.planNeedsScreen(plan))
    }

    @Test
    fun riskyAndCompositeFallBackToOrchestrator() {
        assertNull(FastParser.parse("Call mum"))
        assertNull(FastParser.parse("Run ls in Termux"))
        assertNull(FastParser.parse("Send a message to Rahim"))
        assertNull(FastParser.parse(
            "Open Chrome, research AI, note the key points and send it to me"))
        assertNull(FastParser.parse("What is the weather like today"))
    }

    @Test
    fun tapByText() {
        val plan = FastParser.parse("Tap Settings")!!
        assertEquals("a11y_tap", plan.steps[0].tool)
        assertEquals("Settings", plan.steps[0].args["text"])
    }
}

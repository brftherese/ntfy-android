package io.heckel.ntfy.talk

import org.junit.Assert.*
import org.junit.Test

class TalkLogicTest {
    @Test fun frameHasMicThenDownsampledReference() {
        val b = TalkFrame.pack(ShortArray(512) { it.toShort() }, ShortArray(768) { (it * 2).toShort() })
        assertEquals(2048, b.size)
        assertEquals(0, b[0].toInt()); assertEquals(1, b[2].toInt())
        assertEquals(0, b[1024].toInt()); assertEquals(3, b[1026].toInt())
    }
    @Test fun eventsFlushHangupAndIgnoreUnknown() {
        var flushed = 0; val m = TalkMachine { flushed++ }
        m.event(TalkEventParser.parse("{\"type\":\"stop\"}")!!)
        m.event(TalkEventParser.parse("{\"type\":\"wat\"}")!!)
        assertEquals(1, flushed)
        m.event(TalkEventParser.parse("{\"type\":\"hangup\"}")!!)
        assertTrue(m.ended)
    }
    @Test fun pillStateText() {
        assertEquals("Listening\nhello", TalkUiState(TalkState.LISTENING, caller = "hello").text())
        assertEquals("Talk", TalkUiState().text())
    }
    @Test fun cardsAreQuietDuringTalkExceptMaxSound() {
        TalkPolicy.live = true
        assertFalse(TalkPolicy.maySpeakOrListen()); assertFalse(TalkPolicy.mayAlert(4)); assertTrue(TalkPolicy.mayAlert(5))
        TalkPolicy.live = false
    }
    @Test fun playerPushEndsLiveTalk() {
        TalkPolicy.live = false
        assertFalse(TalkPolicy.shouldEndForPlayer())
        TalkPolicy.live = true
        assertTrue(TalkPolicy.shouldEndForPlayer())
        TalkPolicy.live = false
    }
    @Test fun musicAndBooksEndTalkButDirectionsAndNotificationsDoNot() {
        org.junit.Assert.assertTrue(TalkPolicy.endsTalk(1))   // USAGE_MEDIA: ElevenReader, Qobuz, YouTube
        org.junit.Assert.assertTrue(TalkPolicy.endsTalk(14))  // USAGE_GAME
        listOf(0, 2, 5, 6, 12, 16).forEach { org.junit.Assert.assertFalse("usage $it", TalkPolicy.endsTalk(it)) }
    }
    @Test fun chimesAreShortAndQuiet() {
        for (pcm in listOf(TalkChime.ready(), TalkChime.ended())) {
            val seconds = pcm.size / 2.0 / TalkChime.RATE
            org.junit.Assert.assertTrue("brief: $seconds s", seconds in 0.15..0.3)
            val peak = (0 until pcm.size / 2).maxOf { kotlin.math.abs(((pcm[it * 2].toInt() and 255) or (pcm[it * 2 + 1].toInt() shl 8)).toShort().toInt()) }
            org.junit.Assert.assertTrue("not loud: $peak", peak in 3000..8000)
        }
    }
}

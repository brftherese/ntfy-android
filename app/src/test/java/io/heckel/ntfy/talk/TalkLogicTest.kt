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
    @Test fun aDroppedTalkRetriesWithBackoffForNinetySeconds() {
        org.junit.Assert.assertEquals(listOf(500L, 1000L, 2000L, 4000L, 5000L, 5000L), (0..5).map { TalkPolicy.reconnectDelay(it, 1_000)!! })
        org.junit.Assert.assertNotNull(TalkPolicy.reconnectDelay(20, 89_999))
        org.junit.Assert.assertNull(TalkPolicy.reconnectDelay(20, 90_000))
    }
    @Test fun carAndHeadsetAreCallDevices() {
        org.junit.Assert.assertTrue(TalkPolicy.callDevice(7))   // TYPE_BLUETOOTH_SCO
        org.junit.Assert.assertTrue(TalkPolicy.callDevice(26))  // TYPE_BLE_HEADSET
        listOf(1, 2, 8, 3, 22).forEach { org.junit.Assert.assertFalse("type $it", TalkPolicy.callDevice(it)) }  // earpiece, speaker, A2DP, wired, USB
    }
    @Test fun carsAreToldFromHeadsets() {
        listOf("TOYOTA Corolla", "SYNC", "Uconnect 1234", "My Car", "Honda HFT").forEach { org.junit.Assert.assertTrue(it, TalkPolicy.isCar(it)) }
        listOf("Pixel Buds Pro 2", "Galaxy Buds", "AirPods", "Bose QC45", "Jabra Elite", null, "Scarlett").forEach { org.junit.Assert.assertFalse("$it", TalkPolicy.isCar(it)) }
    }
    @Test fun inTheCarTheMicrophoneWaitsForHerToFinish() {
        org.junit.Assert.assertTrue(TalkPolicy.carMuted(true, 0))
        org.junit.Assert.assertTrue(TalkPolicy.carMuted(true, 599))
        org.junit.Assert.assertFalse(TalkPolicy.carMuted(true, 600))
        org.junit.Assert.assertFalse("off the car: barge-in as before", TalkPolicy.carMuted(false, 0))
    }
    @Test fun chimesAreShortAndClear() {
        for (pcm in listOf(TalkChime.ready(), TalkChime.ended())) {
            val seconds = pcm.size / 2.0 / TalkChime.RATE
            org.junit.Assert.assertTrue("brief: $seconds s", seconds in 0.15..0.3)
            val peak = (0 until pcm.size / 2).maxOf { kotlin.math.abs(((pcm[it * 2].toInt() and 255) or (pcm[it * 2 + 1].toInt() shl 8)).toShort().toInt()) }
            org.junit.Assert.assertTrue("clear, not clipped: $peak", peak in 15000..24000)
        }
    }
}

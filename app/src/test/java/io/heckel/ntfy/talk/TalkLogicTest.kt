package io.heckel.ntfy.talk

import org.junit.Assert.*
import org.junit.Test

class TalkLogicTest {
    @Test fun referenceFollowsThePlayHeadNotTheWrites() {
        val ref = PlayedReference(lead = 0); val out = ShortArray(768)
        ref.wrote(0, ShortArray(12_000) { (it % 30000).toShort() })  // half a second queued at once
        ref.take(768, out); assertEquals(0, out[0].toInt()); assertEquals(767, out[767].toInt())
        ref.take(1536, out); assertEquals(768, out[0].toInt())      // tiles frame by frame
        ref.take(1600, out); assertEquals(1536, out[0].toInt())     // a little head jitter keeps the run
        ref.take(9000, out); assertEquals(9000 - 768, out[0].toInt()) // far off: back on the head
        ref.clear(9000)                                               // flushed after the head
        ref.take(9768, out); assertEquals(0, out[0].toInt()); assertEquals(0, out[767].toInt())
        ref.take(12_000, out); assertTrue(out.all { it.toInt() == 0 })   // silence after she stops
        val early = PlayedReference(); early.wrote(0, ShortArray(12_000) { it.toShort() })
        early.take(3000, out); assertEquals(3000 - 768 + 1536, out[0].toInt())  // 64 ms ahead of the head
    }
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

package dev.caraalink.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeriosMpeg4NegotiationTest {

    private fun hex(s: String): ByteArray = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun parsesExactTerios2018CaptureConfigAndSelectsMpeg4() {
        val payload = hex("20 03 E0 01 00 00 00 00 04 00 00 00 04 00 00 00 5A 00 5A 00 00 00 20 00")
        val cfg = CaptureConfig.parse(payload)

        assertEquals(800, cfg.width)
        assertEquals(480, cfg.height)
        assertEquals(0, cfg.wantFps)
        assertEquals(4, cfg.wantEncoder)
        assertEquals(4, cfg.supportCodec)
        assertEquals(2_097_152, cfg.bitRate)
        assertEquals(MirrorControlChannel.MPEG4, cfg.chosenEncoder)
        assertTrue(cfg.useMpeg4)
    }

    @Test
    fun modernH264CaptureConfigsKeepH264() {
        val byWant = CaptureConfig.parse(
            hex("80 07 D0 02 00 00 00 00 02 00 00 00 00 00 00 00 00 00 00 00 00 00 40 00"),
        )
        assertEquals(MirrorControlChannel.H264, byWant.chosenEncoder)
        assertFalse(byWant.useMpeg4)

        val bySupport = CaptureConfig.parse(
            hex("00 05 D0 02 1E 00 00 00 00 00 00 00 02 00 00 00 00 00 00 00 00 00 20 00"),
        )
        assertEquals(MirrorControlChannel.H264, bySupport.chosenEncoder)
        assertFalse(bySupport.useMpeg4)
    }

    @Test
    fun selectsMpeg4WhenOnlySupportCodecAdvertises4() {
        val cfg = CaptureConfig.parse(
            hex("20 03 E0 01 00 00 00 00 00 00 00 00 04 00 00 00 00 00 00 00 00 00 20 00"),
        )
        assertEquals(MirrorControlChannel.MPEG4, cfg.chosenEncoder)
        assertTrue(cfg.useMpeg4)
    }

    @Test
    fun combineMpeg4ConfigPrependsVosVolOnceAndAvoidsDuplicates() {
        val vosVol = hex("00 00 01 B0 01 00 00 01 B5 89 13 00 00 01 00 00 00 01 20 00")
        val vop = hex("00 00 01 B6 10 20 30")
        assertArrayEquals(vosVol + vop, CarSession.combineMpeg4Config(vosVol, vop))

        val alreadyWithVos = hex("00 00 01 B0 05 00 00 01 B6 AA")
        assertArrayEquals(alreadyWithVos, CarSession.combineMpeg4Config(vosVol, alreadyWithVos))

        val alreadyWithVol = hex("00 00 01 20 00 00 01 B6 BB")
        assertArrayEquals(alreadyWithVol, CarSession.combineMpeg4Config(vosVol, alreadyWithVol))

        val xvidCombined = hex("00 00 01 B0 05 00 00 01 B5 09 00 00 01 00 00 00 01 20 00 84 5D 4C 00 00 01 B6 10 20 30")
        assertTrue(CarSession.startsWithMpeg4Config(xvidCombined))
        assertArrayEquals(xvidCombined, CarSession.combineMpeg4Config(vosVol, xvidCombined))
        assertArrayEquals(xvidCombined, CarSession.combineMpeg4Config(null, xvidCombined))
    }

    @Test
    fun legacyControlAnswersChunked106KbStatsCommandWithOne() {
        val logs = ArrayList<String>()
        val session = LegacyControlSession(log = { logs += it })
        val json = ("{" + "\"a\":1,".repeat(17_666) + "\"end\":true}").toByteArray(Charsets.UTF_8)
        assertTrue(json.size >= 106_000)

        val packet = hex("00 00 80 28 00 00 00 04") + LegacyControlSession.int(json.size) + json
        val replies = ArrayList<ByteArray>()
        var offset = 0
        while (offset < packet.size) {
            val end = minOf(offset + 4096, packet.size)
            replies += session.feed(packet.copyOfRange(offset, end))
            offset = end
        }

        assertEquals(1, replies.size)
        assertArrayEquals(hex("00 00 00 01"), replies[0])
        assertTrue(logs.any { it.contains("0x8028") && it.contains("flag=4") && it.contains("-> 1") })
    }
}

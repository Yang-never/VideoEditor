package com.videopreview.sdk.livephoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePhotoParserTest {

    @Test
    fun buildXmpContainsMotionPhotoVideoItem() {
        val xmp = LivePhotoParser.buildXmp(
            coverPtsUs = 1_517_625L,
            videoLength = 3_936_343L,
            videoTimestamp = "IMG_20261222_110445_632",
            slowMotion = false,
            fromCamera = true,
        )
        assertTrue(xmp.contains("GCamera:MotionPhoto=\"1\""))
        assertTrue(xmp.contains("GCamera:MotionPhotoPresentationTimestampUs=\"1517625\""))
        assertTrue(xmp.contains("Item:Semantic=\"MotionPhoto\""))
        assertTrue(xmp.contains("Item:Length=\"3936343\""))
        assertTrue(xmp.contains("TCamera:ResetCover=\"1\""))
    }

    @Test
    fun injectXmpAddsOnePacketAndKeepsJpegMarkers() {
        val base = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x00, 0x00,
            0xFF.toByte(), 0xD9.toByte(),
        )
        val xmp = LivePhotoParser.buildXmp(
            coverPtsUs = 1000L,
            videoLength = 100L,
            videoTimestamp = "test",
            slowMotion = false,
            fromCamera = false,
        )
        val injected = LivePhotoParser.injectXmp(base, xmp)
        assertEquals(0xFF.toByte(), injected[0])
        assertEquals(0xD8.toByte(), injected[1])
        assertEquals(0xFF.toByte(), injected[2])
        assertEquals(0xE1.toByte(), injected[3])
        assertEquals(1, countXmpHeaders(injected))
        assertEquals(0xD9.toByte(), injected.last())
    }

    @Test
    fun injectXmpReplacesOldPacket() {
        val base = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x00, 0x00,
            0xFF.toByte(), 0xD9.toByte(),
        )
        val first = LivePhotoParser.injectXmp(base, "first")
        val second = LivePhotoParser.injectXmp(first, "second")
        assertEquals(1, countXmpHeaders(second))
        assertTrue(second.toString(Charsets.ISO_8859_1).contains("second"))
    }

    private fun countXmpHeaders(bytes: ByteArray): Int {
        val text = bytes.toString(Charsets.ISO_8859_1)
        var count = 0
        var index = 0
        while (true) {
            val next = text.indexOf("http://ns.adobe.com/xap/1.0/", index)
            if (next < 0) {
                break
            }
            count++
            index = next + 1
        }
        return count
    }
}

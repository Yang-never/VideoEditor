package com.videopreview.sdk.livephoto

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * MotionPhoto / LivePhoto JPEG 的轻量解析器。
 *
 * 格式：JPEG 主图 + 追加 MP4；视频长度、封面 PTS 在 XMP Container 中。
 * 不依赖 Adobe XMP SDK，只解析本业务需要的字段。
 */
object LivePhotoParser {

    private const val TAG = "LivePhotoParser"
    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

    data class Parsed(
        val sourceUri: Uri,
        val jpegFile: File,
        val primaryFile: File,
        val videoFile: File,
        val videoLength: Long,
        val coverPtsUs: Long,
        val primaryMime: String,
        val slowMotion: Boolean,
        val resetCover: Boolean,
        val edit: Boolean,
        val fromCamera: Boolean,
        val videoTimestamp: String,
        val xmp: String,
    )

    fun parse(context: Context, sourceUri: Uri): Parsed? {
        val cache = File(context.cacheDir, "livephoto").apply { mkdirs() }
        val key = sourceUri.toString().hashCode().toUInt().toString(16)
        val jpegFile = File(cache, "source_$key.jpg")
        val primaryFile = File(cache, "primary_$key.jpg")
        val videoFile = File(cache, "motion_$key.mp4")
        try {
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(jpegFile).use { output -> input.copyTo(output) }
            } ?: run {
                Log.w(TAG, "无法打开 LivePhoto：$sourceUri")
                return null
            }
            val bytes = jpegFile.readBytes()
            if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) {
                Log.w(TAG, "不是 JPEG：$sourceUri")
                return null
            }
            val xmp = extractXmp(bytes)
            if (xmp.isNullOrBlank()) {
                Log.w(TAG, "没有 XMP：$sourceUri")
                return null
            }
            val attrs = parseAttributes(xmp)
            val itemLength = findVideoItemLength(xmp)
            if (itemLength <= 0L || itemLength >= bytes.size) {
                Log.w(TAG, "没有 MotionPhoto 视频：length=$itemLength, size=${bytes.size}")
                return null
            }
            val videoOffset = bytes.size - itemLength
            if (!looksLikeMp4(bytes, videoOffset)) {
                Log.w(TAG, "视频起点不是 MP4：offset=$videoOffset")
                return null
            }
            val primaryBytes = bytes.copyOfRange(0, videoOffset.toInt())
            FileOutputStream(primaryFile).use { it.write(primaryBytes) }
            FileOutputStream(videoFile).use {
                it.write(bytes, videoOffset.toInt(), itemLength.toInt())
            }
            val parsed = Parsed(
                sourceUri = sourceUri,
                jpegFile = jpegFile,
                primaryFile = primaryFile,
                videoFile = videoFile,
                videoLength = itemLength,
                coverPtsUs = attrs["GCamera:MotionPhotoPresentationTimestampUs"]
                    ?.toLongOrNull()
                    ?.coerceAtLeast(0L) ?: 0L,
                primaryMime = attrs["Item:Mime"].orEmpty().ifBlank { "image/jpeg" },
                slowMotion = attrs["TCamera:SlowMotion"] == "1",
                resetCover = attrs["TCamera:ResetCover"] == "1",
                edit = attrs["TCamera:Edit"] == "1",
                fromCamera = attrs["TCamera:LivePhoto"] == "1",
                videoTimestamp = attrs["TCamera:LivePhotoVideoTimestamp"].orEmpty(),
                xmp = xmp,
            )
            Log.i(
                TAG,
                "LivePhoto：size=${bytes.size}, video=${itemLength}, " +
                    "offset=$videoOffset, coverPts=${parsed.coverPtsUs}, " +
                    "slow=${parsed.slowMotion}, reset=${parsed.resetCover}",
            )
            return parsed
        } catch (error: Throwable) {
            Log.w(TAG, "解析 LivePhoto 失败", error)
            return null
        }
    }

    private fun looksLikeMp4(bytes: ByteArray, offset: Long): Boolean {
        val start = offset.toInt()
        if (start < 0 || start + 8 > bytes.size) {
            return false
        }
        // 前 4 字节是 box 长度，后 4 字节是 ftyp/mdat。
        val type = String(bytes, start + 4, 4, Charsets.US_ASCII)
        return type == "ftyp" || type == "mdat" || type == "moov"
    }

    private fun parseAttributes(xmp: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        Regex("""([A-Za-z][A-Za-z0-9_]*:[A-Za-z][A-Za-z0-9_]*)\s*=\s*"([^"]*)"""")
            .findAll(xmp)
            .forEach { match ->
                result.putIfAbsent(match.groupValues[1], match.groupValues[2])
            }
        return result
    }

    private fun findVideoItemLength(xmp: String): Long {
        val itemRegex = Regex("""<Container:Item\b([^>]*)/?>""")
        for (match in itemRegex.findAll(xmp)) {
            val attrs = parseAttributes(match.groupValues[1])
            if (attrs["Item:Mime"] == "video/mp4" &&
                attrs["Item:Semantic"] == "MotionPhoto"
            ) {
                return attrs["Item:Length"]?.toLongOrNull() ?: 0L
            }
        }
        return 0L
    }

    private fun extractXmp(bytes: ByteArray): String? {
        var pos = 2
        while (pos + 4 <= bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) {
                return null
            }
            val marker = bytes[pos + 1].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) {
                return null
            }
            val length = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            if (length < 2 || pos + 2 + length > bytes.size) {
                return null
            }
            val payloadStart = pos + 4
            val payloadLength = length - 2
            if (marker == 0xE1 && payloadLength > XMP_HEADER.length) {
                val header = String(
                    bytes,
                    payloadStart,
                    XMP_HEADER.length,
                    Charsets.US_ASCII,
                )
                if (header == XMP_HEADER) {
                    return String(
                        bytes,
                        payloadStart + XMP_HEADER.length,
                        payloadLength - XMP_HEADER.length,
                        Charsets.UTF_8,
                    )
                }
            }
            pos += 2 + length
        }
        return null
    }

    fun buildXmp(
        coverPtsUs: Long,
        videoLength: Long,
        videoTimestamp: String,
        slowMotion: Boolean,
        fromCamera: Boolean,
    ): String {
        val timestamp = escapeXml(videoTimestamp.ifBlank { "VideoPreview" })
        return """
            <x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="VideoPreview LivePhoto">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                    xmlns:TCamera="http://ns.transsion.com/photos/1.0/camera/"
                    xmlns:Container="http://ns.google.com/photos/1.0/container/"
                    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                  GCamera:MotionPhoto="1"
                  GCamera:MotionPhotoVersion="1"
                  GCamera:MotionPhotoPresentationTimestampUs="${coverPtsUs.coerceAtLeast(0L)}"
                  TCamera:LivePhoto="${if (fromCamera) 1 else 0}"
                  TCamera:LivePhotoVideoTimestamp="$timestamp"
                  TCamera:SlowMotion="${if (slowMotion) 1 else 0}"
                  TCamera:ResetCover="1"
                  TCamera:Edit="1">
                  <Container:Directory>
                    <rdf:Seq>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item
                          Item:Mime="image/jpeg"
                          Item:Semantic="Primary"
                          Item:Length="0"
                          Item:Padding="0"/>
                      </rdf:li>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item
                          Item:Mime="video/mp4"
                          Item:Semantic="MotionPhoto"
                          Item:Length="$videoLength"
                          Item:Padding="0"/>
                      </rdf:li>
                    </rdf:Seq>
                  </Container:Directory>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
    }

    /** 把 XMP APP1 插到 SOI 后，并移除旧的 XMP APP1。 */
    fun injectXmp(jpeg: ByteArray, xmp: String): ByteArray {
        require(jpeg.size >= 2 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte())
        val xmpBytes = XMP_HEADER.toByteArray(Charsets.US_ASCII) + xmp.toByteArray(Charsets.UTF_8)
        val app1Length = xmpBytes.size + 2
        val output = java.io.ByteArrayOutputStream(jpeg.size + app1Length + 2)
        output.write(0xFF)
        output.write(0xD8)
        output.write(0xFF)
        output.write(0xE1)
        output.write((app1Length shr 8) and 0xFF)
        output.write(app1Length and 0xFF)
        output.write(xmpBytes)

        var pos = 2
        while (pos + 2 <= jpeg.size) {
            if (jpeg[pos] != 0xFF.toByte()) {
                output.write(jpeg, pos, jpeg.size - pos)
                break
            }
            val marker = jpeg[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                output.write(jpeg, pos, jpeg.size - pos)
                break
            }
            if (pos + 4 > jpeg.size) {
                output.write(jpeg, pos, jpeg.size - pos)
                break
            }
            val length = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or
                (jpeg[pos + 3].toInt() and 0xFF)
            if (length < 2 || pos + 2 + length > jpeg.size) {
                break
            }
            val payloadStart = pos + 4
            val payloadLength = length - 2
            val isOldXmp = marker == 0xE1 &&
                payloadLength > XMP_HEADER.length &&
                String(jpeg, payloadStart, XMP_HEADER.length, Charsets.US_ASCII) == XMP_HEADER
            if (!isOldXmp) {
                output.write(jpeg, pos, 2 + length)
            }
            pos += 2 + length
        }
        return output.toByteArray()
    }

    private fun escapeXml(value: String): String =
        value.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
}

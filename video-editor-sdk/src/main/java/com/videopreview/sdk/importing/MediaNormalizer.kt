package com.videopreview.sdk.importing

import com.videopreview.sdk.core.MediaSource

/**
 * Optional media compatibility port.
 *
 * The SDK deliberately does not depend on FFmpeg (or any native codec) itself.
 * A host application can inject an implementation when it opted into a native
 * fallback. Keeping this as a port means the command-driven editor state and the
 * hardware MediaCodec path stay unchanged.
 */
interface MediaNormalizer {

    /**
     * Return a source that the platform decoder can consume.
     *
     * Implementations should return [source] unchanged when it is already
     * compatible. They must not change the duration/trim semantics of the
     * returned media beyond the unavoidable transcode container boundary.
     */
    suspend fun ensureCompatible(
        source: MediaSource,
        onProgress: (Int) -> Unit = {},
    ): MediaSource

    /** Cancel an in-flight normalization. */
    fun cancel()

    /** Release cache files / native resources owned by this normalizer. */
    fun release()
}
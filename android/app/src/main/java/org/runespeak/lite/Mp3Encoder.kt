package org.runespeak.lite

/** LAME (bundled as libmp3lame.so) through a small JNI bridge. Mono, constant bitrate. */
class Mp3Encoder(rate: Int, kbps: Int) : FrameEncoder {
    private var handle = nativeOpen(rate, kbps).also { check(it != 0L) { "MP3 encoder rejected $kbps kbps at $rate Hz" } }

    override fun encode(pcm: ShortArray): ByteArray {
        if (pcm.isEmpty()) return ByteArray(0)
        val out = ByteArray((1.25 * pcm.size + 7200).toInt())
        val n = nativeEncode(handle, pcm, pcm.size, out)
        check(n >= 0) { "MP3 encoding failed ($n)" }
        return out.copyOf(n)
    }

    override fun flush(): ByteArray {
        val out = ByteArray(7200)
        val n = nativeFlush(handle, out)
        return out.copyOf(maxOf(0, n))
    }

    override fun close() { if (handle != 0L) { nativeClose(handle); handle = 0L } }

    companion object {
        init { System.loadLibrary("runespeak_mp3") }
        @JvmStatic private external fun nativeOpen(rate: Int, kbps: Int): Long
        @JvmStatic private external fun nativeEncode(handle: Long, pcm: ShortArray, count: Int, out: ByteArray): Int
        @JvmStatic private external fun nativeFlush(handle: Long, out: ByteArray): Int
        @JvmStatic private external fun nativeClose(handle: Long)
    }
}

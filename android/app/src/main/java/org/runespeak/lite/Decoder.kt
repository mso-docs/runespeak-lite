package org.runespeak.lite

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.RandomAccessFile

/** Decodes a stored MP3 back to 16-bit mono WAV with Android's own codec (for clips and re-saving). */
object Decoder {
    fun toWav(source: File, destination: File) {
        val extractor = MediaExtractor().apply { setDataSource(source.path) }
        val format = extractor.getTrackFormat(0)
        extractor.selectTrack(0)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0); codec.start()
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var samples = 0
        destination.outputStream().buffered().use { out ->
            out.write(ByteArray(44))
            val info = MediaCodec.BufferInfo()
            var inputDone = false; var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val slot = codec.dequeueInputBuffer(10_000)
                    if (slot >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(slot)!!, 0)
                        if (size < 0) { codec.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { codec.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0); extractor.advance() }
                    }
                }
                val slot = codec.dequeueOutputBuffer(info, 10_000)
                if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (slot >= 0) {
                    val buffer = codec.getOutputBuffer(slot)!!.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val frames = buffer.remaining() / channels
                    val mono = ShortArray(frames) { f -> var sum = 0; for (c in 0 until channels) sum += buffer.get(f * channels + c); (sum / channels).toShort() }
                    out.write(Wav.bytes(mono)); samples += frames
                    codec.releaseOutputBuffer(slot, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        }
        codec.stop(); codec.release(); extractor.release()
        RandomAccessFile(destination, "rw").use { it.seek(0); it.write(Wav.header(rate, samples)) }
    }
}

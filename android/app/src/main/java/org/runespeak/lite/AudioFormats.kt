package org.runespeak.lite

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/** Saved-audio presets, matching the desktop app's keys so preferences read the same. */
data class Preset(val key: String, val label: String, val container: String, val sampleRate: Int?, val kbps: Int? = null) {
    val suffix get() = ".$container"
    val mime get() = if (container == "mp3") "audio/mpeg" else "audio/wav"
    val short get() = if (container == "mp3") "MP3 $kbps kbps" else "WAV ${label.split(' ')[1]} kHz"
    fun bytesPerMinute(sourceRate: Int = 24000): Long =
        if (container == "mp3") kbps!! * 1000L * 60 / 8 else (sampleRate ?: sourceRate) * 2L * 60
    fun sizeHint(sourceRate: Int = 24000) = "about ${AudioFormats.formatSize(bytesPerMinute(sourceRate))}/min"
    fun menuLabel(sourceRate: Int = 24000) = "$label (${sizeHint(sourceRate)})"
}

object AudioFormats {
    val MP3_RATES = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
    val PRESETS = listOf(
        Preset("mp3-64", "MP3 64 kbps mono", "mp3", null, 64),
        Preset("mp3-96", "MP3 96 kbps mono", "mp3", null, 96),
        Preset("mp3-128", "MP3 128 kbps mono", "mp3", null, 128),
        Preset("mp3-192", "MP3 192 kbps mono", "mp3", null, 192),
        Preset("wav-16k", "WAV 16 kHz 16-bit mono", "wav", 16000),
        Preset("wav-22k", "WAV 22.05 kHz 16-bit mono", "wav", 22050),
        Preset("wav-24k", "WAV 24 kHz 16-bit mono (native)", "wav", 24000),
        Preset("wav-44k", "WAV 44.1 kHz 16-bit mono", "wav", 44100),
    )
    const val DEFAULT = "mp3-96"

    fun preset(key: String?): Preset = PRESETS.firstOrNull { it.key == key } ?: PRESETS.first { it.key == DEFAULT }

    fun formatSize(count: Long): String =
        if (count >= 1_000_000) String.format(java.util.Locale.US, "%.1f MB", count / 1_000_000.0)
        else "${max(1, (count / 1000.0).roundToInt())} KB"

    fun estimateBytes(preset: Preset, seconds: Double, sourceRate: Int = 24000): Long =
        (preset.bytesPerMinute(sourceRate) * max(0.0, seconds) / 60).toLong() + if (preset.container == "wav") 44 else 0

    fun mp3Rate(sourceRate: Int, kbps: Int): Int {
        var rate = if (sourceRate in MP3_RATES) sourceRate else MP3_RATES.minWith(compareBy<Int>({ abs(it - sourceRate) }, { -it }))
        if (kbps > 160 && rate < 32000) rate = if (rate == 11025 || rate == 22050) 44100 else 48000
        return rate
    }

    /** Writes [source] (16-bit PCM WAV) to [out] in [preset]. Returns bytes written. */
    fun export(source: File, out: OutputStream, preset: Preset, encoderFactory: (Int, Int) -> FrameEncoder = { rate, kbps -> Mp3Encoder(rate, kbps) }): Long {
        val wav = Wav.open(source)
        val target = if (preset.container == "mp3") mp3Rate(wav.rate, preset.kbps!!) else preset.sampleRate ?: wav.rate
        val resampler = Resampler(wav.rate, target)
        var written = 0L
        wav.use { input ->
            if (preset.container == "mp3") {
                val encoder = encoderFactory(target, preset.kbps!!)
                try {
                    for (block in input.monoBlocks()) written += write(out, encoder.encode(toPcm(resampler.process(block))))
                    written += write(out, encoder.encode(toPcm(resampler.flush())))
                    written += write(out, encoder.flush())
                } finally { encoder.close() }
            } else {
                // The resampler returns exactly round(frames x target / source) samples,
                // so the header can be written first and the audio streamed after it.
                val count = (input.frames.toDouble() * target / input.rate).roundToLong().toInt()
                written += write(out, Wav.header(target, count))
                for (block in input.monoBlocks()) written += write(out, Wav.bytes(toPcm(resampler.process(block))))
                written += write(out, Wav.bytes(toPcm(resampler.flush())))
            }
        }
        out.flush()
        return written
    }

    private fun write(out: OutputStream, bytes: ByteArray): Long { out.write(bytes); return bytes.size.toLong() }

    fun toPcm(samples: FloatArray): ShortArray = ShortArray(samples.size) { i ->
        (samples[i].coerceIn(-1f, 1f - 1f / 32768f) * 32768f).roundToInt().toShort()
    }
}

interface FrameEncoder : AutoCloseable {
    fun encode(pcm: ShortArray): ByteArray
    fun flush(): ByteArray
}

/** Streaming low-pass + linear-interpolation resampler, a port of the desktop one. */
class Resampler(sourceRate: Int, targetRate: Int) {
    private val step = sourceRate.toDouble() / targetRate
    private val identity = sourceRate == targetRate
    private val kernel = lowpass(min(1.0, targetRate.toDouble() / sourceRate) * 0.92)
    private val delay = (kernel.size - 1) / 2
    private var history = FloatArray(kernel.size - 1)
    private var filtered = FloatArray(0)
    private var base = -delay.toLong()
    private var position = 0.0
    private var consumed = 0L
    private var produced = 0L

    fun process(block: FloatArray): FloatArray {
        if (identity) return block
        consumed += block.size
        val out = filter(block)
        produced += out.size
        return out
    }

    fun flush(): FloatArray {
        if (identity) return FloatArray(0)
        var tail = filter(FloatArray(delay))
        val wanted = max(0L, (consumed / step).roundToLong() - produced).toInt()
        tail = if (tail.size >= wanted) tail.copyOf(wanted) else {
            val hold = if (tail.isNotEmpty()) tail.last() else 0f
            FloatArray(wanted) { if (it < tail.size) tail[it] else hold }
        }
        produced += tail.size
        return tail
    }

    private fun filter(block: FloatArray): FloatArray {
        val padded = history + block
        history = padded.copyOfRange(padded.size - history.size, padded.size)
        val valid = padded.size - kernel.size + 1
        val convolved = FloatArray(max(0, valid)) { i ->
            var sum = 0f
            for (k in kernel.indices) sum += padded[i + k] * kernel[kernel.size - 1 - k]
            sum
        }
        filtered += convolved
        return emit()
    }

    private fun emit(): FloatArray {
        val last = base + filtered.size - 1
        if (last < position) return FloatArray(0)
        val count = (floor((last - position) / step) + 1).toInt()
        val out = FloatArray(count)
        for (n in 0 until count) {
            val local = position + step * n - base
            val left = floor(local).toInt()
            val right = min(left + 1, filtered.size - 1)
            val frac = (local - left).toFloat()
            out[n] = filtered[left] * (1 - frac) + filtered[right] * frac
        }
        position += step * count
        val keep = max(0L, floor(position).toLong() - base).toInt()
        filtered = filtered.copyOfRange(keep, filtered.size)
        base += keep
        return out
    }

    companion object {
        fun lowpass(cutoff: Double, taps: Int = 63): FloatArray {
            val beta = 8.0
            val values = DoubleArray(taps) { i ->
                val n = i - (taps - 1) / 2.0
                val sinc = if (n == 0.0) 1.0 else sin(PI * cutoff * n) / (PI * cutoff * n)
                val ratio = 2.0 * i / (taps - 1) - 1
                cutoff * sinc * bessel0(beta * kotlin.math.sqrt(1 - ratio * ratio)) / bessel0(beta)
            }
            val total = values.sum()
            return FloatArray(taps) { (values[it] / total).toFloat() }
        }

        private fun bessel0(x: Double): Double {
            var sum = 1.0; var term = 1.0; var k = 1
            while (term > 1e-12 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++ }
            return sum
        }
    }
}

/** Minimal 16-bit PCM WAV reader/writer (TTS engines write this format). */
class Wav private constructor(private val input: DataInputStream, val rate: Int, val channels: Int, val frames: Long) : AutoCloseable {
    fun monoBlocks(blockFrames: Int = 1 shl 16): Sequence<FloatArray> = sequence {
        var remaining = frames
        val buffer = ByteArray(blockFrames * channels * 2)
        while (remaining > 0) {
            val take = min(remaining, blockFrames.toLong()).toInt()
            val bytes = take * channels * 2
            input.readFully(buffer, 0, bytes)
            val out = FloatArray(take)
            for (f in 0 until take) {
                var sum = 0f
                for (c in 0 until channels) {
                    val at = (f * channels + c) * 2
                    sum += ((buffer[at].toInt() and 0xff) or (buffer[at + 1].toInt() shl 8)).toShort() / 32768f
                }
                out[f] = sum / channels
            }
            remaining -= take
            yield(out)
        }
    }

    override fun close() = input.close()

    companion object {
        fun open(file: File): Wav = open(file.inputStream().buffered())

        fun open(stream: InputStream): Wav {
            val input = DataInputStream(stream)
            val riff = ByteArray(12); input.readFully(riff)
            require(String(riff, 0, 4) == "RIFF" && String(riff, 8, 4) == "WAVE") { "Not a WAV file" }
            var rate = 0; var channels = 0; var bits = 0
            while (true) {
                val id = ByteArray(4); input.readFully(id)
                val size = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
                when (String(id)) {
                    "fmt " -> {
                        val format = java.lang.Short.reverseBytes(input.readShort()).toInt()
                        channels = java.lang.Short.reverseBytes(input.readShort()).toInt()
                        rate = Integer.reverseBytes(input.readInt())
                        input.skipBytes(6)
                        bits = java.lang.Short.reverseBytes(input.readShort()).toInt()
                        input.skipBytes((size - 16).toInt())
                        require(format == 1 && bits == 16) { "Narration audio must be 16-bit PCM WAV" }
                    }
                    "data" -> {
                        require(rate > 0) { "WAV has no format" }
                        // Some engines write 0 or 0xFFFFFFFF while streaming; treat as "to the end".
                        val frames = if (size == 0L || size == 0xffffffffL) Long.MAX_VALUE / 4 else size / (2 * channels)
                        return Wav(input, rate, channels, frames)
                    }
                    else -> input.skipBytes((size + (size and 1)).toInt())
                }
            }
        }

        fun info(file: File): Pair<Int, Double> = open(file).use { it.rate to it.frames.toDouble() / it.rate }

        fun header(rate: Int, samples: Int): ByteArray {
            val data = samples * 2
            val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
            b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            b.put("data".toByteArray()).putInt(data)
            return b.array()
        }

        fun bytes(samples: ShortArray): ByteArray {
            val b = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (s in samples) b.putShort(s)
            return b.array()
        }

        fun write(file: File, rate: Int, samples: ShortArray) = file.outputStream().use { it.write(header(rate, samples.size)); it.write(bytes(samples)) }

        /** Concatenate same-format mono WAVs (passages) into one file; returns per-part seconds. */
        fun combine(parts: List<File>, destination: File): List<Double> {
            require(parts.isNotEmpty()) { "No generated audio" }
            val durations = ArrayList<Double>()
            var rate = 0
            var total = 0L
            destination.outputStream().buffered().use { out ->
                out.write(ByteArray(44))
                for (part in parts) open(part).use { wav ->
                    if (rate == 0) rate = wav.rate
                    require(wav.rate == rate) { "Incompatible audio chunks" }
                    var count = 0L
                    for (block in wav.monoBlocks()) { out.write(bytes(AudioFormats.toPcm(block))); count += block.size }
                    total += count
                    durations += count.toDouble() / rate
                }
            }
            RandomAccessFile(destination, "rw").use { it.seek(0); it.write(header(rate, total.toInt())) }
            return durations
        }

        /** Copy [start, end) seconds of a WAV into a new mono WAV. */
        fun cut(source: File, destination: File, start: Double, end: Double) {
            open(source).use { wav ->
                val first = (start * wav.rate).roundToLong(); val last = (end * wav.rate).roundToLong()
                val out = ArrayList<Short>()
                var index = 0L
                for (block in wav.monoBlocks()) {
                    for (s in block) { if (index in first until last) out += (s * 32768f).roundToInt().coerceIn(-32768, 32767).toShort(); index++ }
                    if (index >= last) break
                }
                write(destination, wav.rate, out.toShortArray())
            }
        }
    }
}

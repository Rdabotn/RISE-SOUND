package com.rise.sound

import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Copies ExoPlayer's decoded PCM to the Shizuku mixer while leaving local playback untouched. */
@UnstableApi
class MicTapAudioProcessor : BaseAudioProcessor(), AutoCloseable {
    private data class Chunk(val bytes: ByteArray, val sampleRate: Int, val channels: Int, val encoding: Int)

    private val queue = ArrayBlockingQueue<Chunk>(90)
    private val active = AtomicBoolean(true)
    @Volatile private var engine: IAudioEngine? = null
    @Volatile private var forwarding = false
    private val worker = Thread({ workerLoop() }, "RISE-Music-Mic-Tap").apply {
        isDaemon = true
        start()
    }

    fun setEngine(value: IAudioEngine?) {
        engine = value
        if (value == null) {
            forwarding = false
            queue.clear()
        }
    }

    fun setForwarding(enabled: Boolean) {
        forwarding = enabled && engine != null
        if (!forwarding) queue.clear()
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size <= 0) return
        val duplicate = inputBuffer.duplicate()
        val bytes = ByteArray(size)
        duplicate.get(bytes)

        // Preserve the original decoded audio for the phone's normal output.
        val output = replaceOutputBuffer(size)
        output.put(bytes)
        output.flip()
        inputBuffer.position(inputBuffer.limit())

        val format = inputAudioFormat
        if (forwarding && engine != null && (format.encoding == 2 || format.encoding == 4)) {
            val chunk = Chunk(bytes, format.sampleRate, format.channelCount, format.encoding)
            if (!queue.offer(chunk)) {
                queue.poll()
                queue.offer(chunk)
            }
        }
    }

    private fun workerLoop() {
        while (active.get()) {
            try {
                val chunk = queue.take()
                if (!forwarding) continue
                val target = engine ?: continue
                val mono = decodeMonoFloat(chunk) ?: continue
                val resampled = resample(mono, chunk.sampleRate, 48_000)
                var offset = 0
                while (offset < resampled.size && active.get() && forwarding && engine === target) {
                    val count = minOf(480, resampled.size - offset)
                    val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until count) {
                        val sample = (resampled[offset + i] * 32767f).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        bytes.putShort(sample.toShort())
                    }
                    try { target.enqueuePcm(bytes.array(), 0) } catch (_: Throwable) { engine = null; break }
                    offset += count
                    Thread.sleep(10)
                }
            } catch (_: InterruptedException) {
                if (!active.get()) break
            } catch (_: Throwable) {
                // A malformed/unsupported media buffer must not stop local playback.
            }
        }
    }

    private fun decodeMonoFloat(chunk: Chunk): FloatArray? {
        if (chunk.channels <= 0 || chunk.sampleRate <= 0) return null
        val samples = if (chunk.encoding == 2) {
            val bb = ByteBuffer.wrap(chunk.bytes).order(ByteOrder.LITTLE_ENDIAN)
            val shorts = ShortArray(bb.remaining() / 2)
            bb.asShortBuffer().get(shorts)
            FloatArray(shorts.size) { shorts[it] / 32768f }
        } else if (chunk.encoding == 4) {
            val bb = ByteBuffer.wrap(chunk.bytes).order(ByteOrder.LITTLE_ENDIAN)
            val floats = FloatArray(bb.remaining() / 4)
            bb.asFloatBuffer().get(floats)
            floats
        } else return null

        val frames = samples.size / chunk.channels
        if (frames <= 0) return null
        return FloatArray(frames) { frame ->
            var sum = 0f
            for (channel in 0 until chunk.channels) sum += samples[frame * chunk.channels + channel]
            (sum / chunk.channels).coerceIn(-1f, 1f)
        }
    }

    private fun resample(input: FloatArray, inputRate: Int, outputRate: Int): FloatArray {
        if (inputRate == outputRate || input.isEmpty()) return input
        val size = (input.size.toLong() * outputRate / inputRate).toInt().coerceAtLeast(1)
        return FloatArray(size) { index ->
            val position = index.toDouble() * inputRate / outputRate
            val left = position.toInt().coerceIn(0, input.lastIndex)
            val right = (left + 1).coerceAtMost(input.lastIndex)
            val fraction = (position - left).toFloat()
            input[left] * (1f - fraction) + input[right] * fraction
        }
    }

    override fun close() {
        active.set(false)
        forwarding = false
        queue.clear()
        worker.interrupt()
        engine = null
    }
}

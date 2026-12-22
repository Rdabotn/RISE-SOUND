package com.rise.sound

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Decodes an imported audio URI to 48 kHz mono PCM and streams 10 ms frames to Shizuku. */
object PcmFileStreamer {
    fun stream(context: Context, uri: Uri, engine: IAudioEngine, onFinished: (String) -> Unit = {}) {
        Thread({
            var extractor: MediaExtractor? = null
            var codec: MediaCodec? = null
            try {
                extractor = MediaExtractor().apply { setDataSource(context, uri, null) }
                var trackIndex = -1
                var inputFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val candidate = extractor.getTrackFormat(i)
                    val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) { trackIndex = i; inputFormat = candidate; break }
                }
                require(trackIndex >= 0 && inputFormat != null) { "لم يتم العثور على مسار صوتي" }
                extractor.selectTrack(trackIndex)
                val mime = inputFormat!!.getString(MediaFormat.KEY_MIME)!!
                codec = MediaCodec.createDecoderByType(mime)
                codec.configure(inputFormat, null, null, 0)
                codec.start()

                var inputDone = false
                var outputDone = false
                var outputSampleRate = 48_000
                var outputChannels = 1
                while (!outputDone) {
                    if (!inputDone) {
                        val inputIndex = codec.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)!!
                            inputBuffer.clear()
                            val size = extractor.readSampleData(inputBuffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val info = MediaCodec.BufferInfo()
                    val outputIndex = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFormat = codec.outputFormat
                            outputSampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            outputChannels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            val pcmEncoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2
                            require(pcmEncoding == 2) { "صيغة PCM غير مدعومة حاليًا: $pcmEncoding" }
                        }
                        outputIndex >= 0 -> {
                            val outputBuffer = codec.getOutputBuffer(outputIndex)
                            if (outputBuffer != null && info.size > 0) {
                                outputBuffer.position(info.offset)
                                outputBuffer.limit(info.offset + info.size)
                                val source = outputBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
                                val sampleCount = source.remaining() / 2
                                val interleaved = ShortArray(sampleCount)
                                source.asShortBuffer().get(interleaved)
                                val mono = downmix(interleaved, outputChannels)
                                val resampled = resample(mono, outputSampleRate, 48_000)
                                sendFrames(engine, resampled)
                            }
                            outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
                onFinished("انتهى إرسال الصوت إلى محرك المايك")
            } catch (t: Throwable) {
                onFinished("تعذّر إرسال الصوت: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                try { codec?.stop() } catch (_: Throwable) {}
                try { codec?.release() } catch (_: Throwable) {}
                try { extractor?.release() } catch (_: Throwable) {}
            }
        }, "RISE-PCM-Decoder").start()
    }

    private fun downmix(samples: ShortArray, channels: Int): ShortArray {
        if (channels <= 1) return samples
        val frames = samples.size / channels
        return ShortArray(frames) { frame ->
            var sum = 0
            for (channel in 0 until channels) sum += samples[frame * channels + channel].toInt()
            (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun resample(input: ShortArray, inputRate: Int, outputRate: Int): ShortArray {
        if (inputRate == outputRate || input.isEmpty()) return input
        val outputSize = (input.size.toLong() * outputRate / inputRate).toInt().coerceAtLeast(1)
        return ShortArray(outputSize) { i ->
            val position = i.toDouble() * inputRate / outputRate
            val left = position.toInt().coerceIn(0, input.lastIndex)
            val right = (left + 1).coerceAtMost(input.lastIndex)
            val fraction = position - left
            (input[left] * (1.0 - fraction) + input[right] * fraction)
                .toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun sendFrames(engine: IAudioEngine, samples: ShortArray) {
        var offset = 0
        while (offset < samples.size) {
            val count = minOf(480, samples.size - offset)
            val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) bytes.putShort(samples[offset + i])
            engine.enqueuePcm(bytes.array(), 1)
            offset += count
            Thread.sleep(10)
        }
    }
}

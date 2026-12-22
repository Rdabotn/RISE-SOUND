package com.rise.sound

import android.Manifest
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.AudioTrack
import android.os.Process
import android.os.Parcel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Shizuku UserService. This process runs as shell UID, not as the app UID.
 * Hidden AudioPolicy APIs are accessed reflectively so the ordinary app APK
 * can be compiled against the public Android SDK.
 */
/**
 * Bounded mono PCM16 FIFO. Accepts arbitrary even-sized little-endian chunks and
 * returns exactly the requested number of samples. Overflow drops oldest samples
 * to keep media latency bounded.
 */
private class PcmSampleQueue(capacitySamples: Int) {
    private val samples = ShortArray(capacitySamples)
    private var head = 0
    private var tail = 0
    private var count = 0

    @Synchronized
    fun offerLittleEndianPcm16(bytes: ByteArray) {
        var offset = 0
        while (offset + 1 < bytes.size) {
            val value = ((bytes[offset].toInt() and 0xFF) or
                (bytes[offset + 1].toInt() shl 8)).toShort()
            if (count == samples.size) {
                head = (head + 1) % samples.size
                count--
            }
            samples[tail] = value
            tail = (tail + 1) % samples.size
            count++
            offset += 2
        }
    }

    @Synchronized
    fun readSamples(requested: Int): ShortArray {
        val result = ShortArray(requested)
        val available = minOf(requested, count)
        for (i in 0 until available) {
            result[i] = samples[head]
            head = (head + 1) % samples.size
        }
        count -= available
        return result
    }

    @Synchronized
    fun clear() {
        head = 0
        tail = 0
        count = 0
    }
}

/** Shizuku UserService; AudioPolicy hidden APIs are accessed reflectively. */
class ShellAudioService : IAudioEngine.Stub {
    private var systemContext: Context? = null
    private var policy: Any? = null
    private var audioTrack: AudioTrack? = null
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var audioThread: Thread? = null
    private val running = AtomicBoolean(false)
    // Binder chunks and AudioRecord reads are not guaranteed to match 10 ms blocks.
    private val musicQueue = PcmSampleQueue(SAMPLE_RATE * QUEUE_SECONDS)
    private val effectQueue = PcmSampleQueue(SAMPLE_RATE * QUEUE_SECONDS)
    @Volatile private var lastStatus = "خدمة الصوت لم تبدأ"
    @Volatile private var voiceGain = 1.0f
    @Volatile private var mediaGain = 1.0f

    constructor() : super()

    constructor(context: Context) : super() {
        systemContext = context
    }

    override fun diagnostics(): String {
        val ctx = systemContext ?: return "تعذّر الحصول على سياق خدمة Shizuku"
        val permission = try {
            ctx.checkSelfPermission(Manifest.permission.MODIFY_AUDIO_ROUTING) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (e: Throwable) { false }
        val micPermission = try {
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (e: Throwable) { false }
        return "UID=${Process.myUid()} | MODIFY_AUDIO_ROUTING=$permission | RECORD_AUDIO=$micPermission | $lastStatus"
    }

    @Synchronized
    override fun startRoute(targetUid: Int): String {
        if (running.get()) stopRoute()
        val ctx = systemContext ?: return "خطأ: Shizuku لم يمرّر Context إلى الخدمة"
        if (targetUid <= 0) return "UID التطبيق المستهدف غير صالح"

        val hasRouting = ctx.checkSelfPermission(Manifest.permission.MODIFY_AUDIO_ROUTING) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasRouting) return "صلاحية MODIFY_AUDIO_ROUTING غير متاحة لمستخدم Shell"
        val hasMic = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasMic) return "صلاحية RECORD_AUDIO غير متاحة لمستخدم Shell"

        return try {
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()

            val mixRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val mixRuleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val roleInjector = mixRuleClass.getField("MIX_ROLE_INJECTOR").getInt(null)
            val matchUid = mixRuleClass.getField("RULE_MATCH_UID").getInt(null)
            val ruleBuilder = mixRuleBuilderClass.getConstructor().newInstance()
            invoke(ruleBuilder, "setTargetMixRole", roleInjector)
            invoke(ruleBuilder, "addMixRule", matchUid, targetUid)
            val rule = invoke(ruleBuilder, "build")

            val audioMixClass = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixBuilder = mixBuilderClass.getConstructor(mixRuleClass).newInstance(rule)
            val loopback = audioMixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
            invoke(mixBuilder, "setFormat", format)
            invoke(mixBuilder, "setRouteFlags", loopback)
            val mix = invoke(mixBuilder, "build")

            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(ctx)
            invoke(policyBuilder, "addMix", mix)
            val builtPolicy = invoke(policyBuilder, "build")

            val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val register = manager.javaClass.getMethod("registerAudioPolicy", policyClass)
            val result = register.invoke(manager, builtPolicy) as Int
            if (result != 0) {
                throw IllegalStateException("registerAudioPolicy returned $result")
            }
            policy = builtPolicy

            val createTrack = policyClass.getMethod("createAudioTrackSource", audioMixClass)
            val track = createTrack.invoke(builtPolicy, mix) as AudioTrack
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                throw IllegalStateException("AudioTrack source was not initialized")
            }
            audioTrack = track

            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SAMPLES * 4)
            val record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(max(minBuffer, FRAME_SAMPLES * 8))
                .build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw IllegalStateException("AudioRecord VOICE_COMMUNICATION failed to initialize")
            }
            audioRecord = record

            track.play()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Microphone capture did not start")
            }

            try { aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true } } catch (_: Throwable) { aec = null }
            try { ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true } } catch (_: Throwable) { ns = null }

            musicQueue.clear()
            effectQueue.clear()
            running.set(true)
            audioThread = Thread({ audioLoop() }, "RISE-Audio-Mixer").apply { start() }
            lastStatus = "المسار مسجّل للتطبيق UID=$targetUid"
            "تم تسجيل مسار الحقن. افتح مايك التطبيق المستهدف بعد هذه الخطوة."
        } catch (t: Throwable) {
            stopRoute()
            val cause = t.cause ?: t
            lastStatus = "فشل بدء AudioPolicy: ${cause.javaClass.simpleName}: ${cause.message}"
            lastStatus
        }
    }

    override fun setVolumes(voiceGain: Float, mediaGain: Float) {
        this.voiceGain = voiceGain.coerceIn(0f, 2f)
        this.mediaGain = mediaGain.coerceIn(0f, 2f)
    }

    override fun enqueuePcm(pcm: ByteArray, source: Int): String {
        if (!running.get()) return "محرك الحقن غير مشغّل"
        if (pcm.isEmpty()) return ""
        val destination = if (source == 0) musicQueue else effectQueue
        destination.offerLittleEndianPcm16(pcm)
        return "queued"
    }

    private fun audioLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val mic = ShortArray(FRAME_SAMPLES)
        while (running.get()) {
            val record = audioRecord ?: break
            val track = audioTrack ?: break
            val read = try { record.read(mic, 0, mic.size, AudioRecord.READ_BLOCKING) } catch (_: Throwable) { -1 }
            if (read < 0) break
            if (read == 0) continue
            val music = musicQueue.readSamples(read)
            val effect = effectQueue.readSamples(read)
            val output = ShortArray(read) { index ->
                val media = music[index].toInt() + effect[index].toInt()
                ((mic[index] * voiceGain).toInt() + (media * mediaGain).toInt())
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }

            // AudioTrack can accept fewer samples than requested; drain the whole read.
            var offset = 0
            while (offset < read && running.get()) {
                val written = try {
                    track.write(output, offset, read - offset, AudioTrack.WRITE_BLOCKING)
                } catch (_: Throwable) { -1 }
                if (written <= 0) {
                    if (written < 0) break
                    continue
                }
                offset += written
            }
            if (offset < read) break
        }
        if (running.get()) {
            lastStatus = "توقّف مسار الصوت بسبب خطأ أثناء القراءة أو الحقن"
            stopRoute()
        }
    }

    @Synchronized
    override fun stopRoute() {
        running.set(false)
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioTrack?.stop() } catch (_: Throwable) {}
        try {
            val worker = audioThread
            if (worker != null && worker !== Thread.currentThread()) worker.join(500)
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        audioThread = null
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        aec = null; ns = null
        try { audioTrack?.stop() } catch (_: Throwable) {}
        try { audioTrack?.release() } catch (_: Throwable) {}
        audioTrack = null
        val ctx = systemContext
        val currentPolicy = policy
        if (ctx != null && currentPolicy != null) {
            try {
                val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                manager.javaClass.getMethod("unregisterAudioPolicy", policyClass).invoke(manager, currentPolicy)
            } catch (_: Throwable) {}
        }
        policy = null
        musicQueue.clear()
        effectQueue.clear()
        if (lastStatus.startsWith("المسار مسجّل")) lastStatus = "تم إيقاف الحقن واستعادة مسار المايك الطبيعي"
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == 16777115) {
            stopRoute()
            Thread { System.exit(0) }.start()
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun invoke(target: Any, name: String, vararg args: Any): Any {
        val method = target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.size == args.size &&
                it.parameterTypes.indices.all { index ->
                    val parameter = it.parameterTypes[index]
                    !parameter.isPrimitive || when (parameter) {
                        Integer.TYPE -> args[index] is Int
                        java.lang.Boolean.TYPE -> args[index] is Boolean
                        java.lang.Long.TYPE -> args[index] is Long
                        else -> true
                    }
                }
        } ?: throw NoSuchMethodException("${target.javaClass.name}.$name/${args.size}")
        return method.invoke(target, *args) ?: target
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val FRAME_SAMPLES = 480 // 10 ms mono frames
        private const val QUEUE_SECONDS = 3 // bounded media latency per source
    }
}

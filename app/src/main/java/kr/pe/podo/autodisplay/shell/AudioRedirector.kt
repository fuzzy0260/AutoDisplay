package kr.pe.podo.autodisplay.shell

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import kotlin.math.abs

/**
 * 한 앱(내비)의 소리를 AA 의 '음악' 채널 대신 '내비 안내' 채널로 보낸다. shell uid 에서만 동작.
 *
 * AA 는 오디오 정책으로 USAGE_MEDIA 를 음악 채널, USAGE_ASSISTANCE_NAVIGATION_GUIDANCE 를 안내 채널로
 * 가져간다. 그런데 Atlan 같은 앱은 안내 음성을 USAGE_MEDIA 로 낸다. 남의 앱 usage 는 바꿀 수 없으니
 *
 *  1. 그 앱 uid 의 소리를 loopback-render 믹스로 복사해 받는다. AA 믹스가 먼저 등록돼 있어
 *     원래 소리는 AA 음악 채널로 가고, 우리 믹스는 '보조 출력'으로 복사본을 받는다.
 *     복사본은 트랙 음량을 적용하기 전에 떠지므로
 *  2. 그 앱 플레이어 음량을 0 으로 만들어 음악 채널로는 소리가 안 나가게 하고,
 *  3. 받은 소리를 우리가 안내 usage 로 다시 재생한다. 소리가 나는 동안만 안내 포커스를 잡아
 *     차에서 라디오/음악이 줄어들게 한다.
 *
 * 숨은(SystemApi) 클래스들이라 전부 리플렉션으로 부른다.
 */
class AudioRedirector(private val context: Context, private val audio: AudioManager) {

    private val thread = HandlerThread("audio-redirect").apply { start() }
    private val handler = Handler(thread.looper)

    private var targetUid = -1
    private var policy: Any? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var reader: Thread? = null
    @Volatile private var running = false
    private var callback: AudioManager.AudioPlaybackCallback? = null
    private val muted = HashSet<Int>() // piid

    @Volatile var lastError: String? = null; private set

    /** 패키지 소리를 안내 채널로 보내기 시작. 같은 패키지면 그대로 둔다 */
    @Synchronized
    fun start(pkg: String) {
        val uid = runCatching { context.packageManager.getPackageUid(pkg, 0) }.getOrElse {
            lastError = "패키지를 찾을 수 없음: $pkg"; Log.w(TAG, lastError!!); return
        }
        if (uid == targetUid && running) return
        stop()
        try {
            open(uid)
            targetUid = uid
            lastError = null
            Log.i(TAG, "redirecting $pkg (uid $uid) to navigation guidance")
        } catch (t: Throwable) {
            val root = generateSequence(t) { it.cause }.last()
            lastError = root.message ?: root.toString()
            Log.e(TAG, "redirect failed", t)
            stop()
        }
    }

    @Synchronized
    fun stop() {
        running = false
        reader?.interrupt()
        reader?.join(500)
        reader = null
        callback?.let { runCatching { audio.unregisterAudioPlaybackCallback(it) } }
        callback = null
        if (targetUid >= 0) setTargetVolume(1f) // 남아 있는 플레이어 음량 복구
        muted.clear()
        runCatching { record?.stop() }
        record?.release(); record = null
        runCatching { track?.stop() }
        track?.release(); track = null
        abandonFocus()
        policy?.let { p -> runCatching { audioMethod("unregisterAudioPolicy", p.javaClass).invoke(audio, p) } }
        policy = null
        if (targetUid >= 0) Log.i(TAG, "redirect stopped (uid $targetUid)")
        targetUid = -1
    }

    // ---------------------------------------------------------------- setup

    private fun open(uid: Int) {
        // 1. uid 를 잡는 loopback-render 믹스 (원래 출력 + 복사본)
        val ruleB = cls("android.media.audiopolicy.AudioMixingRule\$Builder").getConstructor().newInstance()
        ruleB.javaClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
            .invoke(ruleB, RULE_MATCH_UID, uid)
        // Atlan 은 캡처 거부(NO_MEDIA_PROJECTION) 표시로 소리를 낸다. 그걸 무시하는 특권 캡처는
        // 16kHz 이하만 허용되지만 안내 음성에는 충분하다.
        ruleB.javaClass.getMethod("allowPrivilegedPlaybackCapture", Boolean::class.javaPrimitiveType).invoke(ruleB, true)
        val rule = ruleB.javaClass.getMethod("build").invoke(ruleB)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val ruleCls = cls("android.media.audiopolicy.AudioMixingRule")
        val mixB = cls("android.media.audiopolicy.AudioMix\$Builder").getConstructor(ruleCls).newInstance(rule)
        mixB.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixB, format)
        mixB.javaClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixB, ROUTE_FLAG_LOOP_BACK_RENDER)
        val mix = mixB.javaClass.getMethod("build").invoke(mixB)

        val mixCls = cls("android.media.audiopolicy.AudioMix")
        val polB = cls("android.media.audiopolicy.AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(context)
        polB.javaClass.getMethod("addMix", mixCls).invoke(polB, mix)
        val pol = polB.javaClass.getMethod("build").invoke(polB)!!
        val res = audioMethod("registerAudioPolicy", pol.javaClass).invoke(audio, pol) as Int
        check(res == 0) { "registerAudioPolicy 실패 ($res)" }
        policy = pol

        // AudioPolicy.createAudioRecordSink 는 프로세스 패키지명(kr.pe.podo.autodisplay)으로 녹음을 열어 uid 2000 과
        // 안 맞아 거부된다. 같은 내용을 shell 컨텍스트로 직접 만든다.
        val rec = openSink(mix, format)
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "캡처 AudioRecord 초기화 실패" }
        record = rec

        // 2. 안내 usage 로 다시 재생할 트랙 (shell uid 라 위 믹스에는 안 걸린다)
        val out = AudioTrack.Builder()
            .setAudioAttributes(GUIDANCE)
            .setAudioFormat(format)
            .setContext(context)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2)
            .build()
        check(out.state == AudioTrack.STATE_INITIALIZED) { "재생 AudioTrack 초기화 실패" }
        track = out

        // 2. 그 앱 플레이어는 음량 0 (지금 있는 것 + 새로 생기는 것)
        targetUid = uid
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) = muteTargets(configs)
        }
        audio.registerAudioPlaybackCallback(cb, handler)
        callback = cb
        muteTargets(audio.activePlaybackConfigurations)

        rec.startRecording()
        running = true
        reader = Thread({ pump(rec, out) }, "audio-redirect-pump").apply { start() }
    }

    private fun openSink(mix: Any, outFormat: AudioFormat): AudioRecord {
        val reg = mix.javaClass.getMethod("getRegistration").invoke(mix) as String
        val ab = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java.getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            .invoke(ab, REMOTE_SUBMIX)
        val addTag = AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
        addTag.invoke(ab, "addr=$reg")
        addTag.invoke(ab, "fixedVolume") // AudioRecord.SUBMIX_FIXED_VOLUME
        val attr = ab.build()
        val inFormat = AudioFormat.Builder()
            .setEncoding(outFormat.encoding)
            .setSampleRate(outFormat.sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val rb = AudioRecord.Builder()
        AudioRecord.Builder::class.java.getMethod("setAudioAttributes", AudioAttributes::class.java).invoke(rb, attr)
        return rb.setAudioFormat(inFormat)
            .setContext(context)
            .setBufferSizeInBytes(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2)
            .build()
    }

    // ---------------------------------------------------------------- pump

    private fun pump(rec: AudioRecord, out: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frame = RATE / 100 // 10ms, mono
        val buf = ShortArray(frame)
        var speaking = false
        var quietMs = 0
        var loudFrames = 0L
        while (running) {
            val n = rec.read(buf, 0, buf.size)
            if (n <= 0) { if (n < 0) { Log.w(TAG, "read error $n"); break }; continue }
            var peak = 0
            for (i in 0 until n) { val a = abs(buf[i].toInt()); if (a > peak) peak = a }
            val loud = peak > THRESHOLD
            if (loud) {
                quietMs = 0
                if (!speaking) {
                    speaking = true
                    requestFocus()
                    out.play()
                    Log.d(TAG, "guidance start (peak $peak)")
                }
                loudFrames++
            } else if (speaking) {
                quietMs += 10
            }
            if (speaking) {
                out.write(buf, 0, n)
                if (quietMs >= RELEASE_MS) {
                    speaking = false
                    out.pause(); out.flush()
                    abandonFocus()
                    Log.d(TAG, "guidance end")
                }
            }
        }
        if (speaking) abandonFocus()
        Log.i(TAG, "pump stopped, loud frames=$loudFrames")
    }

    // ---------------------------------------------------------------- focus / mute

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(GUIDANCE)
        .setOnAudioFocusChangeListener({ }, Handler(thread.looper))
        .build()

    private fun requestFocus() {
        runCatching { audio.requestAudioFocus(focus) }.onFailure { Log.w(TAG, "focus request failed", it) }
    }

    private fun abandonFocus() {
        runCatching { audio.abandonAudioFocusRequest(focus) }
    }

    private fun muteTargets(configs: List<AudioPlaybackConfiguration>) {
        val uid = targetUid
        if (uid < 0) return
        for (c in configs) {
            if (clientUid(c) != uid) continue
            val piid = piid(c)
            if (!muted.add(piid)) continue
            runCatching { setVolume(c, 0f) }
                .onSuccess { Log.d(TAG, "muted player $piid of uid $uid") }
                .onFailure { Log.w(TAG, "mute failed for $piid", it); muted.remove(piid) }
        }
        val alive = configs.mapTo(HashSet()) { piid(it) }
        muted.retainAll(alive)
    }

    private fun setTargetVolume(v: Float) {
        val uid = targetUid
        runCatching {
            for (c in audio.activePlaybackConfigurations) if (clientUid(c) == uid) runCatching { setVolume(c, v) }
        }
    }

    private fun clientUid(c: AudioPlaybackConfiguration): Int =
        AudioPlaybackConfiguration::class.java.getMethod("getClientUid").invoke(c) as Int

    private fun piid(c: AudioPlaybackConfiguration): Int =
        AudioPlaybackConfiguration::class.java.getMethod("getPlayerInterfaceId").invoke(c) as Int

    private fun setVolume(c: AudioPlaybackConfiguration, v: Float) {
        val proxy = AudioPlaybackConfiguration::class.java.getMethod("getPlayerProxy").invoke(c) ?: error("no proxy")
        proxy.javaClass.getMethod("setVolume", Float::class.javaPrimitiveType).invoke(proxy, v)
    }

    // ---------------------------------------------------------------- reflection helpers

    private fun cls(name: String): Class<*> = Class.forName(name)

    private fun audioMethod(name: String, arg: Class<*>) = AudioManager::class.java.getMethod(name, arg)

    companion object {
        private const val TAG = "AutoDisplay.Audio"
        private const val RATE = 16000
        private const val RULE_MATCH_UID = 1 shl 2          // AudioMixingRule.RULE_MATCH_UID
        private const val ROUTE_FLAG_LOOP_BACK_RENDER = 3   // AudioMix.ROUTE_FLAG_RENDER | ROUTE_FLAG_LOOP_BACK
        private const val REMOTE_SUBMIX = 8                 // MediaRecorder.AudioSource.REMOTE_SUBMIX
        private const val THRESHOLD = 300                   // 16bit peak
        private const val RELEASE_MS = 1200

        private val GUIDANCE: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

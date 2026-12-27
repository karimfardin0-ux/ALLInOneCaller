package app.peacemode

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

internal data class CallCapture(val id: String, val label: String, val automatic: Boolean)

internal fun recorderSources(call: Boolean): List<Int> = if (call) listOf(
    MediaRecorder.AudioSource.VOICE_CALL, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC
) else listOf(MediaRecorder.AudioSource.MIC)

internal object VoiceRecorder {
    // SMS dictation and short voice attachments use a separate recorder in the same process.
    private var chatMic: Any? = null
    val chatMicInUse get() = chatMic != null

    fun reserveChatMic(token: Any): Boolean {
        if (state.busy || state.began != null || chatMicInUse) return false
        chatMic = token
        return true
    }

    fun releaseChatMic(token: Any) {
        if (chatMic === token) chatMic = null
    }

    private var session = ""
    private var owner: VoiceRecorderService? = null
    fun isCurrent(token: String?) = token == session && session.isNotEmpty()
    fun attach(service: VoiceRecorderService) { owner = service }
    fun detach(service: VoiceRecorderService) { if (owner === service) owner = null }

    fun finishCall(id: String) {
        if (state.call?.id != id) return
        // This can arrive before the foreground service receives BEGIN.
        if (state.began != null) owner?.save()
        else if (state.busy && owner?.saving != true) cancelled = true
    }
    var cancelled = false
        private set

    data class State(
        val began: Long? = null, val busy: Boolean = false, val message: String? = null,
        val elapsedMs: Long = 0L, val paused: Boolean = false, val amplitude: Float = 0f,
        val call: CallCapture? = null, val micOnly: Boolean = false
    )
    var state = State()
        private set
    val listeners = linkedSetOf<() -> Unit>()

    fun publish(next: State) {
        state = next
        listeners.toList().forEach { listener -> platformOr("Recorder display unavailable", Unit, listener) }
    }

    fun finished(context: Context, message: String) {
        session = ""
        val wasCall = state.call != null
        publish(State(message = message))
        if (wasCall) android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
        PeaceInCallService.live?.recorderIdle()
    }

    fun start(context: Context, call: CallCapture? = null) {
        if (state.busy || state.began != null) return
        if (chatMicInUse) {
            android.widget.Toast.makeText(context, "Voice input is using the microphone.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        session = UUID.randomUUID().toString()
        cancelled = false
        publish(State(busy = true, message = "Starting…", call = call))
        val began = platformOr("Cannot open the voice recorder", false) {
            context.startForegroundService(Intent(context, VoiceRecorderService::class.java)
                .setAction(VoiceRecorderService.BEGIN).putExtra("session", session)) != null
        }
        if (!began) finished(context, "Couldn’t start the microphone. Try again with PeaceMode open.")
    }

    fun pause(context: Context) {
        if (state.call != null) return
        platformOr("Cannot pause the voice recorder", Unit) {
            context.startService(Intent(context, VoiceRecorderService::class.java).setAction(VoiceRecorderService.PAUSE).putExtra("session", session))
        }
    }

    fun resume(context: Context) {
        if (state.call != null) return
        platformOr("Cannot resume the voice recorder", Unit) {
            context.startService(Intent(context, VoiceRecorderService::class.java).setAction(VoiceRecorderService.RESUME).putExtra("session", session))
        }
    }

    fun stop(context: Context) {
        if (state.began == null) return
        platformOr("Cannot stop the voice recorder", Unit) {
            context.startService(Intent(context, VoiceRecorderService::class.java).setAction(VoiceRecorderService.SAVE).putExtra("session", session))
        }
    }
}

class VoiceRecorderService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val saver = Executors.newSingleThreadExecutor()
    private var recorder: MediaRecorder? = null
    private var output: File? = null
    private var startedAt = 0L
    private var segmentStartedElapsed = 0L
    private var elapsedBeforeSegment = 0L
    private var paused = false
    internal var saving = false
        private set
    private var token = ""
    private var call: CallCapture? = null
    private var micOnly = false
    private var silencedAt: Long? = null
    private var blocked = false
    private var failed = false
    private val sample = object : Runnable {
        override fun run() {
            val mic = recorder ?: return
            val elapsed = elapsedBeforeSegment + if (paused) 0L else SystemClock.elapsedRealtime() - segmentStartedElapsed
            if (call != null) {
                val silenced = platformOr("Cannot check microphone status", false) {
                    mic.activeRecordingConfiguration?.isClientSilenced == true
                }
                if (!silenced) silencedAt = null
                else if (elapsed - (silencedAt ?: elapsed.also { silencedAt = it }) >= 1_500L) {
                    blocked = true
                    save()
                    return
                }
            }
            val amplitude = if (paused) 0f else platformOr("Cannot read microphone level", 0f) {
                (mic.maxAmplitude / 32767f).coerceIn(0f, 1f)
            }
            VoiceRecorder.publish(VoiceRecorder.State(began = SystemClock.elapsedRealtime() - elapsed,
                elapsedMs = elapsed, paused = paused, amplitude = amplitude, call = call, micOnly = micOnly,
                message = if (call == null) null else if (micOnly) "Recording call · Mic only" else "Recording call"))
            main.postDelayed(this, 100L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requested = intent?.getStringExtra("session")
        if (!VoiceRecorder.isCurrent(requested)) {
            if (recorder == null && !saving && !VoiceRecorder.state.busy) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            BEGIN -> if (recorder == null && !saving) {
                token = requireNotNull(requested)
                call = VoiceRecorder.state.call
                VoiceRecorder.attach(this)
                begin()
            }
            PAUSE -> if (recorder != null) pauseRecording() else if (!saving) stopSelfResult(startId)
            RESUME -> if (recorder != null) resumeRecording() else if (!saving) stopSelfResult(startId)
            SAVE -> if (recorder == null && !saving) stopSelf() else save()
            else -> if (recorder == null && !saving) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        val capture = call
        micOnly = false
        val began = attachmentOr("Cannot start local recording", false) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                return@attachmentOr false
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, notice(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(ID, notice())
            if (capture != null && (VoiceRecorder.cancelled ||
                    PeaceInCallService.live?.isRecordingTarget(capture.id) != true)) return@attachmentOr false
            val directory = RecordingCatalog.directory(this)
            val cutoff = System.currentTimeMillis() - 24 * 60 * MINUTE
            directory.listFiles()?.filter { it.name.startsWith(".recording-") && it.lastModified() < cutoff }
                ?.forEach { it.delete() }
            recorderSources(capture != null).any { source -> trySource(directory, source) }
        }
        if (!began) {
            releaseRecorder()
            output?.delete()
            output = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            VoiceRecorder.finished(this, if (VoiceRecorder.cancelled) "Recording cancelled."
                else "Recording unavailable. Check microphone access, storage and Android call restrictions.")
            return
        }
        startedAt = System.currentTimeMillis()
        segmentStartedElapsed = SystemClock.elapsedRealtime()
        elapsedBeforeSegment = 0L
        paused = false
        silencedAt = null
        blocked = false
        failed = false
        VoiceRecorder.publish(VoiceRecorder.State(began = segmentStartedElapsed, call = call, micOnly = micOnly))
        if (micOnly) {
            android.widget.Toast.makeText(this, "Mic only. Speakerphone may help capture the other side.",
                android.widget.Toast.LENGTH_SHORT).show()
            refreshNotice()
        }
        main.removeCallbacks(sample)
        main.post(sample)
    }

    @Suppress("DEPRECATION")
    private fun trySource(directory: File, source: Int): Boolean {
        val file = File(directory, ".recording-${UUID.randomUUID()}.m4a")
        var candidate: MediaRecorder? = null
        try {
            val mic = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            candidate = mic
            mic.setAudioSource(source)
            mic.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mic.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mic.setAudioChannels(1)
            mic.setAudioSamplingRate(if (call == null) 44_100 else 16_000)
            mic.setAudioEncodingBitRate(64_000)
            mic.setMaxFileSize(100L * 1024 * 1024)
            mic.setOutputFile(file.absolutePath)
            mic.setOnInfoListener { current, event, _ ->
                if (current === recorder && event == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) save()
            }
            mic.setOnErrorListener { current, _, _ ->
                if (current === recorder) {
                    failed = true
                    save()
                }
            }
            mic.prepare()
            mic.start()
            recorder = mic
            output = file
            micOnly = call != null && source != MediaRecorder.AudioSource.VOICE_CALL
            return true
        } catch (_: Exception) {
            platformOr("Cannot release failed recorder", Unit) { candidate?.release() }
            file.delete()
            return false
        }
    }

    private fun pauseRecording() {
        val mic = recorder ?: return
        if (paused || call != null) return
        val pausedSuccessfully = platformOr("Cannot pause the voice note", false) { mic.pause(); true }
        if (!pausedSuccessfully) return
        elapsedBeforeSegment += SystemClock.elapsedRealtime() - segmentStartedElapsed
        paused = true
        refreshNotice()
        VoiceRecorder.publish(VoiceRecorder.State(began = SystemClock.elapsedRealtime() - elapsedBeforeSegment,
            elapsedMs = elapsedBeforeSegment, paused = true))
    }

    private fun resumeRecording() {
        val mic = recorder ?: return
        if (!paused || call != null) return
        val resumed = platformOr("Cannot resume the voice note", false) { mic.resume(); true }
        if (!resumed) return
        segmentStartedElapsed = SystemClock.elapsedRealtime()
        paused = false
        refreshNotice()
        VoiceRecorder.publish(VoiceRecorder.State(began = segmentStartedElapsed - elapsedBeforeSegment,
            elapsedMs = elapsedBeforeSegment))
    }

    private fun releaseRecorder(): Boolean {
        val mic = recorder ?: return false
        recorder = null
        val stopped = platformOr("Cannot finalize the voice note", false) { mic.stop(); true }
        platformOr("Cannot release the microphone", Unit) { mic.release() }
        return stopped
    }

    internal fun save() {
        if (saving || recorder == null) return
        saving = true
        main.removeCallbacks(sample)
        val file = output
        output = null
        val stopped = releaseRecorder()
        val recordedAt = startedAt
        val capture = call
        val discard = blocked && (silencedAt ?: 0L) < 500L
        VoiceRecorder.publish(VoiceRecorder.State(busy = true, message = "Saving…", call = capture))
        saver.execute {
            val saved = !discard && file != null && stopped && attachmentOr("Cannot save audio", false) {
                val title = if (capture == null) "Voice note"
                    else RecordingCatalog.callRecordingTitle(capture.label, recordedAt)
                PeaceEngine.get(this).store.recordings.save(file, title, recordedAt, call = capture != null)
                true
            }
            file?.delete()
            main.post {
                saving = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                if (VoiceRecorder.isCurrent(token)) VoiceRecorder.finished(this, when {
                    blocked && saved -> "Android muted recording. Partial recording saved."
                    blocked -> "Android muted call recording. No audio saved."
                    !saved -> "Couldn’t save audio. Recording was too short or unavailable."
                    failed -> "Recording interrupted. Partial recording saved."
                    capture != null -> "Saved to Call Recordings."
                    else -> "Voice note saved."
                })
            }
        }
    }

    private fun refreshNotice() {
        platformOr("Cannot update recording notification", Unit) {
            getSystemService(NotificationManager::class.java)?.notify(ID, notice())
        }
    }

    private fun notice(): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Voice recorder", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 5621, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("open_recordings", true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 5622, Intent(this, VoiceRecorderService::class.java)
            .setAction(SAVE).setData(android.net.Uri.parse("peacemode:record/$token")).putExtra("session", token),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_status)
            .setContentTitle(when {
                micOnly -> "Recording call · Mic only"
                call != null -> "Recording call"
                paused -> "Recording paused"
                else -> "Recording a voice note"
            })
            .setContentText("Saved on this device when you stop")
            .setWhen(System.currentTimeMillis() - elapsedBeforeSegment)
            .setOngoing(true).setOnlyAlertOnce(true).setUsesChronometer(!paused).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop & save", stop).build()).build()
    }

    override fun onDestroy() {
        if (recorder != null) {
            save()
        } else {
            output?.delete()
        }
        main.removeCallbacks(sample)
        VoiceRecorder.detach(this)
        saver.shutdown()
        super.onDestroy()
    }

    companion object {
        const val BEGIN = "app.peacemode.START_VOICE_NOTE"
        const val SAVE = "app.peacemode.SAVE_VOICE_NOTE"
        const val PAUSE = "app.peacemode.PAUSE_VOICE_NOTE"
        const val RESUME = "app.peacemode.RESUME_VOICE_NOTE"
        private const val ID = 5620
        private const val CHANNEL = "voice_recording"
    }
}

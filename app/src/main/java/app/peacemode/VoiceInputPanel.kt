package app.peacemode

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.TextUtils
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import java.util.Locale
import kotlin.math.sin
import kotlin.math.sqrt

internal class VoiceInputPanel(
    private val activity: MainActivity,
    private val insert: (String) -> Unit,
    private val send: (String) -> Unit,
    private val attach: (Attachment) -> Unit,
    close: () -> Unit
) {
    private enum class State { READY, LISTENING, RECOGNIZING, RECORDING }

    private val ui = activity.ui
    private val main = Handler(Looper.getMainLooper())
    private val canDictate = Build.VERSION.SDK_INT >= 31 && platformOr("Cannot check offline speech", false) {
        SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)
    }
    private var state = State.READY
    private var closed = false
    private val micToken = Any()
    private var recognizer: SpeechRecognizer? = null
    private var recorder: MediaRecorder? = null
    private var recording: Attachment? = null
    private var recordingStart = 0L
    private var transcript = ""

    private val waveform = VoiceWaveform(ui)
    private val status = ui.text("", 13, ui.palette.muted).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val preview = ui.text("", 16).apply {
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }
    private val listen = ui.button("Listen", primary = true) {
        when (state) {
            State.READY -> startDictation()
            State.LISTENING -> stopDictation()
            State.RECORDING -> finishRecording(keep = true)
            State.RECOGNIZING -> Unit
        }
    }
    private val record = ui.button("Voice note") { startRecording() }
    private val transcriptActions = ui.row().apply {
        addView(ui.button("Insert") { deliver(insert) }, ui.weighted())
        addView(ui.horizontalSpace(7))
        addView(ui.button("Send SMS", primary = true) { deliver(send) }, ui.weighted())
    }
    val view = ui.card(10).apply {
        addView(ui.row().apply {
            addView(ui.text("Voice input", 16, medium = true), ui.weighted())
            addView(ui.button("Close", click = close))
        })
        addView(status)
        addView(waveform, LinearLayout.LayoutParams(-1, ui.dp(29)))
        addView(preview)
        addView(transcriptActions)
        addView(ui.row().apply {
            addView(listen, ui.weighted())
            addView(ui.horizontalSpace(7).apply { visibility = if (canDictate) View.VISIBLE else View.GONE })
            addView(record, ui.weighted())
        })
    }

    private val finishSpeech = Runnable { finishDictation() }
    private val finishNote = Runnable { finishRecording(keep = true) }
    private val recordPulse = object : Runnable {
        private var lastSecond = -1L
        override fun run() {
            val active = recorder ?: return
            val amplitude = platformOr("Cannot read voice note level", 0) { active.maxAmplitude }
            waveform.level = sqrt(amplitude.coerceIn(0, 32767) / 32767f)
            val seconds = (SystemClock.elapsedRealtime() - recordingStart) / 1000
            if (seconds != lastSecond) {
                lastSecond = seconds
                status.text = "Recording · ${seconds}s"
            }
            main.postDelayed(this, 100L)
        }
    }

    fun start() {
        if (canDictate) startDictation()
        else render("Offline dictation is unavailable on this device. You can record a voice note.")
    }

    fun close() {
        closed = true
        stopRecognizer()
        finishRecording(keep = false)
        main.removeCallbacksAndMessages(null)
        waveform.active = false
    }

    private fun startDictation() {
        if (closed || state != State.READY || !canDictate || Build.VERSION.SDK_INT < 31) return
        val local = platformOr("Could not open the offline speech recognizer", null) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(activity)
        }
        if (local == null) {
            render("Offline dictation could not start. Try a voice note.")
            return
        }
        if (!VoiceRecorder.reserveChatMic(micToken)) {
            local.destroy()
            render("Microphone in use. Stop the other recording first.")
            return
        }
        recognizer = local
        transcript = ""
        state = State.LISTENING
        local.setRecognitionListener(object : RecognitionListener {
            private fun current() = !closed && recognizer === local

            override fun onReadyForSpeech(params: Bundle?) {
                if (current() && state == State.LISTENING) status.text = "Listening on this device…"
            }

            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                if (current() && state == State.LISTENING) waveform.level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onEndOfSpeech() {
                if (current()) waitingForSpeechResult()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!current()) return
                val text = recognized(partialResults) ?: return
                transcript = text
                renderTranscript()
            }

            override fun onResults(results: Bundle?) {
                if (!current()) return
                recognized(results)?.let { transcript = it }
                finishDictation()
            }

            override fun onError(error: Int) {
                if (!current()) return
                val message = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech picked up. Tap Listen to try again."
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        "Offline speech is unavailable for this device language."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone access is required for voice input."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The microphone is busy. Try again."
                    else -> "Offline dictation couldn’t complete. Try again or record a voice note."
                }
                finishDictation(message)
            }
        })
        render("Starting offline dictation…")
        val started = platformOr("Could not start offline dictation", false) {
            local.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
            true
        }
        if (!started) finishDictation("Offline dictation could not start.")
    }

    private fun recognized(result: Bundle?): String? = result?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        ?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty)

    private fun stopDictation() {
        waitingForSpeechResult()
        if (!platformOr("Could not stop offline dictation", false) { recognizer?.stopListening(); true }) finishDictation()
    }

    private fun waitingForSpeechResult() {
        if (state != State.LISTENING) return
        state = State.RECOGNIZING
        render("Finishing dictation…")
        main.postDelayed(finishSpeech, 6_000L)
    }

    private fun finishDictation(message: String? = null) {
        stopRecognizer()
        state = State.READY
        render(message ?: if (transcript.isEmpty()) "No speech picked up. Tap Listen to try again." else "Ready to insert or send")
    }

    private fun stopRecognizer() {
        main.removeCallbacks(finishSpeech)
        val active = recognizer ?: return
        recognizer = null
        VoiceRecorder.releaseChatMic(micToken)
        platformOr("Cannot release offline dictation", Unit) {
            try {
                active.cancel()
            } finally {
                active.destroy()
            }
        }
    }

    private fun deliver(action: (String) -> Unit) {
        val text = transcript.takeIf(String::isNotBlank) ?: return
        if (closed) return
        close()
        action(text)
    }

    @Suppress("DEPRECATION")
    private fun startRecording() {
        if (closed || state != State.READY) return
        val file = AttachmentFiles.newFile(activity, "audio/mp4", "Voice note.m4a")
        if (!VoiceRecorder.reserveChatMic(micToken)) {
            render("Microphone in use. Stop the other recording first.")
            return
        }
        recording = file
        val began = attachmentOr("Cannot record a voice note", false) {
            val next = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(activity) else MediaRecorder()
            recorder = next
            next.setOnErrorListener { failed, _, _ ->
                if (recorder === failed) {
                    finishRecording(keep = false)
                    render("Recording stopped. Try again.")
                }
            }
            next.setAudioSource(MediaRecorder.AudioSource.MIC)
            next.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            next.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            next.setAudioChannels(1)
            next.setAudioEncodingBitRate(32_000)
            next.setOutputFile(AttachmentFiles.file(activity, file).absolutePath)
            next.prepare()
            next.start()
            true
        }
        if (!began) {
            finishRecording(keep = false)
            render("Couldn’t start recording. Check that the microphone is available.")
            return
        }
        recordingStart = SystemClock.elapsedRealtime()
        state = State.RECORDING
        render("Recording · 0s")
        main.post(recordPulse)
        // At 32 kbps, a one-minute note has room for MMS headers under the usual 300 KB cap.
        main.postDelayed(finishNote, 60_000L)
    }

    private fun finishRecording(keep: Boolean) {
        main.removeCallbacks(finishNote)
        main.removeCallbacks(recordPulse)
        val active = recorder
        VoiceRecorder.releaseChatMic(micToken)
        recorder = null
        val file = recording
        recording = null
        val wasRecording = state == State.RECORDING
        val stopped = active != null && wasRecording &&
            platformOr("Cannot finish the voice note", false) { active.stop(); true }
        if (active != null) platformOr("Cannot release the recorder", Unit) { active.release() }
        if (wasRecording) state = State.READY
        if (file == null) return
        val stored = AttachmentFiles.file(activity, file)
        val size = stored.length()
        if (!closed && keep && stopped && size > 0L) {
            close()
            attach(file.copy(size = size))
        } else {
            stored.delete()
            if (keep && !closed) render("The voice note was too short. Try recording again.")
        }
    }

    private fun render(message: String) {
        status.text = message
        waveform.active = state == State.LISTENING || state == State.RECORDING
        waveform.visibility = if (waveform.active) View.VISIBLE else View.GONE
        listen.visibility = if (canDictate || state == State.RECORDING) View.VISIBLE else View.GONE
        listen.isEnabled = state != State.RECOGNIZING
        listen.text = when (state) {
            State.READY -> "Listen"
            State.LISTENING -> "Stop"
            State.RECOGNIZING -> "Finishing…"
            State.RECORDING -> "Attach voice note"
        }
        record.visibility = if (state == State.READY) View.VISIBLE else View.GONE
        renderTranscript()
    }

    private fun renderTranscript() {
        val visible = state != State.RECORDING && transcript.isNotBlank()
        preview.text = transcript
        preview.visibility = if (visible) View.VISIBLE else View.GONE
        transcriptActions.visibility = if (visible) View.VISIBLE else View.GONE
    }
}

private class VoiceWaveform(ui: PeaceUi) : View(ui.activity) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ui.palette.accent
        strokeWidth = ui.dp(3).toFloat()
        strokeCap = Paint.Cap.ROUND
    }
    private var phase = 0f
    var level = 0f
        set(value) { field = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f; invalidate() }
    private val pulse = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
        duration = 900L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }
    var active = false
        set(value) {
            if (value == field) return
            field = value
            if (value && ValueAnimator.areAnimatorsEnabled()) pulse.start() else pulse.cancel()
            if (!value) level = 0f
        }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val middle = height / 2f
        val spacing = paint.strokeWidth * 2.7f
        for (bar in -5..5) {
            val envelope = 1f - kotlin.math.abs(bar) / 7f
            val scale = .4f + .6f * ((sin(phase + bar * .8f) + 1f) / 2f)
            val half = middle * (.18f + .76f * level) * envelope * scale
            val x = width / 2f + bar * spacing
            canvas.drawLine(x, middle - half, x, middle + half, paint)
        }
    }

    override fun onDetachedFromWindow() {
        active = false
        super.onDetachedFromWindow()
    }
}

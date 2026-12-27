package app.peacemode

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.Telephony
import android.text.format.DateFormat
import android.view.Gravity
import android.widget.TextView
import java.util.Date
import java.util.concurrent.Executors

class ModeAlarmActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val tasks = Executors.newSingleThreadExecutor()
    private val engine get() = PeaceEngine.get(this)
    private lateinit var ui: PeaceUi
    private lateinit var clock: TextView
    private lateinit var summary: TextView
    private var shown: String? = null
    private var reading = false
    private var nextSummaryAt = 0L
    private val refresh = object : Runnable {
        override fun run() {
            val alarm = activeAlarm()
            if (alarm == null) { finish(); return }
            if (shown != alarm.id) render(alarm)
            val now = System.currentTimeMillis()
            clock.text = DateFormat.getTimeFormat(this@ModeAlarmActivity).format(Date(now))
            if (!reading && now >= nextSummaryAt) {
                reading = true
                nextSummaryAt = now + 3_000L
                tasks.execute {
                    val text = alarmSummary(alarm)
                    main.post {
                        reading = false
                        if (shown == alarm.id && !isFinishing && !isDestroyed) summary.text = text
                    }
                }
            }
            main.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        volumeControlStream = AudioManager.STREAM_ALARM
        ui = PeaceUi(this)
        Appearance.styleSystemBars(window, ui.dark, ui.palette.background)
        val alarm = activeAlarm()
        if (alarm == null) finish() else render(alarm)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        activeAlarm()?.let(::render) ?: finish()
    }

    override fun onStart() {
        super.onStart()
        if (!isFinishing) main.post(refresh)
    }

    override fun onResume() {
        super.onResume()
        main.post {
            if (!isFinishing && !isDestroyed) activeAlarm()?.let {
                if (ModeAlarmService.ringingId != it.id) startModeAlarmAudio(this, it.id)
            }
        }
    }

    override fun onStop() {
        main.removeCallbacks(refresh)
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        tasks.shutdown()
        super.onDestroy()
    }

    private fun activeAlarm(): ModeAlarm? = platformOr("Cannot open the mode-end alarm", null) {
        engine.store.modeAlarms.ringing(engine.now().wall)?.takeIf { it.id == intent.getStringExtra("mode_alarm_id") }
    }

    private fun render(alarm: ModeAlarm) {
        shown = alarm.id
        nextSummaryAt = 0L
        val content = ui.col().apply {
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24))
            gravity = Gravity.CENTER_VERTICAL
            clock = ui.headline(DateFormat.getTimeFormat(this@ModeAlarmActivity).format(Date()), 52)
            addView(clock)
            addView(ui.space(12))
            addView(ui.headline("${alarm.name} ended", 29))
            addView(ui.space(14))
            summary = ui.note("Loading activity during this mode…")
            addView(ui.card().apply { addView(summary) })
            addView(ui.space(18))
            addView(ui.button("Dismiss", primary = true) { complete(alarm, snooze = false) }.apply { minimumHeight = ui.dp(58) })
            addView(ui.space(10))
            addView(ui.button("Snooze +5 min") { complete(alarm, snooze = true) }.apply { minimumHeight = ui.dp(58) })
        }
        setContentView(ui.scroll(content).apply {
            isFillViewport = true
            setBackgroundColor(ui.palette.background)
        })
    }

    private fun complete(alarm: ModeAlarm, snooze: Boolean) {
        if (finishModeAlarm(this, alarm.id, snooze)) finish()
    }

    private fun alarmSummary(alarm: ModeAlarm): String {
        val range = arrayOf(alarm.startedAt.toString(), alarm.endedAt.toString())
        val calls = if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            platformOr<Int?>("Cannot read missed calls for the alarm", null) {
                contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls._ID),
                    "${CallLog.Calls.DATE} BETWEEN ? AND ? AND ${CallLog.Calls.TYPE} IN (?,?,?)",
                    range + arrayOf(CallLog.Calls.MISSED_TYPE.toString(), CallLog.Calls.REJECTED_TYPE.toString(),
                        CallLog.Calls.BLOCKED_TYPE.toString()), null)?.use { it.count }
            }
        } else null
        val sms = if (checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
            platformOr<Int?>("Cannot read SMS for the alarm", null) {
                contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                    "${Telephony.Sms.DATE} BETWEEN ? AND ?", range, null)?.use { it.count }
            }
        } else null
        val local = platformOr("Cannot read saved activity for the alarm", 0 to 0) {
            engine.store.alarmActivityCounts(alarm.startedAt, alarm.endedAt)
        }
        val callLine = if (calls == null) "${local.first} screened calls" else "$calls missed or declined calls"
        val smsLine = if (sms != null) "${sms + local.second} incoming messages"
            else "${local.second} PeaceMode messages · SMS history unavailable"
        return "$callLine\n$smsLine"
    }
}

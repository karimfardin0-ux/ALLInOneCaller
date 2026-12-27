package app.peacemode

import android.app.AlarmManager
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

internal class ClockRecorderPage(private val activity: MainActivity) {
    private val ui get() = activity.ui
    private val prefs get() = activity.getSharedPreferences("clock_recorder", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private enum class MainMode { CLOCK, RECORDER, HISTORY }
    private enum class ClockMode { WORLD, TIMER, STOPWATCH }
    private data class City(val name: String, val zone: String)
    private data class CityViews(val time: TextView, val offset: TextView, val difference: TextView)

    private var mainMode = MainMode.entries.find { it.name == prefs.getString("main_mode", null) } ?: MainMode.CLOCK
    private var clockMode = ClockMode.entries.find { it.name == prefs.getString("clock_mode", null) } ?: ClockMode.WORLD
    private var cities = loadCities()
    private var host: FrameLayout? = null
    private var mainSwitch: LinearLayout? = null
    private var clockSwitch: LinearLayout? = null
    private var mainPage: View? = null
    private var clockPageHost: FrameLayout? = null
    private var worldLocalTime: TextView? = null
    private val cityViews = linkedMapOf<String, CityViews>()
    private var timerTime: TextView? = null
    private var timerProgress: ClockProgressView? = null
    private var timerFields: List<EditText> = emptyList()
    private var timerStatus: TextView? = null
    private var stopwatchTime: TextView? = null
    private var lapList: ListView? = null
    private var lapAdapter: BaseAdapter? = null
    private var amplitude: AmplitudeBars? = null
    private var recordingTime: TextView? = null
    private var elapsedTimerActive = false
    private var timerAction: TextView? = null
    private var timerPause: TextView? = null
    private var stopwatchAction: TextView? = null
    private var lapButton: TextView? = null
    private var recordButton: TextView? = null
    private var pauseButton: TextView? = null
    private var saveButton: TextView? = null
    private var recordStatus: TextView? = null
    private val boot = Settings.Global.getInt(activity.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private var timerRunning = prefs.getBoolean("timer_running", false)
    private var timerDurationMs = prefs.getLong("timer_duration_ms", 5 * 60_000L).coerceAtLeast(1L)
    private var timerEndAt = prefs.getLong("timer_end_at", 0L)
    private var pausedTimerRemaining = prefs.getLong("timer_paused_remaining", 0L)
    private var stopwatchRunning = prefs.getBoolean("stopwatch_running", false) &&
        prefs.getInt("stopwatch_boot", boot) == boot && prefs.getLong("stopwatch_started", 0) <= SystemClock.elapsedRealtime()
    private var stopwatchElapsed = prefs.getLong("stopwatch_elapsed", 0L)
    private var stopwatchStarted = prefs.getLong("stopwatch_started", 0L)
    private val laps = loadLaps()

    private val timerTick = object : Runnable {
        override fun run() {
            if (!elapsedTimerActive) return
            updateClocks()
            val interval = if (mainMode == MainMode.CLOCK && clockMode == ClockMode.STOPWATCH && stopwatchRunning) 30L else 250L
            main.postDelayed(this, interval)
        }
    }
    private val recorderChanged: () -> Unit = { updateRecorder() }

    fun install(body: LinearLayout) {
        mainPage?.animate()?.cancel()
        body.removeAllViews()
        body.addView(mainSwitcher())
        host = FrameLayout(activity)
        body.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
        mainPage = buildMainPage()
        host?.addView(mainPage, FrameLayout.LayoutParams(-1, -1))
        if (elapsedTimerActive) syncRecorderPage()
    }

    private fun syncRecorderPage() {
        if (elapsedTimerActive && mainMode == MainMode.RECORDER) {
            VoiceRecorder.listeners.add(recorderChanged)
            updateRecorder()
        } else VoiceRecorder.listeners.remove(recorderChanged)
        activity.recordingsSettings.setInlineActive(elapsedTimerActive && mainMode == MainMode.HISTORY)
    }

    fun openHistory() = switchMain(MainMode.HISTORY)

    fun openRecorder() = switchMain(MainMode.RECORDER)

    private fun switchMain(next: MainMode) {
        if (mainMode == next) return
        mainMode = next
        prefs.edit().putString("main_mode", next.name).apply()
        if (mainSwitch != null) refreshMainSwitch()
        showMainPage(animate = true)
    }

    fun onHostResume() {
        elapsedTimerActive = true
        timerRunning = prefs.getBoolean("timer_running", false)
        timerEndAt = prefs.getLong("timer_end_at", 0L)
        if (timerRunning) ClockTimerAlarm.restore(activity)
        syncRecorderPage()
        main.removeCallbacks(timerTick)
        main.post(timerTick)
    }

    fun onHostPause() {
        elapsedTimerActive = false
        main.removeCallbacks(timerTick)
        VoiceRecorder.listeners.remove(recorderChanged)
        activity.recordingsSettings.setInlineActive(false)
    }

    fun onPageHidden() = onHostPause()

    fun close() {
        onHostPause()
        mainPage = null
        host = null
    }

    private fun mainSwitcher(): View =
        segment(listOf("Clock", "Recorder", "History"), mainMode.name) {
            switchMain(MainMode.valueOf(it.uppercase()))
        }.also { mainSwitch = it }

    private fun refreshMainSwitch() {
        val old = mainSwitch ?: return
        val parent = old.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(old)
        parent.removeView(old)
        parent.addView(mainSwitcher(), index)
    }

    private fun showMainPage(animate: Boolean) {
        val container = host ?: return
        mainPage?.animate()?.cancel()
        container.removeAllViews()
        val next = buildMainPage()
        mainPage = next
        container.addView(next, FrameLayout.LayoutParams(-1, -1))
        if (animate && container.width > 0) {
            next.translationX = container.width * if (mainMode == MainMode.RECORDER) .1f else -.1f
            next.alpha = .86f
            next.animate().translationX(0f).alpha(1f).setDuration(180L).start()
        }
        syncRecorderPage()
    }

    private fun buildMainPage(): View = when (mainMode) {
        MainMode.CLOCK -> buildClockWorkspace()
        MainMode.RECORDER -> buildRecorderWorkspace()
        MainMode.HISTORY -> activity.recordingsSettings.inlineList()
    }

    private fun buildClockWorkspace(): View {
        val root = ui.col()
        clockSwitch = segment(listOf("World Clock", "Timer", "Stopwatch"), clockMode.name) { choice ->
            clockMode = when (choice) {
                "Timer" -> ClockMode.TIMER
                "Stopwatch" -> ClockMode.STOPWATCH
                else -> ClockMode.WORLD
            }
            prefs.edit().putString("clock_mode", clockMode.name).apply()
            showClockPage()
        }.also(root::addView)
        clockPageHost = FrameLayout(activity)
        root.addView(clockPageHost, LinearLayout.LayoutParams(-1, 0, 1f))
        showClockPage()
        return root
    }

    private fun showClockPage() {
        val frame = clockPageHost ?: return
        val old = frame.getChildAt(0)
        old?.animate()?.cancel()
        worldLocalTime = null
        cityViews.clear()
        timerFields = emptyList()
        timerTime = null
        timerStatus = null
        timerProgress = null
        stopwatchTime = null
        lapList = null
        lapAdapter = null
        val next = when (clockMode) {
            ClockMode.WORLD -> worldClockPage()
            ClockMode.TIMER -> timerPage()
            ClockMode.STOPWATCH -> stopwatchPage()
        }
        frame.removeAllViews()
        frame.addView(next, FrameLayout.LayoutParams(-1, -1))
        if (old != null) {
            next.translationX = frame.width * .08f
            next.alpha = .72f
            next.animate().translationX(0f).alpha(1f).setDuration(190L)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        refreshClockSwitch()
    }

    private fun refreshClockSwitch() {
        val current = clockMode.name
        val old = clockSwitch ?: return
        val parent = old.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(old)
        val replacement = segment(listOf("World Clock", "Timer", "Stopwatch"), current) { choice ->
            clockMode = when (choice) {
                "Timer" -> ClockMode.TIMER
                "Stopwatch" -> ClockMode.STOPWATCH
                else -> ClockMode.WORLD
            }
            prefs.edit().putString("clock_mode", clockMode.name).apply()
            showClockPage()
        }
        parent.removeView(old)
        parent.addView(replacement, index)
        clockSwitch = replacement
    }

    private fun worldClockPage(): View {
        cityViews.clear()
        val content = ui.col()
        content.addView(ui.card().apply {
            addView(ui.text("IST", 14, ui.palette.muted, true))
            worldLocalTime = digits("--:--:--", 48)
            addView(worldLocalTime)
            addView(ui.note("India Standard Time · UTC+05:30"))
        })
        content.addView(ui.space(9))
        content.addView(ui.row().apply {
            addView(ui.text("World cities", 19, medium = true).apply {
                isAccessibilityHeading = true
            }, ui.weighted())
            addView(ui.button("+ Add City") { addCity() })
        })
        cities.forEach { city ->
            val row = ui.card(13)
            val label = ui.text(city.name, 17, medium = true)
            val time = ui.text("--:--", 26, medium = true)
            val offset = ui.note("")
            val difference = ui.note("")
            cityViews[city.zone] = CityViews(time, offset, difference)
            row.addView(ui.row().apply {
                addView(label, ui.weighted())
                addView(ui.iconButton("Remove ${city.name}", "CLOSE") {
                    cities = cities.filterNot { it.zone == city.zone }.toMutableList()
                    saveCities()
                    showClockPage()
                })
            })
            row.addView(time)
            row.addView(offset)
            row.addView(difference)
            content.addView(row)
            content.addView(ui.space(7))
        }
        val scroll = ui.scroll(content)
        updateClocks()
        return ui.attachFastScroller(scroll, label = "Fast scroll world clocks")
    }

    private fun addCity() {
        val available = cityChoices.filterNot { choice -> cities.any { it.zone == choice.zone } }
        if (available.isEmpty()) {
            activity.toast("All suggested cities are already shown.")
            return
        }
        val labels = available.map { "${it.name} · ${it.zone}" }.toTypedArray()
        AlertDialog.Builder(activity).setTitle("Add a city").setItems(labels) { dialog, index ->
            cities.add(available[index])
            saveCities()
            showClockPage()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun timerPage(): View {
        val scrollContent = ui.col()
        val timerCard = ui.card().apply {
            val dial = FrameLayout(activity).apply {
                val ring = ClockProgressView(activity).also { timerProgress = it }
                addView(ring, FrameLayout.LayoutParams(ui.dp(205), ui.dp(205), Gravity.CENTER))
                timerTime = digits(formatTimer(timerRemaining()), 32)
                addView(timerTime, FrameLayout.LayoutParams(ui.dp(155), ui.dp(90), Gravity.CENTER))
                layoutParams = LinearLayout.LayoutParams(-1, ui.dp(230))
            }
            addView(dial)
            addView(ui.space(4))
            val fields = timerInputFields(timerDurationMs)
            timerFields = fields
            addView(ui.row().apply {
                listOf("HH", "MM", "SS").forEachIndexed { index, label ->
                    if (index > 0) addView(ui.horizontalSpace(7))
                    val field = fields[index]
                    addView(ui.col().apply {
                        addView(field, LinearLayout.LayoutParams(-1, -2))
                        addView(ui.text(label, 12, ui.palette.muted, true).apply { gravity = Gravity.CENTER })
                    }, ui.weighted())
                }
            })
            addView(ui.space(6))
            addView(ui.row().apply {
                listOf("5m" to 5, "15m" to 15, "25m" to 25, "45m" to 45).forEachIndexed { index, preset ->
                    if (index > 0) addView(ui.horizontalSpace(5))
                    addView(ui.compactButton(preset.first) {
                        setTimerInputs(preset.second * 60_000L)
                    }, ui.weighted())
                }
            })
            addView(ui.space(7))
            addView(ui.row().apply {
                addView(ui.button(if (timerRunning) "Running" else "Start", primary = true) {
                    if (timerRunning) return@button
                    if (timerEndAt > 0 && pausedTimerRemaining == 0L) resetTimer()
                    else startTimer(readTimerInputs())
                }.also { timerAction = it }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Pause") { pauseTimer() }.also { timerPause = it }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Reset") { resetTimer() }, ui.weighted())
            })
            timerStatus = ui.note("")
            addView(timerStatus)
            if (Build.VERSION.SDK_INT >= 31 && !canScheduleExact()) {
                addView(ui.button("Allow exact timer alerts") { requestExactAlarmAccess() })
            }
        }
        scrollContent.addView(timerCard)
        val scroll = ui.scroll(scrollContent)
        updateTimer()
        return ui.attachFastScroller(scroll, label = "Fast scroll timer")
    }

    private fun timerInputFields(duration: Long): List<EditText> {
        val total = duration.coerceAtLeast(0L) / 1000
        val values = listOf((total / 3600).toInt(), (total / 60 % 60).toInt(), (total % 60).toInt())
        return values.map { value ->
            ui.input(value.toString().padStart(2, '0'), "00", numeric = true).apply {
                filters = arrayOf(android.text.InputFilter.LengthFilter(2))
                gravity = Gravity.CENTER
                setText(value.toString().padStart(2, '0'))
            }
        }
    }

    private fun setTimerInputs(duration: Long) {
        if (timerRunning) { activity.toast("Pause or reset the timer first."); return }
        resetTimer()
        timerDurationMs = duration
        timerFields.forEachIndexed { index, field ->
            val seconds = duration / 1000
            val value = when (index) {
                0 -> seconds / 3600
                1 -> seconds / 60 % 60
                else -> seconds % 60
            }
            field.setText(value.toString().padStart(2, '0'))
        }
        prefs.edit().putLong("timer_duration_ms", duration).apply()
        updateTimer()
    }

    private fun readTimerInputs(): Long {
        val values = timerFields.map { it.text.toString().toLongOrNull() ?: 0L }
        val hours = values.getOrElse(0) { 0L }.coerceAtLeast(0)
        val minutes = values.getOrElse(1) { 0L }
        val seconds = values.getOrElse(2) { 0L }
        if (minutes !in 0..59 || seconds !in 0..59) return -1L
        return (hours * 3600 + minutes * 60 + seconds) * 1000L
    }

    private fun startTimer(duration: Long) {
        if (duration <= 0L) {
            activity.toast(if (duration < 0) "Minutes and seconds must be 00–59." else "Enter a timer duration.")
            return
        }
        val remaining = if (pausedTimerRemaining > 0L) pausedTimerRemaining else duration
        timerDurationMs = duration
        timerEndAt = System.currentTimeMillis() + remaining
        timerRunning = true
        pausedTimerRemaining = 0L
        prefs.edit().putBoolean("timer_running", true).putLong("timer_duration_ms", duration)
            .putLong("timer_end_at", timerEndAt).putLong("timer_paused_remaining", 0L).apply()
        prefs.edit().putLong("timer_elapsed_end", SystemClock.elapsedRealtime() + remaining)
            .putInt("timer_boot", boot).apply()
        ClockTimerAlarm.restore(activity)
        updateTimer()
    }

    private fun pauseTimer() {
        if (!timerRunning) return
        pausedTimerRemaining = timerRemaining()
        timerRunning = false
        ClockTimerAlarm.cancel(activity)
        prefs.edit().putBoolean("timer_running", false).putLong("timer_paused_remaining", pausedTimerRemaining).apply()
        updateTimer()
    }

    private fun resetTimer() {
        timerRunning = false
        timerEndAt = 0L
        pausedTimerRemaining = 0L
        ClockTimerAlarm.cancel(activity)
        platformOr("Cannot stop timer alert", Unit) { activity.stopService(Intent(activity, ClockTimerAlarmService::class.java)) }
        prefs.edit().putBoolean("timer_running", false).putLong("timer_end_at", 0L)
            .putLong("timer_paused_remaining", 0L).apply()
        updateTimer()
    }

    private fun timerRemaining(): Long = when {
        timerRunning -> ClockTimerAlarm.remaining(activity)
        timerEndAt > 0 && pausedTimerRemaining == 0L -> 0L
        pausedTimerRemaining > 0L -> pausedTimerRemaining
        else -> timerDurationMs
    }

    private fun updateTimer() {
        val remaining = timerRemaining()
        timerTime?.text = formatTimer(remaining)
        val progress = if (timerDurationMs <= 0L) 0f
            else (1f - remaining.toFloat() / timerDurationMs.toFloat()).coerceIn(0f, 1f)
        timerProgress?.progress = progress
        if (timerRunning && remaining == 0L) {
            ClockTimerAlarm.complete(activity)
            timerRunning = false
        }
        val complete = !timerRunning && timerEndAt > 0 && remaining == 0L
        timerFields.forEach { it.isEnabled = !timerRunning && pausedTimerRemaining == 0L && !complete }
        timerAction?.text = when {
            complete -> "Dismiss"
            timerRunning -> "Running"
            pausedTimerRemaining > 0L -> "Resume"
            else -> "Start"
        }
        timerAction?.isEnabled = !timerRunning
        timerPause?.isEnabled = timerRunning
        timerStatus?.text = when {
            timerRunning && !prefs.getBoolean("timer_armed", false) -> "Keep PeaceMode open. Android could not schedule an alert."
            timerRunning && !prefs.getBoolean("timer_exact", false) -> "Allow Alarms & reminders for an exact completion alert."
            timerRunning -> "Exact alert scheduled"
            remaining == 0L && timerEndAt > 0L -> "Timer complete"
            else -> ""
        }
    }

    private fun requestExactAlarmAccess() {
        if (Build.VERSION.SDK_INT >= 31) {
            activity.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                .setData(Uri.parse("package:${activity.packageName}")))
        }
    }

    private fun canScheduleExact(): Boolean = Build.VERSION.SDK_INT < 31 ||
        platformOr("Cannot check exact alarms", false) { activity.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true }

    private fun stopwatchPage(): View {
        val root = ui.col()
        root.addView(ui.card().apply {
            stopwatchTime = digits(formatStopwatch(stopwatchCurrent()), 48)
            addView(stopwatchTime)
            addView(ui.space(8))
            addView(ui.row().apply {
                addView(ui.button(if (stopwatchRunning) "Pause" else "Start", primary = true) {
                    if (stopwatchRunning) pauseStopwatch() else startStopwatch()
                    updateStopwatch()
                }.also { stopwatchAction = it }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Lap") { addLap() }.apply { isEnabled = stopwatchRunning; lapButton = this }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Reset") { resetStopwatch() }, ui.weighted())
            })
        })
        val lapsAdapter = object : BaseAdapter() {
            override fun getCount() = laps.size
            override fun getItem(position: Int) = laps[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                ui.row().apply {
                    setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
                    addView(ui.text("Lap ${laps.size - position}", 15, medium = true), ui.weighted())
                    addView(ui.text(formatStopwatch(laps[laps.size - position - 1]), 16, ui.palette.muted))
                    background = ui.ripple(ui.palette.surface, 10)
                }
        }
        lapAdapter = lapsAdapter
        lapList = ListView(activity).apply {
            divider = null
            dividerHeight = ui.dp(1)
            adapter = lapsAdapter
        }
        root.addView(ui.text("Laps", 17, medium = true).apply {
            setPadding(0, ui.dp(12), 0, ui.dp(6))
        })
        root.addView(ui.attachFastScroller(lapList!!, label = "Fast scroll laps"),
            LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    private fun startStopwatch() {
        if (stopwatchRunning) return
        stopwatchStarted = SystemClock.elapsedRealtime()
        stopwatchRunning = true
        prefs.edit().putBoolean("stopwatch_running", true).putInt("stopwatch_boot", boot).putLong("stopwatch_started", stopwatchStarted).apply()
    }

    private fun pauseStopwatch() {
        if (!stopwatchRunning) return
        stopwatchElapsed = stopwatchCurrent()
        stopwatchRunning = false
        prefs.edit().putBoolean("stopwatch_running", false).putLong("stopwatch_elapsed", stopwatchElapsed).apply()
    }

    private fun resetStopwatch() {
        stopwatchRunning = false
        stopwatchElapsed = 0L
        stopwatchStarted = 0L
        laps.clear()
        prefs.edit().putBoolean("stopwatch_running", false).putLong("stopwatch_elapsed", 0L)
            .putLong("stopwatch_started", 0L).remove("stopwatch_laps").apply()
        lapAdapter?.notifyDataSetChanged()
        updateStopwatch()
    }

    private fun addLap() {
        if (!stopwatchRunning) return
        laps += stopwatchCurrent()
        prefs.edit().putString("stopwatch_laps", org.json.JSONArray(laps).toString()).apply()
        lapAdapter?.notifyDataSetChanged()
        lapList?.smoothScrollToPosition(0)
    }

    private fun stopwatchCurrent(): Long = stopwatchElapsed +
        if (stopwatchRunning) (SystemClock.elapsedRealtime() - stopwatchStarted).coerceAtLeast(0L) else 0L

    private fun updateStopwatch() {
        stopwatchTime?.text = formatStopwatch(stopwatchCurrent())
        val label = if (stopwatchRunning) "Pause" else "Start"
        if (stopwatchAction?.text != label) stopwatchAction?.text = label
        lapButton?.isEnabled = stopwatchRunning
    }

    private fun buildRecorderWorkspace(): View {
        val root = ui.col()
        root.addView(ui.card().apply {
            val time = digits(formatStopwatch(VoiceRecorder.state.elapsedMs), 48)
            recordingTime = time
            addView(time)
            val bars = AmplitudeBars(activity).apply {
                layoutParams = LinearLayout.LayoutParams(-1, ui.dp(70))
            }
            amplitude = bars
            addView(bars)
            addView(ui.row().apply {
                addView(ui.button("Record", primary = true) {
                    if (VoiceRecorder.state.began == null && !VoiceRecorder.state.busy)
                        activity.recordingsSettings.startInlineRecording()
                }.also { recordButton = it }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Pause") {
                    if (VoiceRecorder.state.paused) activity.recordingsSettings.resumeInlineRecording()
                    else activity.recordingsSettings.pauseInlineRecording()
                }.also { pauseButton = it }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Stop & Save", danger = true) {
                    activity.recordingsSettings.stopInlineRecording()
                }.also { saveButton = it }, ui.weighted())
            })
            addView(ui.space(4))
            addView(ui.note("").also { recordStatus = it })
            addView(ui.button("Import audio or voicemail") { activity.pickRecordingImport() })
        })
        root.addView(ui.space(10))
        root.addView(ui.button("View recording history") { openHistory() })
        updateRecorder()
        return ui.scroll(root)
    }

    private fun updateRecorder() {
        if (mainMode != MainMode.RECORDER) return
        val state = VoiceRecorder.state
        recordingTime?.text = formatStopwatch(state.elapsedMs)
        amplitude?.add(state.amplitude)
        amplitude?.invalidate()
        val active = state.began != null
        recordButton?.isEnabled = !state.busy && !active
        pauseButton?.isEnabled = active && !state.busy && state.call == null
        pauseButton?.text = if (state.paused) "Resume" else "Pause"
        saveButton?.isEnabled = active && !state.busy
        recordStatus?.text = state.message.orEmpty()
        recordStatus?.visibility = if (state.message.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateClocks() {
        if (mainMode != MainMode.CLOCK) return
        if (clockMode == ClockMode.TIMER) return updateTimer()
        if (clockMode == ClockMode.STOPWATCH) return updateStopwatch()
        val now = Instant.now()
        val local = now.atZone(IST_ZONE)
        worldLocalTime?.text = local.format(TIME_WITH_SECONDS)
        cities.forEach { city ->
            val zone = runCatching { ZoneId.of(city.zone) }.getOrDefault(ZoneId.of("UTC"))
            val views = cityViews[city.zone] ?: return@forEach
            views.time.text = now.atZone(zone).format(TIME_WITH_SECONDS)
            views.offset.text = "UTC${formatOffset(zone.rules.getOffset(now))}"
            views.difference.text = "${formatDifference(offsetMinutes(zone, now) - offsetMinutes(IST_ZONE, now))} vs IST"
        }
    }

    private fun loadCities(): MutableList<City> {
        val raw = prefs.getString("world_cities", null) ?: return cityDefaults.toMutableList()
        return runCatching {
            val array = org.json.JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                City(item.optString("name"), item.optString("zone"))
                    .takeIf { it.name.isNotBlank() && runCatching { ZoneId.of(it.zone) }.isSuccess }
            }.toMutableList()
        }.getOrDefault(cityDefaults.toMutableList())
    }

    private fun saveCities() {
        prefs.edit().putString("world_cities", org.json.JSONArray().apply {
            cities.forEach { put(org.json.JSONObject().put("name", it.name).put("zone", it.zone)) }
        }.toString()).apply()
    }

    private fun loadLaps(): MutableList<Long> = runCatching {
        val array = org.json.JSONArray(prefs.getString("stopwatch_laps", "[]"))
        (0 until array.length()).mapNotNull { array.optLong(it).takeIf { value -> value >= 0 } }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun segment(labels: List<String>, selected: String, click: (String) -> Unit): LinearLayout =
        ui.row().apply {
            background = ui.shape(ui.palette.surface, 24, ui.palette.line)
            setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4))
            labels.forEachIndexed { index, label ->
                if (index > 0) addView(ui.horizontalSpace(4))
                val title = label
                val choice = when (label) {
                    "Clock" -> MainMode.CLOCK.name
                    "Recorder" -> MainMode.RECORDER.name
                    "History" -> MainMode.HISTORY.name
                    "World Clock" -> ClockMode.WORLD.name
                    "Timer" -> ClockMode.TIMER.name
                    "Stopwatch" -> ClockMode.STOPWATCH.name
                    else -> label
                }
                val view = ui.text(title, 14, if (choice == selected) ui.palette.text else ui.palette.muted, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = ui.dp(42)
                    setPadding(ui.dp(9), 0, ui.dp(9), 0)
                    background = ui.ripple(if (choice == selected) ui.palette.raised else ui.palette.surface, 20)
                    layoutParams = ui.weighted()
                    isSelected = choice == selected
                with(ui) { makeButton { if (choice != selected) click(title) } }
                }
                addView(view, ui.weighted())
            }
        }

    private fun digits(value: String, size: Int) = ui.headline(value, size).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(14, size, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
    }

    private fun formatTimer(millis: Long): String {
        val total = (millis.coerceAtLeast(0L) + 999) / 1000
        return String.format(Locale.ROOT, "%02d : %02d : %02d", total / 3600, total / 60 % 60, total % 60)
    }

    private fun formatStopwatch(millis: Long): String {
        val centiseconds = millis.coerceAtLeast(0L) / 10
        return String.format(Locale.ROOT, "%02d:%02d.%02d", centiseconds / 6000,
            centiseconds / 100 % 60, centiseconds % 100)
    }

    private fun formatOffset(offset: ZoneOffset): String =
        if (offset.totalSeconds == 0) "+00:00" else offset.id

    private fun offsetMinutes(zone: ZoneId, now: Instant) = zone.rules.getOffset(now).totalSeconds / 60

    private fun formatDifference(minutes: Int): String {
        if (minutes == 0) return "Same time"
        val sign = if (minutes > 0) "+" else "−"
        val absolute = abs(minutes)
        val hours = absolute / 60
        val mins = absolute % 60
        return "$sign${hours}h ${mins.toString().padStart(2, '0')}m"
    }

    private fun refreshRecorderFromState() {
        if (elapsedTimerActive && mainMode == MainMode.RECORDER) updateRecorder()
    }

    companion object {
        private val IST_ZONE: ZoneId = ZoneId.of("Asia/Kolkata")
        private val TIME_WITH_SECONDS: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
        private val cityDefaults = mutableListOf(
            City("Tokyo", "Asia/Tokyo"), City("London", "Europe/London"),
            City("New York", "America/New_York"), City("Dubai", "Asia/Dubai")
        )
        private val cityChoices = listOf(
            City("Tokyo", "Asia/Tokyo"), City("London", "Europe/London"),
            City("New York", "America/New_York"), City("Dubai", "Asia/Dubai"),
            City("Singapore", "Asia/Singapore"), City("Sydney", "Australia/Sydney"),
            City("Paris", "Europe/Paris"), City("Los Angeles", "America/Los_Angeles"),
            City("Toronto", "America/Toronto"), City("Hong Kong", "Asia/Hong_Kong")
        )
    }
}

private class ClockProgressView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7 * density
        strokeCap = Paint.Cap.ROUND
        color = Appearance.colors(context, Appearance.settings(context)).line
    }
    private val progressPaint = Paint(track).apply {
        color = Appearance.colors(context, Appearance.settings(context)).text
    }
    private var fraction = 0f
    var progress: Float
        get() = fraction
        set(value) { fraction = value.coerceIn(0f, 1f); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val inset = 10 * density
        val diameter = minOf(width, height).toFloat() - inset * 2
        val left = (width - diameter) / 2
        val top = (height - diameter) / 2
        val rect = android.graphics.RectF(left, top, left + diameter, top + diameter)
        canvas.drawArc(rect, -90f, 360f, false, track)
        canvas.drawArc(rect, -90f, 360f * fraction, false, progressPaint)
    }
}

private class AmplitudeBars(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val levels = ArrayDeque<Float>()
    fun add(level: Float) {
        levels.addLast(level.coerceIn(0f, 1f))
        while (levels.size > 36) levels.removeFirst()
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color = Appearance.colors(context, Appearance.settings(context)).text
        val bars = 36
        val gap = 3 * density
        val widthPer = (width - gap * (bars - 1)) / bars.coerceAtLeast(1)
        val center = height / 2f
        val snapshot = levels.toList()
        for (index in 0 until bars) {
            val level = snapshot.getOrNull(snapshot.size - bars + index)?.let {
                max(.08f, it)
            } ?: .08f
            val barHeight = max(3 * density, level * height * .86f)
            val left = index * (widthPer + gap)
            canvas.drawRoundRect(left, center - barHeight / 2, left + widthPer,
                center + barHeight / 2, widthPer / 2, widthPer / 2, paint)
        }
    }
}

internal fun timerRemainingMs(wallEnd: Long, elapsedEnd: Long, sameBoot: Boolean, wall: Long, elapsed: Long): Long =
    (if (sameBoot && elapsedEnd > 0L) elapsedEnd - elapsed else wallEnd - wall).coerceAtLeast(0L)

internal object ClockTimerAlarm {
    private fun prefs(context: Context) = context.getSharedPreferences("clock_recorder", Context.MODE_PRIVATE)

    fun remaining(context: Context): Long {
        val data = prefs(context)
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        return timerRemainingMs(data.getLong("timer_end_at", 0L), data.getLong("timer_elapsed_end", 0L),
            boot >= 0 && data.getInt("timer_boot", -1) == boot, System.currentTimeMillis(), SystemClock.elapsedRealtime())
    }

    fun restore(context: Context) {
        val data = prefs(context)
        if (!data.getBoolean("timer_running", false)) return
        val left = remaining(context)
        if (left == 0L) return complete(context)
        val trigger = SystemClock.elapsedRealtime() + left
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val exact = platformOr("Cannot schedule exact timer", false) {
            if (!canScheduleWakeAlarm(manager)) return@platformOr false
            manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending(context, 7481))
            true
        }
        val backup = platformOr("Cannot schedule backup timer", false) {
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                trigger + if (exact) MINUTE else 0L, pending(context, 7484))
            true
        }
        data.edit().putBoolean("timer_armed", exact || backup).putBoolean("timer_exact", exact)
            .putLong("timer_end_at", System.currentTimeMillis() + left).apply()
    }

    // Both the UI and receiver run on the main thread. Only the first due event wins.
    fun complete(context: Context) {
        val data = prefs(context)
        if (!data.getBoolean("timer_running", false) || remaining(context) > 0L) return
        data.edit().putBoolean("timer_running", false).putLong("timer_paused_remaining", 0L).apply()
        cancel(context)
        val service = Intent(context, ClockTimerAlarmService::class.java)
        val started = platformOr("Timer foreground service unavailable", false) {
            context.startForegroundService(service) != null
        }
        if (!started) fallback(context)
    }

    fun fallback(context: Context) {
        platformOr("Cannot display timer alert", Unit) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return@platformOr
            if (!manager.areNotificationsEnabled()) return@platformOr
            manager.createNotificationChannel(NotificationChannel("timer_fallback", "Timer completion",
                NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(ModeAlarmSounds.defaultUri(), ModeAlarmSounds.attributes)
            })
            manager.notify(7485, Notification.Builder(context, "timer_fallback").setSmallIcon(R.drawable.ic_status)
                .setContentTitle("Timer complete").setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(PeacePlatform.activityIntent(context, 7485)).setAutoCancel(true).build())
        }
    }

    fun cancel(context: Context) {
        platformOr("Cannot cancel timer", Unit) {
            val manager = context.getSystemService(AlarmManager::class.java)
            for (code in listOf(7481, 7484)) manager?.cancel(pending(context, code))
        }
    }

    private fun pending(context: Context, code: Int) = PendingIntent.getBroadcast(context, code,
        Intent(context, ClockTimerAlarmReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

class ClockTimerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) = ClockTimerAlarm.complete(context)
}

class ClockTimerAlarmService : Service() {
    private val tone by lazy { ModeAlarmTone(this) }
    private val timeout = Handler(Looper.getMainLooper())
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            ring(startId)
        } catch (error: RuntimeException) {
            android.util.Log.w(PeacePlatform.TAG, "Cannot start timer audio", error)
            ClockTimerAlarm.fallback(this)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun ring(startId: Int) {
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Timer alerts", NotificationManager.IMPORTANCE_HIGH)
            .apply {
                description = "Clock timer completion"
                setSound(null, ModeAlarmSounds.attributes)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
        val stop = PendingIntent.getService(this, 7482,
            Intent(this, ClockTimerAlarmService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_status)
            .setContentTitle("Timer complete").setContentText("Your Clock timer has finished.")
            .setCategory(Notification.CATEGORY_ALARM).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop alarm", stop).build()).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIFICATION_ID, notice)
        timeout.removeCallbacksAndMessages(null)
        timeout.postDelayed({ stopSelf(startId) }, 5 * MINUTE)
        tone.start(null, looping = true, gradual = false) {
            ClockTimerAlarm.fallback(this)
            stopSelf(startId)
        }
    }
    override fun onDestroy() {
        timeout.removeCallbacksAndMessages(null)
        tone.close()
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }
    companion object {
        const val ACTION_STOP = "app.peacemode.STOP_CLOCK_TIMER_ALARM"
        private const val CHANNEL = "clock_timer_alarm"
        private const val NOTIFICATION_ID = 7483
    }
}

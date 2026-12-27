package app.peacemode

import android.app.Dialog
import android.content.ClipData
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale

internal class RecordingsSettings(private val activity: MainActivity) {
    private val ui get() = activity.ui
    private val catalog get() = activity.engine.store.recordings
    private val main = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null
    private var inlineRoot: View? = null
    private var inlineActive = false
    private var callsOnly = false
    private var selection: RecordingSelection? = null
    private var deleting = false
    private var selectionBar: HistorySelectionBar? = null
    private var historyOptions: View? = null
    private var loadId = 0
    private var playing: String? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    private var clips = emptyList<SavedRecording>()
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var status: TextView
    private lateinit var record: TextView
    private val recorderChanged: () -> Unit = {
        if (isOpen()) {
            if (::record.isInitialized && ::status.isInitialized) renderRecorder()
            if (!VoiceRecorder.state.busy && VoiceRecorder.state.began == null) load()
        }
    }
    private val adapter = object : BaseAdapter() {
        override fun getCount() = clips.size
        override fun getItem(position: Int) = clips[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView?.tag as? RecordingRow) ?: RecordingRow()
            row.bind(getItem(position))
            return row.body
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (!isOpen()) return
            if (::record.isInitialized && ::status.isInitialized) renderRecorder()
            if (::list.isInitialized) {
                for (index in 0 until list.childCount) (list.getChildAt(index).tag as? RecordingRow)?.progress()
            }
            main.postDelayed(this, 350)
        }
    }

    fun addToSettings(body: LinearLayout) {
        body.addView(ui.section("Recorder"))
        body.addView(ui.card().apply {
            val store = activity.engine.store
            val toggle = ui.toggle("Auto-record calls", store.autoRecordCalls != AutoRecordScope.OFF)
            lateinit var scope: android.widget.Button
            fun refresh() {
                toggle.isChecked = store.autoRecordCalls != AutoRecordScope.OFF
                scope.text = "Record · ${store.autoRecordCalls.title}"
            }
            fun commit(value: AutoRecordScope) {
                if (store.autoRecordCalls != value) {
                    store.autoRecordCalls = value
                    PeaceInCallService.live?.recordSettingChanged()
                }
                refresh()
            }
            fun choose() {
                val options = ui.form()
                options.addView(ui.note("Get everyone’s consent before recording. Android may allow mic audio only or block recording. Unknown numbers requires Contacts access and skips hidden numbers and conferences."))
                lateinit var picker: Dialog
                AutoRecordScope.values().forEach { value ->
                    options.addView(ui.space(8))
                    options.addView(ui.button(value.title, primary = value == store.autoRecordCalls) {
                        picker.dismiss()
                        if (value == AutoRecordScope.OFF) commit(value)
                        else activity.withChatMicrophone {
                            if (value == AutoRecordScope.UNKNOWN)
                                activity.withNativeContactAccess(android.Manifest.permission.READ_CONTACTS) { commit(value) }
                            else commit(value)
                        }
                    })
                }
                picker = ui.sheet("Auto-record calls", options, actions = listOf(SheetAction("Cancel")))
            }
            scope = ui.button("") { choose() }
            toggle.setOnCheckedChangeListener { _, checked ->
                if (checked && store.autoRecordCalls == AutoRecordScope.OFF) {
                    toggle.isChecked = false
                    choose()
                } else if (!checked && store.autoRecordCalls != AutoRecordScope.OFF) commit(AutoRecordScope.OFF)
            }
            refresh()
            addView(toggle)
            addView(scope)
            addView(ui.space(10))
            addView(ui.note("Recorded calls and voicemails available to PeaceMode, imported audio, and voice notes are listed in the Clock workstation."))
            addView(ui.button("Recording history") {
                activity.clockRecorderPage.openHistory()
                activity.navigate(Page.CLOCK)
            })
            addView(ui.space(6))
            addView(ui.button("Open Clock · Recorder") {
                activity.clockRecorderPage.openRecorder()
                activity.navigate(Page.CLOCK)
            })
        })
    }

    fun inlineList(): View {
        ++loadId
        if (::list.isInitialized) list.adapter = null
        clips = emptyList()
        empty = ui.note("Loading recordings…").apply { gravity = android.view.Gravity.CENTER }
        list = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            addFooterView(empty, null, false)
            adapter = this@RecordingsSettings.adapter
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (inlineActive && list === v) onHostResume()
                }
                override fun onViewDetachedFromWindow(v: View) {
                    if (list === v && inlineActive) onHostPause()
                }
            })
        }
        selectionBar = HistorySelectionBar(ui, { cancelSelection() }, {
            if (!deleting) {
                selection?.toggleAll(clips.map { it.key })
                updateSelection()
            }
        }, ::confirmSelection, deleteLabel = "Delete selected")
        historyOptions = ui.row().apply {
            addView(ui.toggle(RecordingCatalog.CALL_RECORDINGS, callsOnly) { checked ->
                callsOnly = checked
                clips = emptyList()
                pause()
                load()
            }, ui.weighted())
            addView(ui.horizontalSpace(6))
            addView(ui.button("Select") {
                if (clips.isNotEmpty() && !deleting) {
                    selection = RecordingSelection()
                    pause()
                    updateSelection()
                }
            })
        }
        inlineRoot = ui.col().apply {
            addView(historyOptions)
            addView(selectionBar!!.view)
            addView(ui.space(6))
            addView(ui.attachFastScroller(list, label = "Fast scroll recordings"),
                LinearLayout.LayoutParams(-1, 0, 1f))
        }
        updateSelection()
        return requireNotNull(inlineRoot)
    }

    fun setInlineActive(active: Boolean) {
        inlineActive = active
        if (!active && !deleting) cancelSelection()
        if (active) onHostResume() else onHostPause()
    }

    fun startInlineRecording() = beginRecording()
    fun stopInlineRecording() = VoiceRecorder.stop(activity)
    fun pauseInlineRecording() = VoiceRecorder.pause(activity)
    fun resumeInlineRecording() = VoiceRecorder.resume(activity)

    fun show() {
        if (isOpen() || activity.isDestroyed || activity.isFinishing) return
        clips = emptyList()
        callsOnly = false
        val body = ui.form()
        status = ui.note("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        record = ui.button("Record new voice note", primary = true) {
            if (VoiceRecorder.state.began != null) VoiceRecorder.stop(activity) else beginRecording()
        }
        body.addView(record)
        body.addView(ui.space(6))
        body.addView(status)
        body.addView(ui.button("Import audio or voicemail") { activity.pickRecordingImport() })
        body.addView(ui.space(8))
        empty = ui.note("Loading recordings…")
        body.addView(empty)
        list = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            adapter = this@RecordingsSettings.adapter
        }
        body.addView(ui.attachFastScroller(list, label = "Fast scroll recordings"),
            LinearLayout.LayoutParams(-1, 0, 1f))
        dialog = ui.sheet("Recordings & recorded messages", body, scrollBody = false, onDismiss = {
            dialog = null
            onHostPause()
        })
        onHostResume()
    }

    private fun beginRecording() = activity.withChatMicrophone {
        // A runtime permission dialog can deliver its result before onResume.
        main.post {
            if (isOpen()) {
                pause()
                VoiceRecorder.start(activity)
            }
        }
    }

    private fun renderRecorder() {
        val current = VoiceRecorder.state
        val began = current.began
        record.text = if (began == null) "Record new voice note" else "Stop & save"
        record.isEnabled = !current.busy
        val caption = if (began != null) {
            val activity = if (current.paused) "Paused" else "Recording"
            "$activity · ${recordingDuration(current.elapsedMs)}"
        } else current.message.orEmpty()
        if (status.text.toString() != caption) status.text = caption
        status.visibility = if (status.text.isEmpty()) View.GONE else View.VISIBLE
    }

    fun import(uri: android.net.Uri) {
        activity.tasks.execute {
            val saved = attachmentOr("Cannot import the selected recording", false) { catalog.import(uri); true }
            activity.runOnUiThread {
                activity.toast(if (saved) "Recording imported." else "Couldn’t import playable audio.")
                load()
            }
        }
    }

    private fun load() {
        if (!isOpen()) return
        val request = ++loadId
        activity.tasks.execute {
            val rows = attachmentOr("Cannot load recordings", null) { catalog.list() }
            activity.runOnUiThread {
                if (!isOpen() || request != loadId) return@runOnUiThread
                clips = rows.orEmpty().filter { !callsOnly || it.detail == RecordingCatalog.CALL_RECORDINGS }
                if (playing != null && clips.none { it.key == playing }) pause()
                empty.text = when {
                    rows == null -> "Couldn’t load recordings."
                    callsOnly -> "No call recordings yet."
                    else -> "No recordings yet."
                }
                empty.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
                selection?.retain(clips.map { it.key })
                if (clips.isEmpty() && !deleting) selection = null
                updateSelection()
            }
        }
    }

    fun cancelSelection(): Boolean {
        if (selection == null) return false
        if (!deleting) {
            selection = null
            updateSelection()
        }
        return true
    }

    private fun updateSelection() {
        selectionBar?.show(selection?.size, clips.size, deleting)
        historyOptions?.visibility = if (selection == null && !deleting) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun select(clip: SavedRecording) {
        if (deleting || !inlineActive || clips.none { it.key == clip.key }) return
        val keys = selection ?: RecordingSelection().also { selection = it; pause() }
        keys.toggle(clip.key)
        updateSelection()
    }

    private fun confirmSelection() {
        val keys = selection ?: return
        val chosen = clips.filter { it.key in keys }
        if (chosen.isEmpty() || deleting) return
        val warning = buildList {
            add("Permanently delete ${chosen.size} selected recordings from this device?")
            val messages = chosen.count { it.message != null }
            val notes = chosen.count { it.note != null }
            val greetings = chosen.count { it.key.startsWith("greeting:") }
            if (messages > 0) add("This removes $messages audio messages from local chats.")
            if (notes > 0) add("This removes $notes audio notes from My Notes.")
            if (greetings > 0) add("This removes $greetings saved mode greetings.")
        }
        ui.sheet("Delete recordings?", ui.form().apply {
            warning.forEach { addView(ui.note(it)) }
        }, actions = listOf(SheetAction("Delete selected", danger = true) { sheet ->
            sheet.dismiss()
            if (deleting || keys !== selection) return@SheetAction
            deleting = true
            ++loadId
            pause()
            updateSelection()
            activity.tasks.execute {
                val failed = catalog.deleteSelected(chosen)
                activity.runOnUiThread {
                    deleting = false
                    if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    val removed = chosen.map { it.key }.toSet() - failed
                    clips = clips.filterNot { it.key in removed }
                    keys.retain(failed.toList())
                    if (failed.isEmpty() || !inlineActive) selection = null
                    updateSelection()
                    activity.toast(if (failed.isEmpty()) "Deleted ${removed.size} recordings."
                        else "Deleted ${removed.size} of ${chosen.size}. Check the remaining recordings.")
                    load()
                }
            }
        }, SheetAction("Cancel")))
    }

    fun pause() {
        val prior = player
        player = null
        playing = null
        prepared = false
        platformOr("Cannot release audio player", Unit) { prior?.release() }
        if (isOpen()) adapter.notifyDataSetChanged()
    }

    fun onHostResume() {
        if (!isOpen()) return
        VoiceRecorder.listeners.add(recorderChanged)
        main.removeCallbacks(tick)
        if (::record.isInitialized && ::status.isInitialized) renderRecorder()
        load()
        main.post(tick)
    }

    fun onHostPause() {
        ++loadId
        VoiceRecorder.listeners.remove(recorderChanged)
        main.removeCallbacks(tick)
        pause()
    }

    fun close() {
        dialog?.dismiss()
        dialog = null
        onHostPause()
    }

    private fun play(clip: SavedRecording) {
        if (playing == clip.key) {
            val current = player ?: return
            if (!prepared) return
            platformOr("Cannot control recording playback", Unit) {
                if (current.isPlaying) current.pause() else current.start()
            }
            adapter.notifyDataSetChanged()
            return
        }
        pause()
        playing = clip.key
        adapter.notifyDataSetChanged()
        activity.tasks.execute {
            val source = attachmentOr("Cannot open the saved audio", null) { catalog.source(clip) }
            activity.runOnUiThread {
                if (!isOpen() || playing != clip.key) return@runOnUiThread
                if (source == null) playbackFailed()
                else {
                    val next = platformOr("Cannot create voice player", null) { MediaPlayer() }
                        ?: return@runOnUiThread playbackFailed()
                    player = next
                    val opened = attachmentOr("Cannot prepare recorded audio", false) {
                        next.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        next.setDataSource(source.file.absolutePath)
                        next.setOnPreparedListener {
                            if (player === it) {
                                prepared = true
                                if (!platformOr("Cannot play the recording", false) { it.start(); true }) playbackFailed()
                                adapter.notifyDataSetChanged()
                            }
                        }
                        next.setOnCompletionListener {
                            if (player === it) {
                                pause()
                            }
                        }
                        next.setOnErrorListener { media, _, _ ->
                            if (player === media) playbackFailed()
                            true
                        }
                        next.prepareAsync()
                        true
                    }
                    if (!opened) playbackFailed()
                }
            }
        }
    }

    private fun playbackFailed() {
        pause()
        activity.toast("Android couldn’t play this recording.")
    }

    private fun share(clip: SavedRecording) {
        activity.tasks.execute {
            val source = attachmentOr("Cannot prepare the audio to share", null) { catalog.source(clip) }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (source == null) activity.toast("Couldn’t share this recording.")
                else platformOr("Cannot open Android sharing", Unit) {
                    val send = Intent(Intent.ACTION_SEND).setType(clip.mime)
                        .putExtra(Intent.EXTRA_STREAM, source.uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .apply { clipData = ClipData.newRawUri(clip.title, source.uri) }
                    activity.startActivity(Intent.createChooser(send, "Share recording"))
                }
            }
        }
    }

    private fun rename(clip: SavedRecording) {
        val name = ui.input(clip.title, "Recording name").apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(100))
        }
        val body = ui.form().apply { addView(name) }
        ui.sheet("Rename recording", body, actions = listOf(SheetAction("Save", primary = true) {
            val title = name.text.toString().trim()
            if (title.isBlank()) { name.error = "Enter a name"; return@SheetAction }
            it.dismiss()
            change("Couldn’t rename this recording.") { catalog.rename(clip, title) }
        }, SheetAction("Cancel")))
    }

    private fun delete(clip: SavedRecording) {
        val description = when {
            clip.message != null -> "Removes this audio message from the chat on this device."
            clip.note != null -> "Removes the audio note from My Notes."
            else -> "Removes this saved audio file from this device."
        }
        ui.sheet("Delete recording?", ui.form().apply { addView(ui.note(description)) }, actions = listOf(
            SheetAction("Delete", danger = true) {
                it.dismiss()
                if (playing == clip.key) pause()
                change("Couldn’t delete this recording.") { catalog.delete(clip) }
            }, SheetAction("Cancel")))
    }

    private fun change(error: String, action: () -> Unit) {
        activity.tasks.execute {
            val changed = attachmentOr(error, false) { action(); true }
            activity.runOnUiThread { if (!changed) activity.toast(error) else load() }
        }
    }

    private fun isOpen() = !activity.isFinishing && !activity.isDestroyed &&
        (dialog?.isShowing == true || inlineActive && inlineRoot?.isAttachedToWindow == true)

    private inner class RecordingRow {
        private lateinit var clip: SavedRecording
        private val title = ui.text("", 17, medium = true)
        private val detail = ui.note("")
        private val elapsed = ui.note("")
        private val playback = ui.button("Play", primary = true) { play(clip) }
        private val seek = SeekBar(activity).apply {
            contentDescription = "Seek recording"
            progressTintList = android.content.res.ColorStateList.valueOf(ui.palette.accent)
            thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser && prepared && playing == clip.key) platformOr("Cannot seek audio", Unit) {
                        player?.seekTo(progress)
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        private val check = android.widget.CheckBox(activity).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            buttonTintList = android.content.res.ColorStateList.valueOf(ui.palette.accent)
        }
        private val actions = ui.col().apply {
            addView(ui.row().apply {
                addView(playback, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Share") { share(clip) }, ui.weighted())
            })
            addView(ui.row().apply {
                addView(ui.button("Rename") { rename(clip) }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Delete", danger = true) { delete(clip) }, ui.weighted())
            })
        }
        private val card = ui.card(14).apply {
            addView(ui.row().apply {
                addView(check)
                addView(ui.col().apply {
                    addView(title)
                    addView(detail)
                }, ui.weighted())
            })
            addView(elapsed)
            addView(seek)
            addView(actions)
            // Child buttons otherwise consume a long press and fire their normal tap.
            for (i in 0 until actions.childCount) {
                val row = actions.getChildAt(i) as LinearLayout
                for (j in 0 until row.childCount) {
                    val child = row.getChildAt(j)
                    if (child.isClickable) child.onPeaceLongClick { select(clip); true }
                }
            }
            onPeaceClick { if (selection != null) select(clip) else play(clip) }
            onPeaceLongClick { select(clip); true }
        }
        val body = ui.col().apply {
            tag = this@RecordingRow
            addView(card)
            addView(ui.space(8))
        }

        fun bind(value: SavedRecording) {
            clip = value
            val selecting = selection != null
            val checked = selection?.contains(clip.key) == true
            card.isEnabled = !deleting
            card.isSelected = checked
            check.isChecked = checked
            check.visibility = if (selecting) View.VISIBLE else View.GONE
            actions.visibility = if (selecting || deleting) View.GONE else View.VISIBLE
            card.background = ui.ripple(if (checked) ui.palette.raised else ui.palette.surface,
                16, if (checked) ui.palette.accent else ui.palette.line)
            title.text = clip.title
            val duration = clip.duration?.let(::recordingDuration) ?: "Duration unavailable"
            detail.text = "${clip.detail} · ${activity.formatDate(clip.created)} · $duration"
            progress()
        }

        fun progress() {
            val current = player?.takeIf { playing == clip.key && prepared }
            val loading = playing == clip.key && current == null
            playback.text = when {
                loading -> "Opening…"
                platformOr("Cannot query audio", false) { current?.isPlaying == true } -> "Pause"
                else -> "Play"
            }
            playback.isEnabled = !loading
            seek.visibility = if (current == null) View.GONE else View.VISIBLE
            elapsed.visibility = seek.visibility
            if (current != null) {
                platformOr("Cannot read audio position", Unit) {
                    val length = current.duration.coerceAtLeast(0)
                    val position = current.currentPosition.coerceIn(0, length)
                    seek.max = length
                    seek.progress = position
                    elapsed.text = "${recordingDuration(position.toLong())} / ${recordingDuration(length.toLong())}"
                }
            }
        }
    }
}

internal fun recordingDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return String.format(Locale.getDefault(), "%02d:%02d", seconds / 60, seconds % 60)
}

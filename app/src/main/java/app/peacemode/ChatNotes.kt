package app.peacemode

import android.app.Dialog
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout

internal class ChatNotes(private val activity: MainActivity) {
    private val ui get() = activity.ui
    private val chat get() = activity.engine.store.chat

    fun saveMessage(text: String, attachment: Attachment? = null) {
        activity.tasks.execute {
            val saved = attachmentOr("Cannot save the message to My Notes", false) {
                chat.addNote(activity, text, attachment)
                true
            }
            activity.runOnUiThread {
                activity.toast(if (saved) "Saved to My Notes." else "Couldn’t save the note.")
            }
        }
    }

    fun show() = NotesSheet().show()

    private inner class NotesSheet {
        private val rows = ui.col()
        private val input = ui.input("", "Write a note", multiline = true)
        private val attached = ui.col()
        private lateinit var sheet: Dialog
        private var file: Attachment? = null
        private var saving = false
        private var deleting = false
        private var notes = emptyList<LocalNote>()
        private var selected: MutableSet<Long>? = null
        private val selectionBar = ChatSelectionBar(ui, { selected?.toSet()?.let(::removeNotes) }) {
            selected = null
            render()
        }

        fun show() {
            val body = ui.form()
            body.addView(selectionBar.view)
            body.addView(input)
            body.addView(attached)
            body.addView(ui.row().apply {
                addView(ui.button("Attach file", click = ::chooseAttachment), ui.weighted())
                addView(ui.horizontalSpace(8))
                addView(ui.button("Save note", primary = true, click = ::save), ui.weighted())
            })
            body.addView(ui.section("Saved notes"))
            body.addView(rows)
            sheet = ui.sheet("My Notes", body)
            load()
        }

        private fun save() {
            val text = input.text.toString().trim()
            val attachment = file
            if (saving || (text.isEmpty() && attachment == null)) return
            saving = true
            activity.tasks.execute {
                val saved = attachmentOr("Cannot store the note", false) {
                    chat.addNote(activity, text, attachment)
                    true
                }
                activity.runOnUiThread {
                    if (!sheet.isShowing) return@runOnUiThread
                    saving = false
                    if (saved) {
                        if (text == input.text.toString().trim()) input.text.clear()
                        if (file == attachment) {
                            file = null
                            attached.removeAllViews()
                        }
                        load()
                    }
                    activity.toast(if (saved) "Note saved." else "Couldn’t save the note or its attachment.")
                }
            }
        }
        private fun chooseAttachment() {
            val choices = ui.form()
            val picker = ui.sheet("Attach to note", choices)
            fun select(chosen: Attachment) {
                if (!sheet.isShowing) return
                file = chosen
                attached.removeAllViews()
                attached.addView(ui.note("${chosen.name} · ${attachmentDetails(activity, chosen)}"))
                attached.addView(ui.button("Remove attachment") {
                    file = null
                    attached.removeAllViews()
                })
            }
            choices.addView(ui.button("Choose from chat attachments") {
                picker.dismiss()
                activity.pickSavedChatAttachment(::select)
            })
            listOf(AttachmentKind.GALLERY, AttachmentKind.CAMERA, AttachmentKind.FILE).forEach { kind ->
                choices.addView(ui.button(kind.label) {
                    picker.dismiss()
                    activity.pickChatAttachment(kind, ::select)
                })
            }
        }

        private fun load() {
            activity.tasks.execute {
                val current = platformOr("Cannot read My Notes", emptyList()) { chat.notes() }
                activity.runOnUiThread {
                    if (!sheet.isShowing || activity.isDestroyed) return@runOnUiThread
                    notes = current
                    selected?.retainAll(notes.map { it.id }.toSet())
                    render()
                }
            }
        }

        private fun render() {
            selectionBar.show(selected?.size, enabled = !deleting)
            rows.removeAllViews()
            if (notes.isEmpty()) rows.addView(ui.note("No notes yet."))
            for (note in notes) {
                val selecting = selected != null
                val longPress = View.OnLongClickListener {
                    if (selecting) toggle(note.id) else showMenu(note)
                    true
                }
                rows.addView(ui.card(10).apply {
                    onPeaceLongClick(longPress)
                    if (selecting) setOnClickListener { toggle(note.id) }
                    addView(ui.row().apply {
                        if (selecting) addView(CheckBox(activity).apply {
                            contentDescription = "Select note"
                            isChecked = selected?.contains(note.id) == true
                            setOnClickListener { toggle(note.id) }
                        })
                        addView(ui.note("✓ Saved locally · ${activity.formatDate(note.time)}").apply {
                            onPeaceLongClick(longPress)
                            if (selecting) setOnClickListener { toggle(note.id) }
                        }, ui.weighted())
                        if (!selecting) addView(ui.iconButton("Note actions", "MORE") { showMenu(note) })
                    })
                    if (note.text.isNotBlank()) addView(ui.text(note.text, 15).apply {
                        onPeaceLongClick(longPress)
                        if (selecting) setOnClickListener { toggle(note.id) }
                    })
                    note.attachment?.let { attachment ->
                        addView(ui.button(attachment.name) {
                            if (selecting) toggle(note.id) else open(note)
                        }.apply { onPeaceLongClick(longPress) })
                    }
                })
                rows.addView(ui.space(8))
            }
        }

        private fun showMenu(note: LocalNote) {
            ui.sheet("Note actions", ui.form(), actions = buildList {
                add(SheetAction("Delete", danger = true) { it.dismiss(); removeNotes(setOf(note.id)) })
                if (note.text.isNotBlank()) {
                    add(SheetAction("Copy text") { it.dismiss(); activity.copyChatText(note.text) })
                }
                add(SheetAction("Select more") {
                    it.dismiss()
                    selected = mutableSetOf(note.id)
                    render()
                })
                add(SheetAction("Cancel"))
            })
        }

        private fun toggle(id: Long) {
            val ids = selected ?: return
            if (!ids.add(id)) ids.remove(id)
            render()
        }

        private fun removeNotes(ids: Set<Long>) {
            if (deleting || ids.isEmpty()) return
            deleting = true
            selectionBar.show(selected?.size, enabled = false)
            activity.tasks.execute {
                val deleted = platformOr("Cannot delete notes", false) { chat.deleteNotes(ids); true }
                if (deleted) platformOr("Cannot remove deleted note media", false) { chat.cleanDeletedMedia(activity) }
                activity.runOnUiThread {
                    if (!sheet.isShowing) return@runOnUiThread
                    deleting = false
                    if (deleted) {
                        selected = null
                        notes = notes.filterNot { it.id in ids }
                    } else activity.toast("Couldn’t delete the notes.")
                    render()
                    load()
                }
            }
        }
    }

    private fun open(note: LocalNote) {
        val attachment = note.attachment ?: return
        if (attachment.inChat) {
            activity.openChatMedia(attachment)
            return
        }
        activity.tasks.execute {
            val exported = attachmentOr("Cannot read the saved attachment", null) {
                val copy = AttachmentFiles.newFile(activity, attachment.mime, attachment.name).copy(size = attachment.size)
                val file = AttachmentFiles.file(activity, copy.token)
                try {
                    chat.exportNoteFile(note, file)
                    copy
                } catch (error: Exception) {
                    file.delete()
                    throw error
                }
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) {
                    exported?.let { AttachmentFiles.file(activity, it).delete() }
                } else if (exported == null) activity.toast("Couldn’t open the attachment.")
                else activity.openChatMedia(exported, deleteOnClose = true)
            }
        }
    }
}

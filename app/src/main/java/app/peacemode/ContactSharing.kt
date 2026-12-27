package app.peacemode

import android.content.ClipData
import android.content.Intent
import android.provider.ContactsContract
import androidx.core.content.FileProvider
import java.io.File

// Export only what the user previews, never the provider's entire record.
internal class SharedContact(name: String?, number: String) {
    private fun singleLine(value: String) = value.replace(Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]+"), " ").trim()
    val phone = singleLine(number)
    val displayName = name?.let(::singleLine)?.takeIf { it.isNotBlank() && it != phone }
    val text = listOfNotNull(displayName, phone).joinToString("\n")

    fun vCard(): String {
        fun escape(value: String) = value.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
        val label = escape(displayName ?: phone)
        return buildString {
            for (line in listOf("BEGIN:VCARD", "VERSION:3.0", "FN:$label", "N:$label;;;;",
                "TEL:${escape(phone)}", "END:VCARD")) {
                // Fold long UTF-8 lines without splitting accented letters or emoji.
                var bytes = 0
                var offset = 0
                while (offset < line.length) {
                    val code = line.codePointAt(offset)
                    val size = when { code < 128 -> 1; code < 2048 -> 2; code < 65536 -> 3; else -> 4 }
                    if (bytes + size > 75) {
                        append("\r\n ")
                        bytes = 1
                    }
                    appendCodePoint(code)
                    bytes += size
                    offset += Character.charCount(code)
                }
                append("\r\n")
            }
        }
    }
}

internal fun shareContact(activity: MainActivity, name: String?, number: String) {
    val card = SharedContact(name, number)
    val ui = activity.ui
    val title = if (name == null) "Share number" else "Share contact"
    fun choose(send: Intent) {
        if (activity.isDestroyed || activity.isFinishing) return
        try {
            activity.launch(Intent.createChooser(send, title), "No sharing app is available.")
        } catch (_: SecurityException) {
            activity.toast("Android blocked sharing. Try sharing as text.")
        }
    }
    val preview = ui.col().apply {
        addView(ui.text(card.text, 17))
        addView(ui.space(8))
        addView(ui.note("Only the details shown here will be shared."))
    }
    ui.sheet(title, preview, actions = listOf(
        SheetAction("Share contact card (.vcf)", primary = true) { dialog ->
            dialog.dismiss()
            activity.tasks.execute {
                val uri = runCatching {
                    val dir = File(activity.cacheDir, "contact-cards")
                    check(dir.isDirectory || dir.mkdirs())
                    val cutoff = System.currentTimeMillis() - 86_400_000L
                    dir.listFiles()?.filter { it.extension == "vcf" && it.lastModified() < cutoff }
                        ?.forEach { it.delete() }
                    val file = File.createTempFile("contact-", ".vcf", dir)
                    file.writeText(card.vCard(), Charsets.UTF_8)
                    FileProvider.getUriForFile(activity, "${activity.packageName}.contactphotos", file, "Contact.vcf")
                }.getOrNull()
                activity.runOnUiThread {
                    if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    if (uri == null) activity.toast("Couldn’t create a contact card. Try sharing as text.")
                    else choose(Intent(Intent.ACTION_SEND).apply {
                        type = ContactsContract.Contacts.CONTENT_VCARD_TYPE
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri("Contact", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                }
            }
        },
        SheetAction("Share as text") { dialog ->
            dialog.dismiss()
            choose(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, card.text))
        },
        SheetAction("Cancel")
    ))
}

package app.peacemode

import android.graphics.Typeface
import android.content.res.ColorStateList
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.util.Linkify
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import java.util.Date

internal class SmsBubbleRows(
    private val activity: MainActivity, private val actions: (SmsMessage) -> Unit,
    private val openMedia: (Attachment) -> Unit, private val resend: (SmsMessage) -> Unit,
    private val sendCaption: (SmsMessage) -> Unit, private val menu: (SmsMessage) -> Unit,
    private val selectMessage: (SmsMessage) -> Unit
) : BaseAdapter() {
    private var messages = emptyList<SmsMessage>()
    private var selection: Set<SmsMessageId>? = null
    private val timeFormat = DateFormat.getTimeFormat(activity)

    fun replace(next: List<SmsMessage>) {
        messages = next
        notifyDataSetChanged()
    }

    fun select(ids: Set<SmsMessageId>?) {
        if (ids == selection) return
        selection = ids?.toSet()
        notifyDataSetChanged()
    }

    override fun getCount() = messages.size
    override fun getItem(position: Int) = messages[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val message = getItem(position)
        val row = convertView as? SmsBubbleRow ?: SmsBubbleRow(activity.ui)
        val selected = selection?.let { message.identity in it }
        row.bind(message, timestamp(message), selected = selected,
            actions = { actions(message) }, openMedia = openMedia, resend = { resend(message) }, sendCaption = { sendCaption(message) },
            openMenu = { menu(message) }, select = { selectMessage(message) })
        return row
    }

    private fun timestamp(message: SmsMessage): String {
        return when (message.status) {
            SmsReplyStatus.SCHEDULED -> "Scheduled for ${activity.formatDate(message.timestamp)}"
            SmsReplyStatus.DRAFT -> "Draft · ready to send"
            else -> if (DateUtils.isToday(message.timestamp)) timeFormat.format(Date(message.timestamp))
                else activity.formatDate(message.timestamp)
        }
    }
}

internal data class MessageMark(val glyph: String, val description: String)

internal fun messageMark(status: SmsReplyStatus?): MessageMark? = when (status) {
    SmsReplyStatus.SENDING, SmsReplyStatus.QUEUED -> MessageMark("🕒", "Sending")
    SmsReplyStatus.SENT -> MessageMark("✓", "Sent")
    SmsReplyStatus.DELIVERED -> MessageMark("✓✓", "Delivered")
    SmsReplyStatus.FAILED -> MessageMark("! Not sent", "Not sent")
    SmsReplyStatus.DELIVERY_FAILED -> MessageMark("! Delivery failed", "Delivery failed")
    else -> null
}

internal fun canRecoverMms(message: SmsMessage) =
    canResend(message) && message.attachment != null && message.relayClientId == null

private class SmsBubbleRow(private val ui: PeaceUi) : FrameLayout(ui.activity) {
    private val body = ui.text("", 15)
    private val check = CheckBox(ui.activity).apply {
        contentDescription = "Select message"
    }
    private val thumb = ImageView(ui.activity).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        minimumWidth = ui.dp(220)
        clipToOutline = true
    }
    private val fileInfo = ui.text("", 13).apply {
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
    }
    private val detail = ui.text("", 12)
    private val uploadStatus = ui.text("", 13)
    private val uploadBar = ProgressBar(ui.activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
    private val carrierStatus = ui.text("", 12).apply { setPadding(ui.dp(7), ui.dp(5), ui.dp(7), ui.dp(5)) }
    private val manage = recoveryButton("Edit or cancel")
    private val retry = recoveryButton("↻ Resend")
    private val caption = recoveryButton("Send caption as SMS")
    private val mmsRecovery = ui.col().apply {
        addView(retry, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(caption, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = ui.dp(4) })
    }
    private val placement = LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START)
    private val bubble = object : LinearLayout(ui.activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val bubbleWidthSpec = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {
                val maxWidth = (MeasureSpec.getSize(widthMeasureSpec) * .8f).toInt()
                MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST)
            } else widthMeasureSpec
            super.onMeasure(bubbleWidthSpec, heightMeasureSpec)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(11), ui.dp(8), ui.dp(11), ui.dp(8))
        // Wrap content widths let each visible child contribute to the bubble width.
        addView(check, LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(36)))
        addView(thumb, LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(152)))
        addView(fileInfo, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(body, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(uploadStatus, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(uploadBar, LinearLayout.LayoutParams(ui.dp(150), ui.dp(8)))
        addView(detail, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = ui.dp(4)
            gravity = Gravity.END
        })
        addView(carrierStatus, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = ui.dp(4)
        })
        addView(manage, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = ui.dp(5) })
        addView(mmsRecovery, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = ui.dp(6) })
    }

    init {
        layoutParams = AbsListView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        setPadding(0, ui.dp(3), 0, ui.dp(3))
        addView(bubble, placement)
    }

    fun bind(
        message: SmsMessage, stamp: String, selected: Boolean?,
        actions: () -> Unit, openMedia: (Attachment) -> Unit, resend: () -> Unit, sendCaption: () -> Unit,
        openMenu: () -> Unit, select: () -> Unit
    ) {
        placement.gravity = if (message.sent) Gravity.END else Gravity.START
        bubble.layoutParams = placement
        val palette = ui.palette
        val ink = if (message.sent) palette.onAccent else palette.text
        val fill = if (message.sent) palette.accent else palette.raised
        bubble.background = ui.shape(fill, 15, if (selected == true) ink else palette.line.takeUnless { message.sent })
        val selecting = selected != null
        check.visibility = if (selecting) View.VISIBLE else View.GONE
        check.isChecked = selected == true
        check.buttonTintList = ColorStateList.valueOf(ink)
        check.setOnClickListener { select() }
        bindAttachment(message.attachment, ink, fill, openMedia)
        val deleted = message.deletedMessageText()
        body.apply {
            visibility = if (deleted != null || message.body.isNotEmpty()) View.VISIBLE else View.GONE
            movementMethod = null
            text = deleted ?: message.body
            typeface = if (deleted == null) ui.textStyle.bodyTypeface else Typeface.create(ui.textStyle.bodyTypeface, Typeface.ITALIC)
            setTextColor(if (deleted == null) ink else ColorUtils.blendARGB(ink, fill, .24f))
            setLinkTextColor(ink)
            if (!selecting && deleted == null) Linkify.addLinks(this, Linkify.WEB_URLS)
        }
        val mark = if (message.sent) messageMark(message.status) else null
        val progress = if (message.status == SmsReplyStatus.SENDING) MediaRelay.progress(message.localId) else null
        uploadStatus.visibility = if (progress == null) View.GONE else View.VISIBLE
        uploadBar.visibility = uploadStatus.visibility
        if (progress != null) {
            uploadStatus.text = "Uploading… $progress%"
            uploadStatus.setTextColor(ink)
            uploadBar.progressTintList = ColorStateList.valueOf(ink)
            uploadBar.progressBackgroundTintList = ColorStateList.valueOf(ColorUtils.blendARGB(fill, ink, .3f))
            uploadBar.setProgress(progress, true)
        }
        detail.apply {
            val label = if (mark == null) stamp else "$stamp  ${mark.glyph}"
            text = SpannableString(label).apply {
                if (mark != null && mark.glyph != "🕒") {
                    val start = label.length - mark.glyph.length
                    setSpan(ForegroundColorSpan(ink), start, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(StyleSpan(Typeface.BOLD), start, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            setTextColor(if (message.sent) ColorUtils.blendARGB(ink, fill, .27f) else palette.muted)
            val action = if (message.localId != null &&
                (message.status == SmsReplyStatus.FAILED || message.status == SmsReplyStatus.DELIVERY_FAILED))
                "Retry or open message actions" else "Message actions"
            contentDescription = listOfNotNull(stamp, mark?.description, action).joinToString(". ")
            setOnClickListener { actions() }
        }
        carrierStatus.apply {
            visibility = if (message.mmsError == null) View.GONE else View.VISIBLE
            text = message.mmsError?.let {
                when {
                    deleted != null -> it
                    message.attachment == null -> "SMS · $it"
                    else -> "Saved locally · $it"
                }
            }.orEmpty()
            setTextColor(ink)
            background = ui.shape(ColorUtils.blendARGB(fill, ink, .12f), 10)
            setOnClickListener { actions() }
        }
        val scheduled = message.status == SmsReplyStatus.SCHEDULED && message.localId != null
        manage.visibility = if (scheduled && !selecting) View.VISIBLE else View.GONE
        if (scheduled && !selecting) {
            manage.setTextColor(ink)
            manage.background = ui.ripple(ColorUtils.blendARGB(fill, ink, .12f), 12)
            with(ui) { manage.makeButton(actions) }
        } else manage.setOnClickListener(null)
        val showRecovery = !selecting && canResend(message)
        mmsRecovery.visibility = if (showRecovery) View.VISIBLE else View.GONE
        caption.visibility = if (showRecovery && canRecoverMms(message)) View.VISIBLE else View.GONE
        if (showRecovery) {
            val actionFill = ColorUtils.blendARGB(fill, ink, .12f)
            for (button in listOf(retry, caption)) {
                button.setTextColor(ink)
                button.background = ui.ripple(actionFill, 12)
            }
            with(ui) {
                retry.makeButton(resend)
                caption.makeButton(sendCaption)
            }
        } else {
            retry.setOnClickListener(null)
            caption.setOnClickListener(null)
        }
        val longPress = View.OnLongClickListener {
            if (selecting) select() else openMenu()
            true
        }
        for (target in listOf(bubble, body, thumb, fileInfo, detail, carrierStatus, retry, caption)) {
            target.onPeaceLongClick(longPress)
            if (selecting) target.setOnClickListener { select() }
        }
        if (!selecting) {
            if (scheduled) {
                bubble.onPeaceClick(actions)
                body.onPeaceClick(actions)
            } else {
                bubble.setOnClickListener(null)
                body.setOnClickListener(null)
            }
        }
    }

    private fun recoveryButton(label: String) = ui.text(label, 13, medium = true).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ui.dp(44)
        setPadding(ui.dp(11), ui.dp(5), ui.dp(11), ui.dp(5))
    }

    private fun bindAttachment(attachment: Attachment?, ink: Int, fill: Int, openMedia: (Attachment) -> Unit) {
        val image = attachment?.takeIf { it.mime.startsWith("image/") }
        thumb.visibility = if (image == null) View.GONE else View.VISIBLE
        if (image == null) {
            thumb.tag = null
            thumb.setImageDrawable(null)
            thumb.setOnClickListener(null)
        } else {
            thumb.background = ui.shape(ColorUtils.blendARGB(fill, ink, .12f), 10)
            thumb.contentDescription = "Open ${image.name}"
            thumb.setOnClickListener { openMedia(image) }
            if (thumb.tag != image.token) MediaThumbnails.load(thumb, image)
        }
        fileInfo.visibility = if (attachment == null) View.GONE else View.VISIBLE
        if (attachment != null) {
            fileInfo.text = "${attachment.name}\n${attachmentDetails(ui.activity, attachment)}"
            fileInfo.setTextColor(ink)
            fileInfo.background = ui.shape(ColorUtils.blendARGB(fill, ink, if (image == null) .12f else .04f), 10)
            fileInfo.contentDescription = "Open ${attachment.name}, ${attachmentDetails(ui.activity, attachment)}"
            fileInfo.setOnClickListener { openMedia(attachment) }
        } else {
            fileInfo.setOnClickListener(null)
        }
    }
}

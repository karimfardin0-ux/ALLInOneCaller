package app.peacemode

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val DEFAULT_SMS_LOOKBACK_MINUTES = 5
internal const val DEFAULT_SMS_BREAKTHROUGH_MINUTES = 10
internal const val SINGLE_CONTACT_SCOPE = "single-contact"
internal const val MODE_SMS_LIMIT = 600
internal const val DEFAULT_SMS_TEMPLATE = "Hi {caller_name}, I’m in {mode_name}. Please try again {end_time}."
internal const val DEFAULT_UNKNOWN_SMS_TEMPLATE = "I can’t take your call right now. Please send me a text."
internal val DEFAULT_EMERGENCY_KEYWORDS = listOf("URGENT", "EMERGENCY")
internal val SMS_PLACEHOLDERS = listOf("{mode_name}", "{end_time}", "{caller_name}")

internal data class ReplyCooldown(val minutes: Int?) {
    val duration get() = minutes?.times(MINUTE)
    val label get() = when (minutes) {
        null -> "Once per mode session"
        1 -> "1 minute"
        60 -> "1 hour"
        else -> "$minutes minutes"
    }

    companion object {
        val FIFTEEN = ReplyCooldown(15)
        val THIRTY = ReplyCooldown(30)
        val HOUR = ReplyCooldown(60)
        val SESSION = ReplyCooldown(null)
        val presets = listOf(FIFTEEN, THIRTY, HOUR, SESSION)

        fun restore(policy: String?, minutes: Int?): ReplyCooldown = when (policy) {
            "SESSION" -> SESSION
            "FIFTEEN" -> FIFTEEN
            "HOUR" -> HOUR
            else -> minutes?.takeIf { it > 0 }?.let(::ReplyCooldown) ?: THIRTY
        }
    }
}

internal fun emergencyKeywords(value: String): List<String> = value.split(',', '\n')
    .map { it.trim() }.filter(String::isNotEmpty)
    .distinctBy { it.lowercase(Locale.ROOT) }

internal fun containsEmergencyKeyword(message: String, keywords: List<String>): Boolean {
    for (keyword in keywords) {
        if (keyword.isBlank()) continue
        var from = 0
        while (from < message.length) {
            val index = message.indexOf(keyword, from, ignoreCase = true)
            if (index < 0) break
            val end = index + keyword.length
            if ((index == 0 || !isWordCharacter(Character.codePointBefore(message, index))) &&
                (end == message.length || !isWordCharacter(Character.codePointAt(message, end)))) {
                return true
            }
            from = index + 1
        }
    }
    return false
}

private fun isWordCharacter(point: Int): Boolean =
    point == '_'.code || Character.isLetterOrDigit(point) || when (Character.getType(point)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }

internal fun defaultModeSmsTemplate(mode: Mode): String = when (mode.id) {
    Mode.SLEEP -> "I'm sleeping right now. Please try again in {remaining}."
    Mode.BUSY -> "I'm busy right now. Please try again in {remaining}."
    else -> mode.greeting
}

internal fun modeSmsReply(
    mode: Mode, session: Session, decision: CallDecision, time: Moment, caller: String?, defaultTemplate: String? = null
): String? {
    val remaining = session.remaining(time)
    if (decision.action == CallAction.ALLOWED || !session.isProtecting || remaining <= 0L) return null
    return renderModeSms(mode, session.modeName, session.expectedEnd(time), caller, remaining, defaultTemplate)
}

internal fun renderModeSms(
    mode: Mode, modeName: String, endAt: Long, caller: String?, remaining: Long, defaultTemplate: String?
): String? = expandSmsTemplate(mode.smsTemplate ?: defaultTemplate ?: defaultModeSmsTemplate(mode),
    modeName, endAt, caller, remaining).take(MODE_SMS_LIMIT).takeIf(String::isNotBlank)

internal fun renderUnknownSms(template: String?): String? =
    expandSmsTemplate(template ?: DEFAULT_UNKNOWN_SMS_TEMPLATE, modeName = CallReason.UNKNOWN_NUMBER.label)
        .take(MODE_SMS_LIMIT).takeIf(String::isNotBlank)

internal fun expandSmsTemplate(
    template: String, modeName: String = "Focus Mode", endAt: Long? = null, callerName: String? = null,
    remaining: Long? = null, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()
): String {
    val name = callerName?.trim()?.takeIf(String::isNotEmpty)
    val end = endAt?.let { DateTimeFormatter.ofPattern("h:mm a", locale).format(Instant.ofEpochMilli(it).atZone(zone)) }
        ?: "later"
    val replacements = mapOf("{mode_name}" to modeName, "{caller_name}" to name.orEmpty(),
        "{remaining}" to (remaining?.let(::spokenDuration) ?: "a while"), "{end_time}" to end, "{return}" to end)
    val expanded = buildString {
        var cursor = 0
        while (cursor < template.length) {
            val token = if (template[cursor] == '{') replacements.keys.firstOrNull { template.startsWith(it, cursor) }
                else null
            if (token == null) append(template[cursor++])
            else {
                append(replacements.getValue(token))
                cursor += token.length
            }
        }
    }
    if (name != null || "{caller_name}" !in template) return expanded.trim()
    return expanded.replace(Regex("""[,;:][ \t]*(?=[,;:.!?])"""), "")
        .replace(Regex("""[ \t]+(?=[,;:.!?])"""), "").replace(Regex("""(?m)^[ \t]*[,;:][ \t]*"""), "")
        .replace(Regex("""[ \t]{2,}"""), " ").trim()
}

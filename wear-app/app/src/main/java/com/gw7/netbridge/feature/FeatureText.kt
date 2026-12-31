package com.gw7.netbridge.feature

internal data class FeatureText(val text: String, val byteCount: Int, val truncated: Boolean)

private val notificationLinks = Regex(
    """(?:https?://|www\.)[^\s<>"]+|""" +
        """(?<![\p{L}\p{N}_-])(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+""" +
        """(?:com|org|net|edu|gov|mil|int|info|biz|name|app|dev|site|online|tech|cloud|store|link|""" +
        """xyz|news|shop|me|io|co|ly|ai|us|uk|eu|de|fr|ca|au|jp|in|ua|ru|ch|nl|tv|be|gg|to|cc|""" +
        """xn--[a-z0-9-]+)(?![\p{L}\p{N}_-])(?::[0-9]+)?(?:[/?#][^\s<>"]*)?""",
    RegexOption.IGNORE_CASE
)
private val verificationKeywords = Regex(
    """(?<![\p{L}\p{N}])(?:otps?|verif(?:ication|y)|2fa|mfa|pass[\s-]?code|one[\s-]?time|""" +
        """(?:security|authentication|verification)\s+code|two[\s-](?:factor|step)|""" +
        """code|pin|token|код\p{L}*|пін|парол\p{L}*|токен\p{L}*|підтверд\p{L}*|однораз\p{L}*|авториз\p{L}*)(?![\p{L}\p{N}])""",
    RegexOption.IGNORE_CASE
)
private val verificationCodes = Regex("""\b(?:\p{Nd}{3}[\s-]\p{Nd}{3}|\p{Nd}{4,8})\b""")
private val visibleNotificationContent = Regex("""[\p{L}\p{N}\p{S}]""")
private const val REDACTED = "[redacted]"

internal fun sanitizeNotificationText(text: String, context: String = ""): String {
    val cleaned = stripControlWhitespace(text)
    val cleanedContext = if (context.isBlank()) cleaned else "${stripControlWhitespace(context)}\n$cleaned"
    if (verificationKeywords.containsMatchIn(cleanedContext) &&
        verificationKeywords.replace(cleanedContext, "").any(Char::isDigit)) return ""
    val redacted = verificationCodes.replace(notificationLinks.replace(cleaned, REDACTED), REDACTED)
    if (redacted == cleaned) return cleaned
    return redacted.takeIf { visibleNotificationContent.containsMatchIn(it.replace(REDACTED, "")) }.orEmpty()
}

private fun stripControlWhitespace(text: String): String = buildString {
    for (char in text) {
        when {
            char < ' ' && char.isWhitespace() -> append(' ')
            char >= ' ' && char != '\u007f' -> append(char)
        }
    }
}

internal fun fitFeatureText(text: CharSequence, maxBytes: Int, stripControls: Boolean = false): FeatureText {
    val result = StringBuilder()
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        index += Character.charCount(codePoint)
        if (stripControls && (codePoint < 32 || codePoint == 127)) continue
        val scalar = if (codePoint in 0xd800..0xdfff) 0xfffd else codePoint
        val size = when {
            scalar <= 0x7f -> 1
            scalar <= 0x7ff -> 2
            scalar <= 0xffff -> 3
            else -> 4
        }
        if (bytes + size > maxBytes) return FeatureText(result.toString(), bytes, truncated = true)
        result.appendCodePoint(scalar)
        bytes += size
    }
    return FeatureText(result.toString(), bytes, truncated = false)
}

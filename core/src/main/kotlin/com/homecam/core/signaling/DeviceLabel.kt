package com.homecam.core.signaling

/**
 * The name a viewer gives itself when it pairs. It is written into the audit log and shown
 * in notifications, so it may not carry line breaks, direction overrides or a novel.
 */
object DeviceLabel {
    const val MAX_LENGTH = 60
    const val UNNAMED = "Unnamed device"

    fun clean(raw: String): String = raw
        .map { if (it.isWhitespace()) ' ' else it }
        .filterNot { it.category in UNPRINTABLE }
        .joinToString("")
        .trim()
        .take(MAX_LENGTH)
        .trimEnd { it.isWhitespace() || it.isHighSurrogate() }
        .ifEmpty { UNNAMED }

    private val UNPRINTABLE = setOf(
        CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.LINE_SEPARATOR,
        CharCategory.PARAGRAPH_SEPARATOR, CharCategory.UNASSIGNED, CharCategory.PRIVATE_USE,
    )
}

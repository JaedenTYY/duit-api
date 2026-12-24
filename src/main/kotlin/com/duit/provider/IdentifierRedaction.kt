package com.duit.provider

/**
 * Hides identifiers the AI does not need from text on its way out of Duit: email addresses, MyKad numbers, Malaysian
 * phone numbers, and card, account or reference numbers of 10 digits or more. Names, merchants, dates and amounts stay,
 * because the AI reads those. It cannot help with a receipt photo, which goes to OCR as it is.
 */
object IdentifierRedaction {
    const val HIDDEN = "****"
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")
    private val MYKAD = Regex("(?<![\\d-])\\d{6}-\\d{2}-\\d{4}(?![\\d-])")
    private val PHONE = Regex("(?<![\\w.,-])(?:\\+?60[ -]?|0)1\\d(?:[ -]?\\d){7,8}(?![\\d.,]*\\d)")
    private val CARD = Regex("(?<![\\d.,-])[\\dXx*]{4}([ -])[\\dXx*]{4}\\1[\\dXx*]{4}\\1\\d{4}(?![\\d-])")
    // Not followed or preceded by a decimal point or thousands comma, so an amount is never touched.
    private val LONG_NUMBER = Regex("(?<![\\d.,])\\d{10,}(?![\\d]|[.,]\\d)")
    private val ALL = listOf(EMAIL, MYKAD, CARD, PHONE, LONG_NUMBER)

    fun redact(text: String): String = ALL.fold(text) { current, pattern -> pattern.replace(current, HIDDEN) }
}

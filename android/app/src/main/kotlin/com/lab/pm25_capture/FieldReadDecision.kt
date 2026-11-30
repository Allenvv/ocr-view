package com.lab.pm25_capture

internal object FieldReadDecision {
    private val digits = Regex("[0-9]{3}")
    private val displayPunctuation = Regex("[0-9. ]+")

    /** A correction is a complete same-frame decode, corroborated by another full glyph reading. */
    fun resolve(text:String, segments:String?, perSlot:List<Char?>?, others:List<String>): String? {
        if (others.distinct().size > 1 || (segments != null && others.any { it != segments })) return null
        if (digits.matches(text) && (segments == null || segments == text)) {
            if (others.any { it != text }) return null
            for (i in text.indices) {
                val signal=perSlot?.get(i)
                if (text[i] in "17" && signal!=text[i]) return null
                if (signal!=null && signal!=text[i]) return null
            }
            return text
        }
        if (segments == null || segments !in others || !displayPunctuation.matches(text)) return null
        val compact=text.filter { it in '0'..'9' }
        if (!digits.matches(compact)) return null
        return segments.takeIf { it.indices.all { i -> it[i]==compact[i] || (it[i] in "17" && compact[i] in "17") } }
    }
}

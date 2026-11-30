package com.lab.pm25_capture

internal const val SCREEN_PIPELINE = "roi-phase-consensus-v1"

/** Vote on complete strings from independent frames, never on individual digits. */
internal object ScreenReadConsensus {
    data class Candidate(val text: String, val confidence: Double, val valid: Boolean)
    data class Decision(val winner: Int, val votes: Int, val reason: String? = null)

    fun decide(frames: List<Candidate>, low: Double): Decision {
        val valid = frames.indices.filter {
            val read = frames[it]
            read.valid && read.confidence in low..1.0
        }
        val groups = valid.groupBy { frames[it].text }
        val agreement = groups.values.maxByOrNull { it.size }.orEmpty()
        if (agreement.size < 2 || agreement.size * 2 <= frames.size) {
            return Decision(-1, agreement.size, "连续有效帧的整串读数未达成一致")
        }
        val text = frames[agreement.first()].text
        // A repeatedly blanked digit can otherwise win (9, 9, 999). Do not
        // guess a value, even when the competing string only adds a point.
        if (groups.keys.any { other -> other.length > text.length && isSubsequence(text, other) }) {
            return Decision(-1, agreement.size, "不同帧疑似漏字或漏小数点，请复核")
        }
        return Decision(agreement.minBy { frames[it].confidence }, agreement.size)
    }

    private fun isSubsequence(short: String, long: String): Boolean {
        var index = 0
        for (c in long) if (index < short.length && short[index] == c) index++
        return index == short.length
    }
}

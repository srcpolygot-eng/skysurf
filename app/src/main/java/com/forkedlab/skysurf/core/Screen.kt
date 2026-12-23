package com.forkedlab.skysurf.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** One thing on the screen. Bounds are real screen pixels. */
data class El(
    val id: Int, val role: String, val text: String, val viewId: String,
    val l: Int, val t: Int, val r: Int, val b: Int,
    val clickable: Boolean = false, val editable: Boolean = false, val scrollable: Boolean = false,
    val checked: Boolean? = null, val password: Boolean = false, val hint: String = "",
) {
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
    fun has(x: Int, y: Int) = x in l until r && y in t until b
    val area get() = (r - l).toLong() * (b - t)
}

class Screen(val app: String, val w: Int, val h: Int, val els: List<El>) {

    /** The size the screenshot is sent at. The button list uses the same numbers, so Claude sees one set of coordinates. */
    val img: Pair<Int, Int> by lazy { imageSize(w, h) }
    fun toReal(x: Int, y: Int): Pair<Int, Int> =
        (x.toLong() * w / img.first).toInt().coerceIn(1, w - 2) to (y.toLong() * h / img.second).toInt().coerceIn(1, h - 2)

    fun describe(): String {
        val sz = img
        val iw = sz.first
        val ih = sz.second
        return buildString(els.size * 40 + 32) {
            append("app ").append(app).append(", ").append(iw).append('x').append(ih).append('\n')
            for (e in els) {
                append(e.id).append(' ').append(e.role)
                val t = if (e.password) "(hidden)" else e.text
                if (t.isNotEmpty()) append(" \"").append(t).append('"')
                if (e.hint.isNotEmpty() && e.hint != t) append(" for \"").append(e.hint).append('"')
                else if (t.isEmpty() && e.viewId.isNotEmpty()) append(" #").append(e.viewId)
                append(" @").append((e.cx.toLong() * iw / w).toInt()).append(',').append((e.cy.toLong() * ih / h).toInt())
                if (e.checked == true) append(" on") else if (e.checked == false) append(" off")
                if (e.scrollable) append(" scrolls")
                append('\n')
            }
        }
    }

    /** Find the same thing again after the screen moved. Numbers are never trusted across two readings. */
    fun resolve(old: El): El? {
        val same = els.filter { it.role == old.role && it.viewId == old.viewId && it.text == old.text }
        val pool = same.ifEmpty {
            if (old.text.isNotEmpty()) els.filter { it.text == old.text && it.clickable == old.clickable }
            else emptyList()
        }.ifEmpty {
            // A field whose content changed, or a like button whose counter moved.
            if (old.viewId.isNotEmpty()) els.filter { it.viewId == old.viewId && it.role == old.role }.takeIf { it.size == 1 }.orEmpty()
            else if (old.hint.isNotEmpty()) els.filter { it.hint == old.hint && it.role == old.role }.takeIf { it.size == 1 }.orEmpty()
            else emptyList()
        }
        return pool.minByOrNull { abs(it.cx - old.cx) + abs(it.cy - old.cy) }
    }

    /** Text fields of the page itself, from the top. The browser's own address bar doesn't count. */
    fun field(n: Int): El? = els.filter { it.editable && it.viewId != "url_bar" && !it.text.startsWith("google.com/") }.sortedWith(compareBy({ it.cy / 40 }, { it.cx })).getOrNull(n - 1)

    /** [loose] also takes a button that only has the word somewhere inside: "Done. Search for flights" is not the Search button, so that comes last. */
    fun by(on: On, loose: Boolean = true): El? = when (on) {
        is On.Field -> field(on.n)
        is On.Under -> {
            val hq = norm(on.heading)
            els.firstOrNull { !it.clickable && norm(it.text) == hq }?.let { h ->
                els.filter { it.clickable && it.cy > h.cy && it.viewId != "toolbar" }.sortedBy { it.cy }.getOrNull(on.n - 1)
            }
        }
        is On.Label -> if (on.pick) {
            val q = norm(on.text)
            els.filter { it.clickable && !it.editable && startsWithWord(norm(it.text), q) }.minByOrNull { it.cy }
        } else byLabel(on.text, loose)
        else -> null
    }

    fun byLabel(label: String, loose: Boolean = true): El? {
        val q = norm(label)
        if (q.isEmpty()) {
            // "×" and "%": screen readers get a word for these, so look for the sign and for the word.
            val sign = label.trim(); val names = signs[sign].orEmpty()
            var byWord: El? = null
            for (e in els) {
                if (!e.clickable) continue
                if (e.text.trim() == sign) return e
                if (byWord == null && norm(e.text) in names) byWord = e
            }
            return byWord
        }
        var bestEl: El? = null
        var bestTier = 4
        var bestNonPress = true
        var bestLen = Int.MAX_VALUE
        for (e in els) {
            if (e.password) continue
            // "Message" means the message field, even when something is already typed in it.
            if (e.editable && e.hint.isNotEmpty() && norm(e.hint) == q) return e
            val w = norm(e.text)
            val tier = when {
                w == q -> 0
                w.startsWith(q) -> 1
                loose && containsWord(w, q) -> 2
                else -> continue
            }
            val nonPress = !(e.clickable || e.editable)
            val len = e.text.length
            if (tier < bestTier || (tier == bestTier && ((nonPress != bestNonPress && !nonPress) || (nonPress == bestNonPress && len < bestLen)))) {
                bestEl = e; bestTier = tier; bestNonPress = nonPress; bestLen = len
            }
        }
        return bestEl
    }

    /** The smallest clickable thing under a point: what a finger there would really press. */
    fun at(x: Int, y: Int): El? = els.filter { it.has(x, y) && (it.clickable || it.editable) }.minByOrNull { it.area }

    companion object {
        private val signs = mapOf(
            "×" to setOf("multiplication", "multiply", "times"), "*" to setOf("multiplication", "multiply", "times"),
            "÷" to setOf("division", "divide", "divided by"), "/" to setOf("division", "divide", "divided by", "slash"),
            "+" to setOf("plus", "addition", "add"), "-" to setOf("minus", "subtraction", "subtract"), "−" to setOf("minus", "subtraction", "subtract"),
            "%" to setOf("percent", "percentage", "per cent"), "=" to setOf("equals", "equal", "calculation", "result"), "." to setOf("point", "decimal", "decimal point", "dot"),
            "," to setOf("comma", "point", "decimal", "decimal point"),
        )

        private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")

        fun norm(s: String): String {
            if (s.isEmpty()) return ""
            return NON_WORD.replace(s.lowercase(), " ").trim()
        }

        fun startsWithWord(text: String, q: String): Boolean {
            if (!text.startsWith(q)) return false
            return text.length == q.length || text[q.length] == ' '
        }

        fun containsWord(text: String, q: String): Boolean {
            var idx = text.indexOf(q)
            while (idx >= 0) {
                val leftOk = idx == 0 || text[idx - 1] == ' '
                val end = idx + q.length
                val rightOk = end == text.length || text[end] == ' '
                if (leftOk && rightOk) return true
                idx = text.indexOf(q, idx + 1)
            }
            return false
        }

        /** About 1,000 image tokens: small enough to be quick, under the model's limits so it is never resized behind our back. */
        fun imageSize(w: Int, h: Int, maxEdge: Int = 1344, maxTokens: Int = 1100): Pair<Int, Int> {
            var s = minOf(1.0, maxEdge.toDouble() / max(w, h))
            while (ceil(w * s / 28) * ceil(h * s / 28) > maxTokens) s *= 0.99
            return max(1, (w * s).roundToInt()) to max(1, (h * s).roundToInt())
        }
    }
}

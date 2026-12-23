package com.forkedlab.skysurf

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.forkedlab.skysurf.core.El
import com.forkedlab.skysurf.core.Screen
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Reads the screen as a list of things with names and places, the same way a screen reader for blind users does. */
class Eyes(private val s: AccessibilityService) {
    private val wm = s.getSystemService(android.view.WindowManager::class.java)
    @Volatile var lastChange = 0L
    @Volatile var halted: () -> Boolean = { false }
    private var nodes = emptyMap<Int, AccessibilityNodeInfo>()
    @Volatile private var spotNode: AccessibilityNodeInfo? = null
    private var lastShot = 0L

    fun node(e: El): AccessibilityNodeInfo? = if (e.id == SPOT) spotNode else nodes[e.id]

    /** While a page slides in there is no app window at all for a moment. An empty list would only send Claude looking at pictures. */
    fun read(): Screen {
        var sc = once(); var left = 20
        while ((sc.app == "unknown" || sc.els.isEmpty()) && left-- > 0) { Thread.sleep(40); if (halted()) break; sc = once() }
        return sc
    }

    private fun once(): Screen {
        val m = wm.maximumWindowMetrics.bounds
        val els = ArrayList<El>(64); val map = HashMap<Int, AccessibilityNodeInfo>(64)
        var app = "unknown"
        val wins = runCatching { s.windows }.getOrDefault(emptyList())
        val tmpRect = Rect()
        val sysW = m.width() / 8; val sysH = m.height() / 8
        for (w in wins) {
            val type = w.type
            if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY || type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            // The navigation bar and the edge handle are always there and only cost reading time.
            if (type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                w.getBoundsInScreen(tmpRect)
                if (tmpRect.height() < sysH || tmpRect.width() < sysW) continue
            }
            val root = (if (Build.VERSION.SDK_INT >= 33) w.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST) else w.root) ?: continue
            if (w.isActive && type == AccessibilityWindowInfo.TYPE_APPLICATION) app = root.packageName?.toString() ?: app
            walk(root, els, map, m, tmpRect, 0)
            if (els.size >= MAX) break
        }
        nodes = map
        return Screen(app, m.width(), m.height(), els)
    }

    private fun walk(n: AccessibilityNodeInfo, out: MutableList<El>, map: MutableMap<Int, AccessibilityNodeInfo>, full: Rect, r: Rect, depth: Int, said: String = "") {
        if (out.size >= MAX || depth > 60 || !n.isVisibleToUser) return
        n.getBoundsInScreen(r)
        val inside = r.intersect(full) && r.width() > 4 && r.height() > 4
        val editable = n.isEditable
        val checkable = n.isCheckable
        val press = n.isClickable || n.isLongClickable || checkable
        val scrollable = n.isScrollable
        val hint = if (editable) (n.hintText ?: n.contentDescription)?.toString()?.trim().orEmpty() else ""
        val own = (n.text?.takeIf { it.isNotBlank() && !(editable && n.isShowingHintText) } ?: n.contentDescription.takeIf { !editable })?.toString().orEmpty()
        var known = said
        // Words that already named the row around them are not listed a second time.
        val repeat = !press && !editable && !scrollable && own.isNotBlank() && said.contains(own.take(60))
        // A clickable box that only holds other buttons adds nothing: the buttons inside are listed anyway.
        var collectedParts: ArrayList<String>? = null
        val vid = if (inside && !repeat && (press || editable || scrollable || own.isNotBlank())) n.viewIdResourceName else null
        var shell = false
        if (inside && !repeat && press && !editable && own.isBlank() && vid == null) {
            val parts = ArrayList<String>(6); inner(n, parts, 0)
            collectedParts = parts
            shell = parts.isEmpty() && holdsButtons(n, 0)
        }
        if (inside && !repeat && !shell && (press || editable || scrollable || own.isNotBlank())) {
            val l = r.left; val t = r.top; val right = r.right; val b = r.bottom
            var text = own
            if (press && !editable && text.isBlank()) {
                // A row is named by the words inside it.
                val parts = collectedParts ?: ArrayList<String>(6).also { inner(n, it, 0) }
                text = parts.distinct().joinToString(" · ")
            }
            if (press) known = text
            val id = out.size + 1
            out += El(
                id = id,
                role = when { editable -> "field"; checkable -> "switch"; press -> "button"; scrollable -> "list"; else -> "text" },
                text = WS.replace(text, " ").trim().take(120),
                viewId = vid?.substringAfter('/').orEmpty(),
                l = l, t = t, r = right, b = b,
                hint = hint.take(60), clickable = press, editable = editable, scrollable = scrollable,
                checked = if (checkable) n.isChecked else null, password = n.isPassword,
            )
            map[id] = n
        }
        val count = n.childCount
        for (i in 0 until count) {
            val c = n.getChild(i) ?: continue
            walk(c, out, map, full, r, depth + 1, known)
        }
    }

    private fun holdsButtons(n: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth >= 8) return false
        val count = n.childCount
        for (i in 0 until count) {
            val c = n.getChild(i) ?: continue
            if (c.isClickable || holdsButtons(c, depth + 1)) return true
        }
        return false
    }
    private fun inner(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 6 || out.size >= 6) return
        val count = n.childCount
        for (i in 0 until count) {
            val c = n.getChild(i) ?: continue
            if (c.isPassword || c.isClickable) continue
            (c.text ?: c.contentDescription)?.toString()?.takeIf { it.isNotBlank() }?.let { out += it.take(60) }
            inner(c, out, depth + 1)
            if (out.size >= 6) return
        }
    }

    /** What a quick look for one name found: the thing itself, or the same thing further down the page. */
    class Spot(val here: El?, val below: AccessibilityNodeInfo?)

    /** Looks for one button by its name and stops as soon as it is there. Listing the whole screen first takes a slow phone a third of a second. */
    fun spot(label: String, pick: Boolean, deep: Boolean = true): Spot {
        val q = Screen.norm(label); if (q.length < 3) return Spot(null, null)
        val m = wm.maximumWindowMetrics.bounds
        val sysW = m.width() / 8; val sysH = m.height() / 8
        val r = Rect(); val full = Rect(); val winRect = Rect()
        var below: AccessibilityNodeInfo? = null; var almost: El? = null; var almostNode: AccessibilityNodeInfo? = null; var seen = 0
        fun go(n: AccessibilityNodeInfo, depth: Int): El? {
            if (depth > 70 || ++seen > 6000) return null
            val vis = n.isVisibleToUser
            if (!deep && !vis) return null
            val edit = n.isEditable
            val click = n.isClickable
            if ((click || edit) && !n.isPassword) {
                val t = (if (edit) n.hintText ?: n.contentDescription else n.text?.takeIf { it.isNotBlank() } ?: n.contentDescription)?.toString().orEmpty()
                val w = Screen.norm(t); val same = w == q; val begins = !edit && Screen.startsWithWord(w, q)
                if (same && !(pick && edit) || begins) {
                    n.getBoundsInScreen(r)
                    // Half hidden behind the bar at the bottom counts as not here yet.
                    full.set(r)
                    if (vis && r.intersect(m) && r.width() > 4 && r.height() > 4 && r.height() * 2 > full.height()) {
                        val checkable = n.isCheckable
                        val e = El(id = SPOT, role = if (edit) "field" else "button", text = WS.replace(t, " ").trim().take(120), viewId = n.viewIdResourceName?.substringAfter('/').orEmpty(),
                            l = r.left, t = r.top, r = r.right, b = r.bottom, hint = if (edit) t.take(60) else "", clickable = click, editable = edit, scrollable = false, checked = if (checkable) n.isChecked else null, password = false)
                        if (same || pick) { spotNode = n; return e }
                        if (almost == null) { almost = e; almostNode = n }
                    } else if (below == null && (same || pick)) below = n
                }
            }
            val count = n.childCount
            for (i in 0 until count) {
                val c = n.getChild(i) ?: continue
                go(c, depth + 1)?.let { return it }
            }
            return null
        }
        for (w in runCatching { s.windows }.getOrDefault(emptyList())) {
            val type = w.type
            if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY || type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            if (type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                w.getBoundsInScreen(winRect)
                if (winRect.height() < sysH || winRect.width() < sysW) continue
            }
            val root = (if (Build.VERSION.SDK_INT >= 33) w.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST) else w.root) ?: continue
            go(root, 0)?.let { return Spot(it, null) }
        }
        almostNode?.let { spotNode = it }
        return Spot(almost, below)
    }

    /** Where it is right now, without reading anything else. Null when it is gone. */
    fun again(e: El): El? {
        val n = node(e) ?: return null
        if (!n.refresh() || !n.isVisibleToUser) return null
        val r = Rect().also(n::getBoundsInScreen)
        return e.copy(l = r.left, t = r.top, r = r.right, b = r.bottom)
    }
    fun show(n: AccessibilityNodeInfo) = n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)

    /** Scrolls a button or line with this label into view, if the page already holds it further down. */
    fun bring(label: String): Boolean {
        val q = Screen.norm(label); if (q.isEmpty()) return false
        var seen = 0
        fun go(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (n == null || depth > 70 || ++seen > 6000) return null
            // "Friday, January 15, 2027" is on the page as "Friday, January 15, 2027, 988 euros".
            val txt = (n.text ?: n.contentDescription)?.toString().orEmpty()
            if (txt.isNotEmpty() && Screen.startsWithWord(Screen.norm(txt), q) && (n.isClickable || depth > 0 && n.childCount == 0)) return n
            val count = n.childCount
            for (i in 0 until count) go(n.getChild(i), depth + 1)?.let { return it }
            return null
        }
        return go(s.rootInActiveWindow, 0)?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id) == true
    }

    /** Web pages cut one line into pieces: "3 cups" in one, "flour" in the next. This puts the whole line back together. */
    private fun whole(n: AccessibilityNodeInfo, own: String): String {
        var best = own; var p = n.parent
        for (i in 0 until 4) {
            p ?: break
            val parts = ArrayList<String>()
            var totalLen = 0
            fun go(x: AccessibilityNodeInfo, d: Int) {
                if (d > 8 || totalLen > 260) return
                val count = x.childCount
                if (count == 0 || parts.isEmpty() && x.text?.isNotBlank() == true && d > 0) {
                    (x.text ?: x.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it; totalLen += it.length }
                    return
                }
                for (k in 0 until count) x.getChild(k)?.let { go(it, d + 1) }
            }
            go(p, 0)
            val line = WS.replace(parts.joinToString(" "), " ")
            if (line.length > 200) break
            if (line.length > best.length) best = line
            p = p.parent
        }
        return best
    }

    private val amount = Regex("\\d\\s*(g|kg|ml|l|cups?|tbsp|tsp|oz|lb|min|minutes|hours?|hrs?|km|m|€|\\$|£|%|°)(\\b|\\s|$)", RegexOption.IGNORE_CASE)

    /** Every line on the page with these words, also far below the screen. The best one is scrolled into view. */
    fun find(words: String): List<String> {
        // "Moon | Galileo | space": the first idea that is on the page wins, the others are listed too.
        if ('|' in words) {
            return ideas(words.split('|').map { it.trim() }.filter { it.isNotEmpty() }.take(9))
        }
        return lines(words, jump = true)
    }

    /** Several words in one walk through the page. Links go first, with the exact name to press. */
    private fun ideas(all: List<String>): List<String> {
        class Hit(val text: String, val node: AccessibilityNodeInfo, val link: String?)
        val qs = all.map { Screen.norm(it) }; val hits = Array(qs.size) { ArrayList<Hit>() }; var seen = 0
        val links = LinkedHashMap<String, Int>()
        fun go(n: AccessibilityNodeInfo?, depth: Int, link: String?) {
            if (n == null || depth > 70 || ++seen > 9000) return
            val raw = (n.text ?: n.contentDescription)?.toString().orEmpty()
            val t = if (raw.isEmpty()) "" else WS.replace(raw, " ").trim()
            val click = n.isClickable
            val inLink = if (click && t.length in 2..60) t else link
            if (click && t.length in 3..45 && t[0].isLetter()) links[t] = (links[t] ?: 0) + 1
            if (t.isNotEmpty() && !n.isPassword) {
                val w = " ${Screen.norm(t)}"
                for (i in qs.indices) {
                    val q = qs[i]
                    if (q.isNotEmpty() && hits[i].size < 30 && w.contains(" $q")) hits[i] += Hit(t, n, inLink)
                }
            }
            val count = n.childCount
            for (i in 0 until count) go(n.getChild(i), depth + 1, inLink)
        }
        val t0 = SystemClock.uptimeMillis()
        go(s.rootInActiveWindow, 0, null)
        if (BuildConfig.TESTS) android.util.Log.i("Skysurf", "    walked $seen things in ${SystemClock.uptimeMillis() - t0} ms")
        val best = hits.map { h -> h.sortedBy { if (it.link == null) 1 else 0 }.distinctBy { Screen.norm(it.link ?: it.text) } }
        best.firstOrNull { it.isNotEmpty() }?.first()?.node?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
        return best.flatMapIndexed { i, h -> h.take(3).map { if (it.link != null) "${all[i]}: link \"${it.link}\"" else "${all[i]}: only text, ${it.text.take(90)}" } }.take(16) +
            // Looking for a way to a page: every link there is beats guessing what could be there.
            (if (all.size >= 5 && best[0].none { Screen.norm(it.link.orEmpty()) == qs[0] } && links.size > 30) listOf("ALL LINKS on this page: " + links.keys.take(320).joinToString(", ")) else emptyList())
    }

    /** Goes to a link by its name. The same words can also be a folded heading or a hidden copy, so each one is tried until one can be seen. */
    fun goTo(label: String): El? {
        val q = Screen.norm(label); val c = ArrayList<AccessibilityNodeInfo>(); var seen = 0
        fun go(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 70 || ++seen > 9000 || c.size >= 8) return
            if (n.isClickable && Screen.norm((n.text?.takeIf { it.isNotBlank() } ?: n.contentDescription)?.toString().orEmpty()) == q) c += n
            val count = n.childCount
            for (i in 0 until count) go(n.getChild(i), d + 1)
        }
        go(s.rootInActiveWindow, 0)
        val m = wm.maximumWindowMetrics.bounds
        val r = Rect(); val r2 = Rect()
        for (n in c) { if (halted()) return null
            show(n); var left = 8
            while (left-- > 0) { Thread.sleep(30); if (!n.refresh() || !n.isVisibleToUser) continue
                n.getBoundsInScreen(r); Thread.sleep(25); n.refresh(); n.getBoundsInScreen(r2)
                if (r == r2 && r.width() > 8 && r.height() > 8 && m.contains(r)) {
                    spotNode = n
                    return El(id = SPOT, role = "button", text = label, viewId = "", l = r.left, t = r.top, r = r.right, b = r.bottom, hint = "", clickable = true, editable = false, scrollable = false, checked = null, password = false)
                }
            }
        }
        return null
    }

    /** There is a whole page here already, not an empty one that is still loading. */
    fun full(): Boolean { var seen = 0
        fun go(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 70 || seen > 80) return; seen++; val count = n.childCount; for (i in 0 until count) go(n.getChild(i), d + 1) }
        go(s.rootInActiveWindow, 0); return seen > 80 }

    private fun lines(words: String, jump: Boolean): List<String> {
        val q = Screen.norm(words); if (q.isEmpty()) return emptyList()
        val hits = ArrayList<Pair<String, AccessibilityNodeInfo>>(); var seen = 0
        val needle = " $q"
        fun go(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 70 || hits.size >= 40 || ++seen > 6000) return
            val raw = (n.text ?: n.contentDescription)?.toString().orEmpty()
            val t = if (raw.isEmpty()) "" else WS.replace(raw, " ").trim()
            if (t.isNotEmpty() && !n.isPassword && " ${Screen.norm(t)}".contains(needle)) hits += whole(n, t) to n
            val count = n.childCount
            for (i in 0 until count) go(n.getChild(i), depth + 1)
        }
        go(s.rootInActiveWindow, 0)
        if (hits.isEmpty()) return emptyList()
        // "2 cups flour" answers more questions than "Which flour is best?", so short lines with a number go first.
        val order = hits.distinctBy { it.first }.sortedBy { (t, _) -> (if (amount.containsMatchIn(t)) 0 else if (t.any(Char::isDigit)) 2 else 4) + (if (t.length > 120) 1 else 0) }
        if (jump) order.first().second.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
        return order.take(12).map { it.first.take(200) }
    }

    /** Waits until the screen has been still for a moment. */
    fun settle(from: Long, quiet: Long = 120, atLeast: Long = 60, atMost: Long = 1600) {
        while (true) {
            val now = SystemClock.uptimeMillis(); val run = now - from
            if (run >= atMost || halted()) return
            if (run >= atLeast) {
                // Nothing moved yet: give slow apps a little longer before deciding nothing will.
                if (lastChange >= from) { if (now - lastChange >= quiet) return } else if (run >= 350) return
            }
            Thread.sleep(15)
        }
    }

    /** A JPEG at exactly the size Claude will look at. */
    fun photo(size: Pair<Int, Int>): String? {
        val wait = 350 - (SystemClock.uptimeMillis() - lastShot)
        if (wait > 0) Thread.sleep(wait)
        val done = CountDownLatch(1); var bmp: Bitmap? = null
        s.takeScreenshot(Display.DEFAULT_DISPLAY, { it.run() }, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                r.hardwareBuffer.use { hb -> bmp = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) }
                done.countDown()
            }
            override fun onFailure(code: Int) = done.countDown()
        })
        done.await(2, TimeUnit.SECONDS)
        lastShot = SystemClock.uptimeMillis()
        val b = bmp ?: return null
        val out = ByteArrayOutputStream(64 * 1024)
        val scaled = if (b.width == size.first && b.height == size.second) b else Bitmap.createScaledBitmap(b, size.first, size.second, true)
        try {
            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
        } finally {
            if (scaled !== b) scaled.recycle()
            b.recycle()
        }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private companion object {
        const val MAX = 160
        const val SPOT = -7
        val WS = Regex("\\s+")
    }
}

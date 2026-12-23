package com.forkedlab.skysurf.core

import kotlin.math.*

/**
 * Knows only five words, the four game moves and "stop", learned from a few examples in the player's own voice, and compares the sound itself.
 * A speech recognizer is made for sentences: it loses very short words and answers when it likes. This one answers 60 ms after the word.
 * Fed with 16 kHz sound as it arrives. No Android in here, so it can be tested on recordings.
 */
class Words(private val onWord: (String) -> Unit, private val onTaught: (String, ShortArray) -> Unit = { _, _ -> }) {
    private val known = HashMap<String, ArrayList<Array<FloatArray>>>()
    /** Set while learning: the next word heard becomes an example of this. */
    @Volatile var teaching: String? = null
    @Volatile var on = false
    /** Milliseconds since the microphone last heard somebody. */
    @Volatile var silentFor = 0L; private set
    val ready get() = synchronized(known) { ALL.all { (known[it]?.size ?: 0) >= 2 } }

    private val ring = ShortArray(RATE * 2); private var total = 0L
    private val level = FloatArray(200); private var frame = 0
    private var noise = 0f; private val first = ArrayList<Float>()
    private var start = -1; private var last = 0; private var quiet = 0; private var peak = 0f
    private var lastEnd = -999; private var lastPeak = 0f

    fun forget(d: String) { synchronized(known) { known.remove(d) } }
    fun learn(d: String, sound: ShortArray) { val f = features(sound); synchronized(known) { known.getOrPut(d) { ArrayList() } += f } }

    fun feed(b: ByteArray) {
        for (i in 0 until b.size / 2) {
            ring[(total % ring.size).toInt()] = ((b[2 * i + 1].toInt() shl 8) or (b[2 * i].toInt() and 255)).toShort()
            if (++total % HOP == 0L) step()
        }
    }

    /** One more 10 ms of sound: is this the loud middle of a word, and has it just ended? */
    private fun step() {
        var sum = 0.0
        for (k in 1..HOP) { val v = ring[((total - k) % ring.size).toInt()].toDouble(); sum += v * v }
        val v = (10 * log10(sum / HOP + 1)).toFloat()
        val i = frame++
        level[i % level.size] = v
        if (first.size < 30) { first += v; noise = first.sorted()[first.size / 3]; return }
        silentFor = if (v > noise + 14) 0 else silentFor + 10
        if (start < 0) {
            // What is left of a word after its loud part ("lef-t") is much quieter than the word.
            if (v > max(noise + 16, if (i - lastEnd < 45) lastPeak - 17 else 0f)) { start = i; peak = v; quiet = 0; last = i }
            else if (v < noise + 8) noise = .97f * noise + .03f * v else noise += .02f
            return
        }
        peak = max(peak, v)
        if (v > peak - DROP && v > noise + 10) { last = i; quiet = 0 } else quiet++
        if (quiet < HANG) return
        var a = start; start = -1
        if (i - a > 150) { lastEnd = last; lastPeak = peak; return }
        while (level[a % level.size] < peak - DROP) a++
        val long = last - a
        if (long < 6 || a - lastEnd < 25 && long <= 18) return
        lastEnd = last; lastPeak = peak
        if (long > 60 || !on && teaching == null) return
        val from = max(0, a - BEFORE) * HOP.toLong(); val to = min(total, (last + HANG) * HOP + 240L)
        if (total - from > ring.size) return
        val sound = ShortArray((to - from).toInt()) { ring[((from + it) % ring.size).toInt()] }
        val t = teaching
        if (t != null) { learn(t, sound); onTaught(t, sound) } else guess(sound)?.let(onWord)
    }

    fun guess(sound: ShortArray): String? {
        val f = features(sound)
        var bestWord: String? = null
        var bestDist = LIMIT
        synchronized(known) {
            for ((d, l) in known) {
                if (l.isEmpty()) continue
                val dists = FloatArray(l.size) { distance(f, l[it]) }
                dists.sort()
                val med = (dists[(dists.size - 1) / 2] + dists[dists.size / 2]) * 0.5f
                if (med < bestDist) {
                    bestDist = med
                    bestWord = d
                }
            }
        }
        return bestWord
    }

    companion object {
        const val RATE = 16000
        val ALL = listOf("left", "right", "up", "down", "stop")
        const val HANG = 6
        private const val HOP = 160; private const val WIN = 400; private const val FFT = 512
        private const val DROP = 19f; private const val BEFORE = 8; private const val LIMIT = 5f
        private const val BANDS = 24; private const val CEPS = 12
        private val hamming = DoubleArray(WIN) { .54 - .46 * cos(2 * PI * it / (WIN - 1)) }
        private val dct = Array(CEPS) { k -> DoubleArray(BANDS) { cos(PI * (k + 1) * (it + .5) / BANDS) / sqrt(12.0) } }
        private val melStart = IntArray(BANDS)
        private val melEnd = IntArray(BANDS)
        private val melWeights = run {
            fun up(h: Double) = 2595 * log10(1 + h / 700)
            fun down(m: Double) = 700 * (10.0.pow(m / 2595) - 1)
            val p = IntArray(BANDS + 2) { ((FFT + 1) * down(up(150.0) + (up(7000.0) - up(150.0)) * it / (BANDS + 1)) / RATE).toInt() }
            Array(BANDS) { i ->
                val start = p[i].coerceIn(0, FFT / 2)
                val end = p[i + 2].coerceIn(start, FFT / 2 + 1)
                melStart[i] = start
                melEnd[i] = end
                DoubleArray(end - start) { off ->
                    val k = start + off
                    when {
                        k in p[i] until p[i + 1] -> (k - p[i]).toDouble() / max(1, p[i + 1] - p[i])
                        k in p[i + 1] until p[i + 2] -> (p[i + 2] - k).toDouble() / max(1, p[i + 2] - p[i + 1])
                        else -> 0.0
                    }
                }
            }
        }
        private val bitRev = IntArray(FFT).also { rev ->
            var j = 0
            for (i in 1 until FFT) {
                var bit = FFT shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                rev[i] = j
            }
        }
        private val twiddleCos = Array(9) { stage ->
            val len = 1 shl (stage + 1)
            val half = len shr 1
            val w = -2 * PI / len
            DoubleArray(half) { cos(w * it) }
        }
        private val twiddleSin = Array(9) { stage ->
            val len = 1 shl (stage + 1)
            val half = len shr 1
            val w = -2 * PI / len
            DoubleArray(half) { sin(w * it) }
        }

        /** The shape of the sound every 10 ms, without its loudness or the colour of the room. */
        fun features(x: ShortArray): Array<FloatArray> {
            val n = 1 + (x.size - WIN) / HOP
            if (n < 4) return emptyArray()
            val c = Array(n) { DoubleArray(CEPS + 1) }
            val re = DoubleArray(FFT); val im = DoubleArray(FFT); val power = DoubleArray(FFT / 2 + 1); val band = DoubleArray(BANDS)
            val invBands = 1.0 / BANDS
            for (i in 0 until n) {
                re.fill(0.0); im.fill(0.0)
                val base = i * HOP
                for (j in 0 until WIN) {
                    val k = base + j
                    re[j] = (if (k == 0) x[0].toDouble() else x[k] - .97 * x[k - 1]) * hamming[j]
                }
                fft(re, im)
                for (k in 0..FFT / 2) power[k] = re[k] * re[k] + im[k] * im[k]
                var bandSum = 0.0
                for (b in 0 until BANDS) {
                    var s = 100.0
                    val start = melStart[b]
                    val weights = melWeights[b]
                    for (off in weights.indices) {
                        val w = weights[off]
                        if (w > 0.0) s += power[start + off] * w
                    }
                    val lv = ln(s)
                    band[b] = lv
                    bandSum += lv
                }
                val ci = c[i]
                for (k in 0 until CEPS) {
                    val dk = dct[k]
                    var sum = 0.0
                    for (b in 0 until BANDS) sum += band[b] * dk[b]
                    ci[k] = sum
                }
                ci[CEPS] = bandSum * invBands
            }
            var top = Double.NEGATIVE_INFINITY
            for (f in c) if (f[CEPS] > top) top = f[CEPS]
            for (f in c) f[CEPS] = (f[CEPS] - top) * .6
            val invN = .8 / n
            for (k in 0 until CEPS) {
                var sum = 0.0
                for (f in c) sum += f[k]
                val m = sum * invN
                for (f in c) f[k] -= m
            }
            val dim = 2 * (CEPS + 1)
            return Array(n) { i ->
                val out = FloatArray(dim)
                val ci = c[i]
                val dSrc = when { i + 2 < n -> c[i + 2]; i + 1 < n -> c[i + 1]; else -> null }
                for (k in 0..CEPS) out[k] = ci[k].toFloat()
                if (dSrc != null) {
                    for (q in 0..CEPS) out[CEPS + 1 + q] = ((dSrc[q] - ci[q]) * .7).toFloat()
                }
                out
            }
        }

        /** How different two sounds are, allowing one to be spoken slower than the other. */
        fun distance(a: Array<FloatArray>, b: Array<FloatArray>): Float {
            if (a.isEmpty() || b.isEmpty()) return 1e9f
            val m = b.size
            var up = FloatArray(m + 1) { 1e9f }
            var row = FloatArray(m + 1)
            up[0] = 0f
            for (x in a) {
                row[0] = 1e9f
                val dim = x.size
                for (j in 1..m) {
                    var s = 0f
                    val y = b[j - 1]
                    for (k in 0 until dim) {
                        val d = x[k] - y[k]
                        s += d * d
                    }
                    val d = sqrt(s)
                    val diag = up[j - 1] + 1.4f * d
                    val side = min(up[j], row[j - 1]) + d
                    row[j] = if (diag < side) diag else side
                }
                val tmp = up; up = row; row = tmp
            }
            return up[m] / (a.size + m)
        }

        private fun fft(re: DoubleArray, im: DoubleArray) {
            val n = re.size
            for (i in 1 until n) {
                val j = bitRev[i]
                if (i < j) { val t = re[i]; re[i] = re[j]; re[j] = t }
            }
            var len = 2
            var stage = 0
            while (len <= n) {
                val half = len shr 1
                val cs = twiddleCos[stage]
                val sn = twiddleSin[stage]
                var i = 0
                while (i < n) {
                    for (k in 0 until half) {
                        val c = cs[k]; val s = sn[k]
                        val p = i + k; val q = p + half
                        val r = re[q] * c - im[q] * s
                        val m = re[q] * s + im[q] * c
                        re[q] = re[p] - r; im[q] = im[p] - m
                        re[p] += r; im[p] += m
                    }
                    i += len
                }
                len = len shl 1
                stage++
            }
        }
    }
}

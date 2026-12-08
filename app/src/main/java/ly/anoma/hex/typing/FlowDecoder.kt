package ly.anoma.hex.typing

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Geometric glide/swipe decoder over [TypingModel], [PersonalWords], and [LearnedModel].
 * Normalizes coordinates by (pitchX, pitchY) so decoding is invariant to keyboard heightScale (80-130%)
 * and screen width. Target latency < 30 ms.
 */
internal class FlowDecoder(
    val model: TypingModel,
    @Volatile var personal: PersonalWords? = null,
    @Volatile var learned: LearnedModel? = null,
) {
    data class Candidate(val text: String, val cost: Double)

    private data class NormPt(val x: Double, val y: Double)
    private data class BeamState(
        val lo: Int,
        val hi: Int,
        val pathIdx: Int,
        val cost: Double,
        val lastKeyCode: Int,
    )
    private data class RawCandidate(val text: String, val lmCost: Double, val isUser: Boolean)
    private data class EndpointWord(val order: Int, val text: String, val count: Int)
    private data class EndpointIndex(val keyCodes: Set<Int>, val buckets: HashMap<Long, ArrayList<EndpointWord>>)

    private val lmWeight = if (model.language == "en") 0.45 else 0.40
    private val endpointCacheLock = Any()
    private var personalIndexOwner: PersonalWords? = null
    private var personalIndex: EndpointIndex? = null
    private var learnedIndexOwner: LearnedModel? = null
    private var learnedIndexRevision = -1
    private var learnedIndex: EndpointIndex? = null

    fun decode(
        grid: KeyGrid,
        path: List<KeyPoint>,
        previous: Int = -1,
        previousText: String? = null,
        swears: Boolean = false,
        capitalize: Boolean = false,
        allCaps: Boolean = false,
        limit: Int = 3,
    ): List<Candidate> {
        if (path.size < 2 || grid.pitchX <= 0.0 || grid.pitchY <= 0.0) return emptyList()

        // 1. Normalize key centres and resample user path into normalized (pitchX, pitchY) units
        val keyNorm = HashMap<Int, NormPt>(grid.centres.size)
        val baseCodes = ArrayList<Int>(grid.centres.size)
        val keyVariants = HashMap<Int, IntArray>() // baseCode -> all model codes sharing that physical key
        for ((ch, pt) in grid.centres) {
            val code = model.code(ch)
            if (code != 0) {
                keyNorm[code] = NormPt(pt.x / grid.pitchX, pt.y / grid.pitchY)
                baseCodes.add(code)
            }
        }
        if (baseCodes.isEmpty()) return emptyList()

        val variantLists = HashMap<Int, ArrayList<Int>>()
        for (code in baseCodes) variantLists[code] = ArrayList<Int>(3).apply { add(code) }
        for (code in 1..model.alphabet) {
            if (code in keyNorm) continue
            val base = model.bases[code]
            if (base in keyNorm) variantLists[base]?.add(code)
        }
        for ((base, list) in variantLists) keyVariants[base] = list.toIntArray()

        val normPath = resample(path.map { NormPt(it.x / grid.pitchX, it.y / grid.pitchY) }, RESAMPLE_N)
        if (normPath.size < 2) return emptyList()
        val m = normPath.size
        val startPt = normPath.first()
        val endPt = normPath.last()
        val corners = countCorners(normPath)

        // Start & end key candidates
        val startKeys = baseCodes.sortedBy { dist(startPt, keyNorm.getValue(it)) }.take(4)
        val endKeys = baseCodes.filter { dist(endPt, keyNorm.getValue(it)) <= MAX_END_DIST }
            .sortedBy { dist(endPt, keyNorm.getValue(it)) }.take(5).toSet()
        if (endKeys.isEmpty()) return emptyList()

        // Precompute distance from each path index to each physical key
        val keyDist = HashMap<Int, DoubleArray>(baseCodes.size)
        for (k in baseCodes) {
            val kp = keyNorm.getValue(k)
            val arr = DoubleArray(m) { i -> dist(normPath[i], kp) }
            keyDist[k] = arr
        }

        // 2. Beam search over TypingModel lexicon
        val rawFound = HashMap<String, RawCandidate>()
        var beam = ArrayList<BeamState>(BEAM_WIDTH)
        for (sk in startKeys) {
            val d0 = keyDist.getValue(sk)[0]
            if (d0 > MAX_START_DIST) continue
            for (c in keyVariants.getValue(sk)) {
                val child = model.child(0, model.size, 0, c)
                if (child != 0L) {
                    val accentPen = if (c == sk) 0.0 else ACCENT_STEP_PENALTY
                    beam.add(BeamState((child ushr 32).toInt(), child.toInt(), 0, d0 * START_WEIGHT + accentPen, sk))
                }
            }
        }

        val maxDepth = minOf(MAX_WORD_LEN, m + 4)
        for (depth in 1 until maxDepth) {
            if (beam.isEmpty()) break
            // Collect complete words at current depth
            for (s in beam) {
                if (s.pathIdx >= m - 6 && s.lastKeyCode in endKeys && model.length(s.lo) == depth) {
                    if (!model.neverSuggest.blocks(s.lo, swears, previous)) {
                        val text = model.text(s.lo)
                        val lm = model.languageCost(previous, s.lo) - (learned?.unigramBonus(model.language, text) ?: 0.0) -
                            (learned?.bigramBonus(model.language, previousText, text) ?: 0.0) +
                            (learned?.demotionPenalty(model.language, text) ?: 0.0)
                        val prev = rawFound[text]
                        if (prev == null || lm < prev.lmCost) rawFound[text] = RawCandidate(text, lm, isUser = false)
                    }
                }
            }

            val nextBeam = ArrayList<BeamState>(BEAM_WIDTH * 2)
            for (s in beam) {
                // Option A: double letter (stay on same physical key)
                for (c in keyVariants.getValue(s.lastKeyCode)) {
                    val child = model.child(s.lo, s.hi, depth, c)
                    if (child != 0L) {
                        nextBeam.add(BeamState((child ushr 32).toInt(), child.toInt(), s.pathIdx, s.cost + DOUBLE_LETTER_COST, s.lastKeyCode))
                    }
                }
                // Option B: advance along path to a nearby physical key
                if (s.pathIdx < m - 1) {
                    for (k in baseCodes) {
                        if (k == s.lastKeyCode) continue
                        val dists = keyDist.getValue(k)
                        var bestT = -1
                        var bestD = MAX_STEP_DIST
                        var entered = false
                        for (t in s.pathIdx + 1 until m) {
                            val d = dists[t]
                            if (d < bestD) {
                                bestD = d; bestT = t; entered = true
                            } else if (entered && d > bestD + 0.15) {
                                break
                            }
                        }
                        if (bestT < 0) continue
                        for (c in keyVariants.getValue(k)) {
                            val child = model.child(s.lo, s.hi, depth, c)
                            if (child != 0L) {
                                val accentPen = if (c == k) 0.0 else ACCENT_STEP_PENALTY
                                nextBeam.add(BeamState((child ushr 32).toInt(), child.toInt(), bestT, s.cost + bestD + accentPen, k))
                            }
                        }
                    }
                }
            }
            if (nextBeam.size > BEAM_WIDTH) {
                nextBeam.sortBy { it.cost }
                beam = ArrayList(nextBeam.subList(0, BEAM_WIDTH))
            } else {
                beam = nextBeam
            }
        }
        // Final depth check
        for (s in beam) {
            if (s.pathIdx >= m - 4 && s.lastKeyCode in endKeys && model.length(s.lo) == maxDepth) {
                if (!model.neverSuggest.blocks(s.lo, swears, previous)) {
                    val text = model.text(s.lo)
                    val lm = model.languageCost(previous, s.lo) - (learned?.unigramBonus(model.language, text) ?: 0.0) -
                        (learned?.bigramBonus(model.language, previousText, text) ?: 0.0) +
                        (learned?.demotionPenalty(model.language, text) ?: 0.0)
                    rawFound.putIfAbsent(text, RawCandidate(text, lm, isUser = false))
                }
            }
        }

        // Also include matching PersonalWords and LearnedModel words whose start & end keys match.
        // Endpoint indexes keep those scans out of the per-glide hot path without changing which
        // words reach DTW or their original ordering.
        val startKeySet = startKeys.take(3).toSet()
        val keyCodes = keyNorm.keys.toSet()
        personal?.let { pw ->
            val index = personalEndpointIndex(pw, keyNorm, keyCodes)
            for (word in matchingEndpointWords(index, startKeySet, endKeys)) {
                rawFound[word.text] = RawCandidate(word.text, USER_LM_COST, isUser = true)
            }
        }
        learned?.let { lm ->
            val index = learnedEndpointIndex(lm, keyNorm, keyCodes)
            for (word in matchingEndpointWords(index, startKeySet, endKeys)) {
                val bonus = minOf(4.5, 0.7 * kotlin.math.ln(1.0 + word.count))
                val lmCost = (USER_LM_COST - bonus).coerceAtLeast(1.5)
                val existing = rawFound[word.text]
                if (existing == null || lmCost < existing.lmCost) {
                    rawFound[word.text] = RawCandidate(word.text, lmCost, isUser = true)
                }
            }
        }

        if (rawFound.isEmpty()) return emptyList()

        // 3. Exact DTW / shape rescoring on candidates
        val scored = ArrayList<Candidate>(rawFound.size)
        for (cand in rawFound.values) {
            val idealPts = ArrayList<NormPt>(cand.text.length)
            var ok = true
            for (ch in cand.text) {
                val b = baseOfChar(ch, keyNorm)
                val kp = keyNorm[b]
                if (kp == null) { ok = false; break }
                if (idealPts.isEmpty() || idealPts.last() != kp) idealPts.add(kp)
            }
            if (!ok || idealPts.isEmpty()) continue
            val ideal = if (idealPts.size == 1) List(m) { idealPts[0] } else resample(idealPts, m)
            val shapeDist = dtw(normPath, ideal)
            val startDist = dist(startPt, idealPts.first())
            val endDist = dist(endPt, idealPts.last())
            val cornerPenalty = if (corners > idealPts.size + 1) (corners - idealPts.size - 1) * 0.6 else 0.0
            val totalCost = shapeDist * SHAPE_WEIGHT + (startDist + endDist) * ENDPOINT_WEIGHT + cornerPenalty + lmWeight * cand.lmCost
            val cased = applyCase(cand.text, cand.isUser, capitalize, allCaps)
            scored.add(Candidate(cased, totalCost))
        }

        scored.sortBy { it.cost }
        val out = ArrayList<Candidate>(limit)
        for (c in scored) {
            if (out.none { it.text.equals(c.text, ignoreCase = true) }) {
                out.add(c)
                if (out.size >= limit) break
            }
        }
        return out
    }

    private fun baseOfChar(ch: Char, keyNorm: Map<Int, NormPt>): Int {
        val c = model.code(ch.lowercaseChar())
        return if (c == 0) 0 else if (c in keyNorm) c else model.bases[c]
    }

    private fun endpointKey(first: Int, last: Int) = (first.toLong() shl 32) or (last.toLong() and 0xffffffffL)

    private fun buildEndpointIndex(words: List<Pair<String, Int>>, keyNorm: Map<Int, NormPt>, keyCodes: Set<Int>): EndpointIndex {
        val buckets = HashMap<Long, ArrayList<EndpointWord>>()
        words.forEachIndexed { order, item ->
            val text = item.first
            if (text.length < 2) return@forEachIndexed
            val first = baseOfChar(text.first(), keyNorm)
            val last = baseOfChar(text.last(), keyNorm)
            if (first == 0 || last == 0) return@forEachIndexed
            buckets.getOrPut(endpointKey(first, last)) { ArrayList() }.add(EndpointWord(order, text, item.second))
        }
        return EndpointIndex(keyCodes, buckets)
    }

    private fun matchingEndpointWords(index: EndpointIndex, startKeys: Set<Int>, endKeys: Set<Int>): List<EndpointWord> {
        val out = ArrayList<EndpointWord>()
        for (first in startKeys) for (last in endKeys) {
            index.buckets[endpointKey(first, last)]?.let(out::addAll)
        }
        return out.sortedBy { it.order }
    }

    private fun personalEndpointIndex(pw: PersonalWords, keyNorm: Map<Int, NormPt>, keyCodes: Set<Int>): EndpointIndex =
        synchronized(endpointCacheLock) {
            var index = personalIndex
            if (personalIndexOwner !== pw || index?.keyCodes != keyCodes) {
                val words = ArrayList<Pair<String, Int>>(pw.size)
                for (i in 0 until pw.size) words.add(pw.text(i) to 0)
                index = buildEndpointIndex(words, keyNorm, keyCodes)
                personalIndexOwner = pw
                personalIndex = index
            }
            index!!
        }

    private fun learnedEndpointIndex(lm: LearnedModel, keyNorm: Map<Int, NormPt>, keyCodes: Set<Int>): EndpointIndex =
        synchronized(endpointCacheLock) {
            var index = learnedIndex
            if (learnedIndexOwner !== lm || learnedIndexRevision != lm.lexiconRevision || index?.keyCodes != keyCodes) {
                val copiedRevision = lm.lexiconRevision
                val activeWords = lm.allWords(model.language).filter { (w, _) -> !lm.isDemoted(model.language, w) }
                index = buildEndpointIndex(activeWords, keyNorm, keyCodes)
                learnedIndexOwner = lm
                learnedIndexRevision = copiedRevision
                learnedIndex = index
            }
            index!!
        }

    private fun isSimpleTitleCase(word: String): Boolean =
        word.isNotEmpty() && word[0].isUpperCase() && word.drop(1).none { it.isUpperCase() }

    private fun ordinary(word: String): Boolean = word.lowercase().let {
        (model.index(it) >= 0 || model.known(it)) && (model.capitals?.percent(it) ?: -1) < 95
    }

    private fun applyCase(word: String, isUser: Boolean, capitalize: Boolean, allCaps: Boolean): String {
        if (allCaps) return word.uppercase()
        if (isUser) {
            val base = if (isSimpleTitleCase(word) && ordinary(word)) word.lowercase() else word
            return if (capitalize && base.firstOrNull()?.isLowerCase() == true) base.replaceFirstChar { it.uppercase() } else base
        }
        var res = word
        if (model.language == "en" && (res == "i" || res.startsWith("i'"))) res = "I" + res.drop(1)
        else if (res.length >= 2 && res == res.lowercase() && (model.capitals?.percent(res) ?: -1) >= 95) {
            res = res.replaceFirstChar { it.uppercase() }
        }
        if (capitalize && res.firstOrNull()?.isLowerCase() == true) {
            res = res.replaceFirstChar { it.uppercase() }
        }
        return res
    }

    private fun resample(pts: List<NormPt>, n: Int): List<NormPt> {
        if (pts.size <= 1) return pts
        val dedup = ArrayList<NormPt>(pts.size)
        dedup.add(pts[0])
        for (i in 1 until pts.size) {
            if (dist(dedup.last(), pts[i]) > 0.02) dedup.add(pts[i])
        }
        if (dedup.size == 1) return List(n) { dedup[0] }
        var totalLen = 0.0
        for (i in 1 until dedup.size) totalLen += dist(dedup[i - 1], dedup[i])
        if (totalLen <= 1e-6) return List(n) { dedup[0] }

        val step = totalLen / (n - 1)
        val out = ArrayList<NormPt>(n)
        out.add(dedup[0])
        var acc = 0.0
        var i = 1
        var prev = dedup[0]
        while (i < dedup.size && out.size < n) {
            val cur = dedup[i]
            val d = dist(prev, cur)
            if (acc + d >= step) {
                val t = (step - acc) / d
                val nx = prev.x + t * (cur.x - prev.x)
                val ny = prev.y + t * (cur.y - prev.y)
                val np = NormPt(nx, ny)
                out.add(np)
                prev = np
                acc = 0.0
            } else {
                acc += d
                prev = cur
                i++
            }
        }
        while (out.size < n) out.add(dedup.last())
        return out
    }

    private fun countCorners(pts: List<NormPt>): Int {
        if (pts.size < 3) return 0
        var count = 0
        var i = 2
        while (i < pts.size - 2) {
            val ax = pts[i].x - pts[i - 2].x
            val ay = pts[i].y - pts[i - 2].y
            val bx = pts[i + 2].x - pts[i].x
            val by = pts[i + 2].y - pts[i].y
            val la = sqrt(ax * ax + ay * ay)
            val lb = sqrt(bx * bx + by * by)
            if (la > 0.1 && lb > 0.1) {
                val cos = (ax * bx + ay * by) / (la * lb)
                if (cos < 0.55) { count++; i += 2 }
            }
            i++
        }
        return count
    }

    private fun dtw(a: List<NormPt>, b: List<NormPt>): Double {
        val n = a.size
        val band = 6
        var prev = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
        var curr = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
        prev[0] = 0.0
        for (i in 1..n) {
            curr.fill(Double.POSITIVE_INFINITY)
            val jStart = maxOf(1, i - band)
            val jEnd = minOf(n, i + band)
            for (j in jStart..jEnd) {
                val d = dist(a[i - 1], b[j - 1])
                curr[j] = d + minOf(prev[j], curr[j - 1], prev[j - 1])
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[n] / n
    }

    private fun dist(a: NormPt, b: NormPt) = hypot(a.x - b.x, a.y - b.y)

    private companion object {
        const val RESAMPLE_N = 28
        const val BEAM_WIDTH = 64
        const val MAX_WORD_LEN = 20
        const val MAX_START_DIST = 1.35
        const val MAX_END_DIST = 1.35
        const val MAX_STEP_DIST = 1.35
        const val DOUBLE_LETTER_COST = 0.40
        const val ACCENT_STEP_PENALTY = 0.12
        const val START_WEIGHT = 1.6
        const val SHAPE_WEIGHT = 18.0
        const val ENDPOINT_WEIGHT = 6.5
        const val USER_LM_COST = 6.0
    }
}

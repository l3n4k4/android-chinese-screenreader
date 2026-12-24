package app.diandu

import android.content.Context
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream

/**
 * Offline Sino-Vietnamese (Hán-Việt) readings keyed by character and numbered
 * pinyin (so polyphonic characters like 中 zhōng=trung vs zhòng=trúng, 好
 * hǎo=hảo vs hào=hiếu resolve contextually).
 */
class HanViet internal constructor(
    private val map: Map<String, List<Pair<String, String>>>,
) {
    fun lookupChar(char: String, numberedSyllable: String? = null): String? {
        val list = map[char] ?: return null
        val syl = numberedSyllable?.let(::normalizePinyin)
        if (!syl.isNullOrEmpty()) {
            list.firstOrNull { it.first == syl }?.let { return it.second }
            // Neutral tone (5) often matches a toned reading's base syllable.
            if (syl.endsWith('5') && syl.length > 1) {
                val base = syl.dropLast(1)
                list.firstOrNull { it.first.dropLast(1) == base }?.let { return it.second }
            }
        }
        list.firstOrNull { it.first == "*" }?.let { return it.second }
        return list.firstOrNull()?.second
    }

    /**
     * Produces space-separated Hán-Việt readings for the Han characters in
     * [word]. Passing [tradWord] (when known from a dictionary entry) improves
     * disambiguation for simplified characters that merged multiple traditional
     * forms (e.g., 干 ← 干/乾/幹).
     */
    fun reading(word: String, numberedPinyin: String?, tradWord: String? = null): String? {
        val chars = wordCharacters(word)
        if (chars.isEmpty()) return null
        val tradChars = tradWord?.let(::wordCharacters)?.takeIf { it.size == chars.size }
        val syllables = numberedPinyin
            ?.trim()
            ?.split(WHITESPACE_RE)
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

        val hanIndices = chars.indices.filter { isHanChar(chars[it]) }
        if (hanIndices.isEmpty()) return null

        val out = ArrayList<String>(hanIndices.size)
        val alignedAll = syllables.size == chars.size
        val alignedHan = syllables.size == hanIndices.size
        for ((hanPos, charIdx) in hanIndices.withIndex()) {
            val syl = when {
                alignedAll -> syllables[charIdx]
                alignedHan -> syllables[hanPos]
                else -> null
            }
            val hv = tradChars?.get(charIdx)?.let { lookupChar(it, syl) }
                ?: lookupChar(chars[charIdx], syl)
            if (hv != null) out.add(hv)
        }
        return out.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** Hán-Việt reading across a segmented sentence (using each word's best entry). */
    internal fun readingForWords(words: List<SentenceWord>): String? {
        val parts = ArrayList<String>(words.size)
        for (w in words) {
            val best = preferredReadings(w.entries).firstOrNull()
            val hv = if (best != null) {
                reading(best.simp, best.pinyin, tradWord = best.trad)
            } else {
                reading(w.text, null)
            }
            if (!hv.isNullOrBlank()) parts.add(hv)
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    companion object {
        private val WHITESPACE_RE = Regex("\\s+")
        @Volatile private var instance: HanViet? = null

        private fun isHanChar(s: String): Boolean =
            s.isNotEmpty() && Character.UnicodeScript.of(s.codePointAt(0)) == Character.UnicodeScript.HAN

        internal fun normalizePinyin(s: String): String =
            s.trim().lowercase().replace("u:", "v").replace("ü", "v")

        internal fun parse(stream: InputStream): HanViet {
            val map = HashMap<String, MutableList<Pair<String, String>>>(14000)
            BufferedReader(InputStreamReader(GZIPInputStream(stream), Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: break
                    val t1 = l.indexOf('\t')
                    if (t1 <= 0) continue
                    val t2 = l.indexOf('\t', t1 + 1)
                    if (t2 <= t1 + 1) continue
                    val ch = l.substring(0, t1)
                    val py = l.substring(t1 + 1, t2)
                    val hv = l.substring(t2 + 1)
                    map.getOrPut(ch) { ArrayList(2) }.add(py to hv)
                }
            }
            return HanViet(map)
        }

        fun get(context: Context): HanViet {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                return parse(context.applicationContext.assets.open("hanviet.dat")).also {
                    instance = it
                }
            }
        }
    }
}

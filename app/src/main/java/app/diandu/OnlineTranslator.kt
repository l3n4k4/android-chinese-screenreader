package app.diandu

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections

/**
 * Lightweight online phrase/sentence translator with a 3-tier fallback
 * (Google clients5 dict-chrome-ex -> Google translate_a/single client=at -> MyMemory)
 * and an in-memory LRU cache.
 */
object OnlineTranslator {
    private const val CACHE_SIZE = 200
    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 6000
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 16; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val ANDROID_TRANSLATE_UA =
        "AndroidTranslate/5.3.0.RC02.130475354-53000263 5.1 phone TRANSLATE_OPM5_TEST_1"

    private val cache: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > CACHE_SIZE
        }
    )

    fun targetLangFor(defLang: String): String = when (defLang) {
        Dictionary.LANG_VI, Dictionary.LANG_VI_EN -> "vi"
        Dictionary.LANG_DE -> "de"
        else -> "en"
    }

    fun cached(text: String, targetLang: String): String? = cache["$targetLang:$text"]

    fun translate(text: String, targetLang: String): Result<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return Result.success("")
        val cacheKey = "$targetLang:$clean"
        cache[cacheKey]?.let { return Result.success(it) }

        val encoded = URLEncoder.encode(clean, "UTF-8")
        var lastError: Throwable? = null

        val attempts: List<() -> String> = listOf(
            {
                val url =
                    "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=zh-CN&tl=$targetLang&q=$encoded"
                parseClients5Json(fetch(url, BROWSER_UA))
            },
            {
                val url =
                    "https://translate.google.com/translate_a/single?client=at&dt=t&sl=zh-CN&tl=$targetLang&q=$encoded"
                parseGoogleSingleJson(fetch(url, ANDROID_TRANSLATE_UA))
            },
            {
                val url =
                    "https://api.mymemory.translated.net/get?q=$encoded&langpair=zh-CN|$targetLang"
                parseMyMemoryJson(fetch(url, BROWSER_UA))
            },
        )

        for (attempt in attempts) {
            val res = runCatching(attempt)
            val translated = res.getOrNull()?.trim()
            if (!translated.isNullOrEmpty()) {
                cache[cacheKey] = translated
                return Result.success(translated)
            }
            lastError = res.exceptionOrNull()
        }
        return Result.failure(lastError ?: IllegalStateException("Translation failed"))
    }

    private fun fetch(endpoint: String, userAgent: String): String {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept", "application/json, text/plain, */*")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseClients5Json(json: String): String {
        val arr = JSONArray(json)
        if (arr.length() == 0) return ""
        val first = arr.opt(0)
        return when (first) {
            is String -> first.trim()
            is JSONArray -> first.optString(0, "").trim()
            else -> ""
        }
    }

    internal fun parseGoogleSingleJson(json: String): String {
        val root = JSONArray(json)
        val segments = root.optJSONArray(0) ?: return ""
        val sb = StringBuilder()
        for (i in 0 until segments.length()) {
            val seg = segments.optJSONArray(i) ?: continue
            val piece = seg.optString(0, "")
            if (piece.isNotEmpty() && piece != "null") sb.append(piece)
        }
        return sb.toString().trim()
    }

    internal fun parseMyMemoryJson(json: String): String {
        val root = JSONObject(json)
        val data = root.optJSONObject("responseData") ?: return ""
        return data.optString("translatedText", "").trim()
    }
}

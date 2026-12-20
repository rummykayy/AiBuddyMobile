package com.buddy.mobile.ai

import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class WebGroundingResult(
    val currentDateTimeLine: String,
    val directDateAnswer: String? = null,
    val webFacts: String? = null,
    val sources: List<String> = emptyList(),
    val latencyMs: Long = 0L
)

/**
 * Provides accurate live local date/time context and real-time HTTPS web search grounding
 * (DuckDuckGo Instant Answer, Wikipedia REST summary, Open-Meteo weather) for up-to-date answers.
 */
@Singleton
class LiveWebGrounder @Inject constructor(
    baseHttpClient: OkHttpClient
) {
    private val httpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2800, TimeUnit.MILLISECONDS)
        .writeTimeout(2000, TimeUnit.MILLISECONDS)
        .build()

    fun currentDateTimeSummary(language: BuddyLanguage = BuddyLanguage.ENGLISH): String {
        val now = ZonedDateTime.now()
        val engFmt = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy 'at' h:mm a z (XXX)", Locale.ENGLISH)
        val formatted = now.format(engFmt)
        return if (language == BuddyLanguage.TAMIL) {
            "Current Date/Time: $formatted (Tamil day: ${tamilDayName(now.dayOfWeek.value)})"
        } else {
            "Current Date/Time: $formatted"
        }
    }

    suspend fun ground(
        query: String,
        online: Boolean,
        webEnabled: Boolean,
        language: BuddyLanguage
    ): WebGroundingResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val now = ZonedDateTime.now()
        val dateLine = currentDateTimeSummary(language)

        // Direct date / day / time questions always return exact verified clock data
        if (isDateTimeQuery(query)) {
            val answer = buildDateAnswer(now, query, language)
            BuddyTraceBus.record(
                category = TraceCategory.AI_WEB,
                title = "Live Date/Time Grounding",
                detail = "lang=${language.tag} answer=\"$answer\""
            )
            return@withContext WebGroundingResult(
                currentDateTimeLine = dateLine,
                directDateAnswer = answer,
                sources = listOf("system-clock"),
                latencyMs = System.currentTimeMillis() - t0
            )
        }

        if (!online || !webEnabled || isCasualChat(query)) {
            return@withContext WebGroundingResult(
                currentDateTimeLine = dateLine,
                latencyMs = System.currentTimeMillis() - t0
            )
        }

        val snippets = mutableListOf<String>()
        val sources = mutableListOf<String>()

        withTimeoutOrNull(3_200L) {
            if (isCurrencyQuery(query)) {
                fetchExchangeRates(query)?.let { (summary, src) ->
                    snippets.add(summary)
                    sources.add(src)
                }
            }

            if (snippets.isEmpty() && isWeatherQuery(query)) {
                fetchOpenMeteoWeather(query)?.let { (summary, src) ->
                    snippets.add(summary)
                    sources.add(src)
                }
            }

            if (snippets.isEmpty()) {
                fetchDuckDuckGoInstant(query)?.let { (summary, src) ->
                    snippets.add(summary)
                    sources.add(src)
                }
            }

            if (snippets.isEmpty()) {
                fetchWikipediaSummary(query)?.let { (summary, src) ->
                    snippets.add(summary)
                    sources.add(src)
                }
            }

            if (snippets.isEmpty()) {
                fetchDuckDuckGoHtmlSnippets(query)?.let { (summary, src) ->
                    snippets.add(summary)
                    sources.add(src)
                }
            }
        }

        val latency = System.currentTimeMillis() - t0
        val joined = snippets.joinToString("\n").take(900).ifBlank { null }
        BuddyTraceBus.record(
            category = TraceCategory.AI_WEB,
            title = if (joined != null) "Web Grounding Hit" else "Web Grounding Empty",
            detail = "q=\"${query.take(60)}\" sources=${sources.joinToString(",")} latency=${latency}ms",
            level = if (joined != null) TraceLevel.INFO else TraceLevel.DEBUG
        )

        WebGroundingResult(
            currentDateTimeLine = dateLine,
            webFacts = joined,
            sources = sources,
            latencyMs = latency
        )
    }

    private fun isCasualChat(query: String): Boolean {
        val norm = query.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").replace(Regex("\\s+"), " ").trim()
        val stripped = norm.removePrefix("hi ").removePrefix("hello ").removePrefix("hey ").trim()
        val casualExact = setOf(
            "hi", "hello", "hey", "hi there", "hello mavi", "hi mavi", "hey mavi", "hello buddy", "hi buddy", "hey buddy",
            "how are you", "how are u", "how are you doing", "how r u", "are you there",
            "good morning", "good afternoon", "good evening", "good night",
            "thanks", "thank you", "ok", "okay", "bye", "goodbye",
            "talk in tamil", "speak in tamil", "speak tamil", "tamil please"
        )
        if (norm in casualExact || stripped in casualExact) return true
        val tamilNorm = query.trim()
        return tamilNorm == "வணக்கம்" || tamilNorm == "நன்றி" || tamilNorm == "தமிழ்"
    }

    suspend fun translateText(text: String, targetLangCode: String): String? = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext null
        runCatching {
            val url = "https://translate.googleapis.com/translate_a/single".toHttpUrl().newBuilder()
                .addQueryParameter("client", "gtx")
                .addQueryParameter("sl", "auto")
                .addQueryParameter("tl", targetLangCode)
                .addQueryParameter("dt", "t")
                .addQueryParameter("q", text.take(800))
                .build()
            val body = getUrl(url.toString()) ?: return@runCatching null
            val outer = JSONArray(body)
            val segments = outer.optJSONArray(0) ?: return@runCatching null
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i) ?: continue
                sb.append(seg.optString(0))
            }
            sb.toString().trim().takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun isDateTimeQuery(query: String): Boolean {
        val lower = query.lowercase()
        val engCues = listOf(
            "what date", "today's date", "todays date", "current date", "what is the date",
            "what day is", "today's day", "what time", "current time", "what year is it",
            "which day", "date today", "day today", "time now"
        )
        val taCues = listOf("தேதி", "நாள்", "கிழமை", "நேரம்", "இன்று என்ன")
        return engCues.any { lower.contains(it) } || taCues.any { query.contains(it) }
    }

    private fun isWeatherQuery(query: String): Boolean {
        val lower = query.lowercase()
        return lower.contains("weather") || lower.contains("temperature") ||
            lower.contains("forecast") || query.contains("வானிலை")
    }

    private fun isCurrencyQuery(query: String): Boolean {
        val lower = query.lowercase()
        return lower.contains("exchange rate") || lower.contains("currency") ||
            lower.contains("rupee") || lower.contains("inr") ||
            lower.contains("usd") || lower.contains("dollar") ||
            lower.contains("euro") || lower.contains("pound") ||
            query.contains("ரூபாய்")
    }

    private fun fetchExchangeRates(query: String): Pair<String, String>? = runCatching {
        val body = getUrl("https://open.er-api.com/v6/latest/USD") ?: return@runCatching null
        val obj = JSONObject(body)
        if (obj.optString("result") != "success") return@runCatching null
        val rates = obj.optJSONObject("rates") ?: return@runCatching null
        val inr = rates.optDouble("INR", Double.NaN)
        val eur = rates.optDouble("EUR", Double.NaN)
        val gbp = rates.optDouble("GBP", Double.NaN)
        val aed = rates.optDouble("AED", Double.NaN)
        if (inr.isNaN()) return@runCatching null
        val updated = obj.optString("time_last_update_utc").take(22)
        val lower = query.lowercase()
        val summary = buildString {
            append(String.format(Locale.US, "Live exchange rate: 1 USD = %.2f INR (Indian Rupees)", inr))
            if (!eur.isNaN() && lower.contains("eur")) append(String.format(Locale.US, ", 1 EUR = %.2f INR", inr / eur))
            if (!gbp.isNaN() && (lower.contains("gbp") || lower.contains("pound"))) append(String.format(Locale.US, ", 1 GBP = %.2f INR", inr / gbp))
            if (!aed.isNaN() && (lower.contains("aed") || lower.contains("dirham"))) append(String.format(Locale.US, ", 1 AED = %.2f INR", inr / aed))
            if (updated.isNotBlank()) append(" (updated $updated)")
            append(".")
        }
        summary to "open-er-api"
    }.getOrNull()

    private fun buildDateAnswer(now: ZonedDateTime, query: String, language: BuddyLanguage): String {
        val lower = query.lowercase()
        val timeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
        val dateFmt = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.ENGLISH)
        return if (language == BuddyLanguage.TAMIL) {
            val tamilDay = tamilDayName(now.dayOfWeek.value)
            val dateStr = "${now.dayOfMonth}/${now.monthValue}/${now.year}"
            val timeStr = now.format(timeFmt)
            "இன்று $tamilDay, தேதி $dateStr, இப்போது நேரம் $timeStr."
        } else if (lower.contains("time") && !lower.contains("date") && !lower.contains("day")) {
            "The current time is ${now.format(timeFmt)} on ${now.format(dateFmt)}."
        } else {
            "Today is ${now.format(dateFmt)}, and the current time is ${now.format(timeFmt)}."
        }
    }

    private fun tamilDayName(dayOfWeek: Int): String = when (dayOfWeek) {
        1 -> "திங்கட்கிழமை"
        2 -> "செவ்வாய்க்கிழமை"
        3 -> "புதன்கிழமை"
        4 -> "வியாழக்கிழமை"
        5 -> "வெள்ளிக்கிழமை"
        6 -> "சனிக்கிழமை"
        else -> "ஞாயிற்றுக்கிழமை"
    }

    private fun fetchOpenMeteoWeather(query: String): Pair<String, String>? = runCatching {
        val city = extractCityCandidate(query).ifBlank { "Chennai" }
        val geoUrl = "https://geocoding-api.open-meteo.com/v1/search".toHttpUrl().newBuilder()
            .addQueryParameter("name", city)
            .addQueryParameter("count", "1")
            .build()
        val geoBody = getUrl(geoUrl.toString()) ?: return@runCatching null
        val results = JSONObject(geoBody).optJSONArray("results") ?: return@runCatching null
        if (results.length() == 0) return@runCatching null
        val loc = results.getJSONObject(0)
        val lat = loc.getDouble("latitude")
        val lon = loc.getDouble("longitude")
        val place = listOfNotNull(
            loc.optString("name").takeIf { it.isNotBlank() },
            loc.optString("country").takeIf { it.isNotBlank() }
        ).joinToString(", ")

        val wxUrl = "https://api.open-meteo.com/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", lat.toString())
            .addQueryParameter("longitude", lon.toString())
            .addQueryParameter("current", "temperature_2m,relative_humidity_2m,wind_speed_10m")
            .build()
        val wxBody = getUrl(wxUrl.toString()) ?: return@runCatching null
        val cur = JSONObject(wxBody).optJSONObject("current") ?: return@runCatching null
        val temp = cur.optDouble("temperature_2m")
        val hum = cur.optInt("relative_humidity_2m")
        val wind = cur.optDouble("wind_speed_10m")
        "Live weather in $place: ${temp}°C, humidity ${hum}%, wind ${wind} km/h." to "open-meteo"
    }.getOrNull()

    private fun extractCityCandidate(query: String): String {
        val m = Regex("(?:in|at|for)\\s+([A-Za-z][A-Za-z\\s]{1,24})", RegexOption.IGNORE_CASE).find(query)
        return m?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun fetchDuckDuckGoInstant(query: String): Pair<String, String>? = runCatching {
        val url = "https://api.duckduckgo.com/".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("format", "json")
            .addQueryParameter("no_html", "1")
            .addQueryParameter("skip_disambig", "1")
            .build()
        val body = getUrl(url.toString()) ?: return@runCatching null
        val obj = JSONObject(body)
        val answer = obj.optString("Answer").trim()
        val abs = obj.optString("AbstractText").trim()
        val best = answer.ifBlank { abs }.ifBlank {
            val topics = obj.optJSONArray("RelatedTopics")
            if (topics != null && topics.length() > 0) {
                topics.optJSONObject(0)?.optString("Text").orEmpty().trim()
            } else {
                ""
            }
        }
        if (best.isBlank()) null else (best.take(500) to "duckduckgo-ia")
    }.getOrNull()

    private fun fetchWikipediaSummary(query: String): Pair<String, String>? = runCatching {
        val clean = query.replace(Regex("^(who is|what is|tell me about|explain)\\s+", RegexOption.IGNORE_CASE), "").trim()
        val searchUrl = "https://en.wikipedia.org/w/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "opensearch")
            .addQueryParameter("search", clean.ifBlank { query })
            .addQueryParameter("limit", "1")
            .addQueryParameter("namespace", "0")
            .addQueryParameter("format", "json")
            .build()
        val searchBody = getUrl(searchUrl.toString()) ?: return@runCatching null
        val arr = JSONArray(searchBody)
        val titles = arr.optJSONArray(1) ?: return@runCatching null
        if (titles.length() == 0) return@runCatching null
        val title = titles.getString(0)
        val encoded = URLEncoder.encode(title.replace(" ", "_"), StandardCharsets.UTF_8.name())
        val summaryJson = getUrl("https://en.wikipedia.org/api/rest_v1/page/summary/$encoded")
            ?: return@runCatching null
        val extract = JSONObject(summaryJson).optString("extract").trim()
        if (extract.isBlank()) null else ("Wikipedia ($title): ${extract.take(550)}" to "wikipedia")
    }.getOrNull()

    private fun fetchDuckDuckGoHtmlSnippets(query: String): Pair<String, String>? = runCatching {
        val url = "https://html.duckduckgo.com/html/".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .build()
        val html = getUrl(url.toString()) ?: return@runCatching null
        val matches = Regex("<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .findAll(html)
            .take(2)
            .map {
                it.groupValues[1]
                    .replace(Regex("<[^>]+>"), " ")
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
                    .replace("&#x27;", "'")
                    .replace(Regex("\\s+"), " ")
                    .trim()
            }
            .filter { it.isNotBlank() }
            .toList()
        if (matches.isEmpty()) null else (matches.joinToString(" | ").take(600) to "duckduckgo-web")
    }.getOrNull()

    private fun getUrl(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BuddyMobileAI/1.0 (Android; ESP32-S3 Robot Host)")
            .get()
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        }
    }
}

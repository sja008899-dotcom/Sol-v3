package com.example.sol.net

import com.example.sol.core.PersianText
import com.example.sol.core.ShopSort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.ln

/** Minimal HTTPS client on HttpURLConnection — no OkHttp/Retrofit for three JSON endpoints. */
object Http {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12; SM-A125F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun get(url: String, headers: Map<String, String> = emptyMap()): String = request(url, "GET", null, null, headers)

    fun postForm(url: String, form: Map<String, String>): String =
        request(url, "POST", form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" },
            "application/x-www-form-urlencoded;charset=UTF-8", emptyMap())

    private fun request(url: String, method: String, body: String?, type: String?, headers: Map<String, String>): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Accept-Language", "fa-IR,fa;q=0.9,en;q=0.5")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", type)
                outputStream.use { it.write(body.toByteArray()) }
            }
        }
        try {
            val code = c.responseCode
            check(code in 200..299) { "پاسخ سرور $code" }
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}

/** One search result card. Prices are in Toman. */
data class Offer(
    val title: String,
    val priceToman: Long?,
    val source: String,
    val detail: String,
    val url: String,
    val rating: Double? = null, // 0..5
    val ratingCount: Int? = null,
    val tag: String? = null,
)

/**
 * Product search across Torob (price comparison over hundreds of shops) and Digikala (ratings),
 * plus Divar ads. Both sites change their private APIs from time to time, so parsing walks the JSON
 * defensively instead of trusting one exact shape.
 */
object ShopSearch {
    private val ACCESSORY = Regex("(قاب|کاور|محافظ|گلس|برچسب|استیکر|بند |کیف |لوازم|قطعه|یدک|پایه|کابل|شارژر)")

    suspend fun products(query: String, sort: ShopSort, maxToman: Long?): Result<List<Offer>> = withContext(Dispatchers.IO) {
        coroutineScope {
            val torob = async { runCatching { torob(query, sort) } }
            val dk = async { runCatching { digikala(query) } }
            val a = torob.await()
            val b = dk.await()
            if (a.isFailure && b.isFailure) {
                return@coroutineScope Result.failure(a.exceptionOrNull() ?: Exception("جست‌وجو ناموفق بود"))
            }
            val all = a.getOrDefault(emptyList()) + b.getOrDefault(emptyList())
            Result.success(rank(query, all, sort, maxToman))
        }
    }

    /** Filters accessories/outliers, applies the price cap and the requested order. */
    fun rank(query: String, offers: List<Offer>, sort: ShopSort, maxToman: Long?): List<Offer> {
        val wantsAccessory = ACCESSORY.containsMatchIn(query)
        var list = offers.filter { it.priceToman != null && it.priceToman > 0 }
            .filter { wantsAccessory || !ACCESSORY.containsMatchIn(it.title) }
        // A case for "Galaxy A15" costs 2% of the phone: drop anything far below the typical price.
        val median = list.mapNotNull { it.priceToman }.sorted().let { if (it.isEmpty()) 0L else it[it.size / 2] }
        if (median > 0) list = list.filter { it.priceToman!! >= median / 4 }
        if (maxToman != null) list = list.filter { it.priceToman!! <= maxToman }
        list = when (sort) {
            ShopSort.CHEAP -> list.sortedBy { it.priceToman }
            ShopSort.QUALITY -> list.sortedByDescending { score(it, countWeight = 0.4) }
            ShopSort.POPULAR -> list.sortedByDescending { score(it, countWeight = 1.0) }
            ShopSort.RELEVANT -> interleave(list.filter { it.source == "ترب" }, list.filter { it.source != "ترب" })
        }
        return list.distinctBy { it.title.take(40) }.take(8)
    }

    /** Rating with a confidence bonus for many reviews; unrated items sink. */
    private fun score(o: Offer, countWeight: Double): Double {
        val r = o.rating ?: return -1.0
        val n = (o.ratingCount ?: 0).coerceAtLeast(0)
        if (n < 3) return r * 0.5
        return r + countWeight * ln(1.0 + n) / 3.0
    }

    private fun <T> interleave(a: List<T>, b: List<T>): List<T> = buildList {
        for (i in 0 until maxOf(a.size, b.size)) {
            a.getOrNull(i)?.let { add(it) }
            b.getOrNull(i)?.let { add(it) }
        }
    }

    private fun torob(query: String, sort: ShopSort): List<Offer> {
        val order = if (sort == ShopSort.CHEAP) "price" else "popularity"
        val json = JSONObject(
            Http.get(
                "https://api.torob.com/v4/base-product/search/?page=0&size=24&sort=$order&available=true" +
                    "&source=next_desktop&q=${Http.enc(query)}",
            ),
        )
        val results = json.optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { i ->
            val o = results.optJSONObject(i) ?: return@mapNotNull null
            val title = o.optString("name1").ifBlank { o.optString("name2") }.ifBlank { return@mapNotNull null }
            val price = o.optLong("price", 0L).takeIf { it > 0 }
            val link = o.optString("web_client_absolute_url").ifBlank { o.optString("more_info_url") }
            Offer(
                title = title,
                priceToman = price,
                source = "ترب",
                detail = o.optString("shop_text").ifBlank { "مقایسهٔ فروشگاه‌ها" },
                url = when {
                    link.startsWith("http") && "api.torob.com" !in link -> link
                    link.startsWith("/") -> "https://torob.com$link"
                    else -> "https://torob.com/search/?query=${Http.enc(query)}"
                },
            )
        }
    }

    private fun digikala(query: String): List<Offer> {
        val json = JSONObject(Http.get("https://api.digikala.com/v1/search/?q=${Http.enc(query)}&page=1"))
        val products = json.optJSONObject("data")?.optJSONArray("products") ?: return emptyList()
        return (0 until products.length()).mapNotNull { i ->
            val p = products.optJSONObject(i) ?: return@mapNotNull null
            val title = p.optString("title_fa").ifBlank { return@mapNotNull null }
            val price = p.optJSONObject("default_variant")?.optJSONObject("price")?.optLong("selling_price", 0L)
                ?.takeIf { it > 0 }?.div(10) // Rial → Toman
            val rating = p.optJSONObject("rating")
            val rate = rating?.optDouble("rate", Double.NaN)?.takeIf { !it.isNaN() && it > 0 }
                ?.let { if (it > 5.0) it / 20.0 else it } // some responses use percent
            val uri = p.optJSONObject("url")?.optString("uri").orEmpty()
            Offer(
                title = title,
                priceToman = price,
                source = "دیجی‌کالا",
                detail = rate?.let { "امتیاز ${PersianText.toPersianDigits("%.1f".format(java.util.Locale.US, it))} از ۵" } ?: "دیجی‌کالا",
                url = if (uri.startsWith("/")) "https://www.digikala.com$uri" else "https://www.digikala.com/product/dkp-${p.optLong("id")}/",
                rating = rate,
                ratingCount = rating?.optInt("count", 0),
            )
        }
    }

    // ---------------------------------------------------------------- Divar

    suspend fun divar(query: String, citySlug: String?, sort: ShopSort, maxToman: Long?): Result<List<Offer>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val city = citySlug ?: "iran"
                val body = Http.get("https://api.divar.ir/v8/web-search/$city?q=${Http.enc(query)}")
                val posts = ArrayList<Offer>()
                collectDivar(JSONObject(body), posts)
                markDeals(posts.distinctBy { it.url }, sort, maxToman)
            }
        }

    /** Finds every widget that looks like an ad (title + token) anywhere in the response. */
    private fun collectDivar(node: Any?, out: MutableList<Offer>) {
        when (node) {
            is JSONObject -> {
                val token = node.optString("token")
                val title = node.optString("title")
                if (token.isNotBlank() && title.isNotBlank() && out.size < 60) {
                    val texts = listOf("top_description_text", "middle_description_text", "bottom_description_text")
                        .map { node.optString(it) }.filter { it.isNotBlank() }
                    val priceText = texts.firstOrNull { it.contains("تومان") } ?: node.optString("middle_description_text")
                    out += Offer(
                        title = title,
                        priceToman = parseToman(priceText),
                        source = "دیوار",
                        detail = texts.filter { it != priceText }.joinToString(" • ").ifBlank { priceText },
                        url = "https://divar.ir/v/$token",
                    )
                    return
                }
                node.keys().forEach { collectDivar(node.opt(it), out) }
            }
            is JSONArray -> for (i in 0 until node.length()) collectDivar(node.opt(i), out)
        }
    }

    /** "۲۵۰٬۰۰۰٬۰۰۰ تومان" → 250000000; "توافقی" → null. */
    fun parseToman(text: String): Long? {
        val digits = PersianText.normalize(text).filter { it in '0'..'9' }
        return digits.takeIf { it.length in 4..13 }?.toLongOrNull()
    }

    /** Flags ads priced clearly under the median of comparable ads ("زیر قیمت بازار"). */
    fun markDeals(posts: List<Offer>, sort: ShopSort, maxToman: Long?): List<Offer> {
        val prices = posts.mapNotNull { it.priceToman }.sorted()
        val median = if (prices.size >= 5) prices[prices.size / 2] else 0L
        var list = posts.map { p ->
            val price = p.priceToman
            when {
                median == 0L || price == null -> p
                price < median * 0.35 -> p.copy(tag = "قیمت مشکوک؛ شاید اجاره/قسطی/قطعه")
                price <= median * 0.85 -> p.copy(tag = "زیر قیمت بازار (${PersianText.faNum(100 - price * 100 / median)}٪ ارزان‌تر)")
                else -> p
            }
        }
        if (maxToman != null) list = list.filter { it.priceToman == null || it.priceToman <= maxToman }
        if (sort == ShopSort.CHEAP) list = list.filter { it.priceToman != null && !it.tag.orEmpty().startsWith("قیمت مشکوک") }
            .sortedBy { it.priceToman }
        return list.take(10)
    }
}

/**
 * Online English → Persian translation for subtitles. Google's free endpoint first (fast, keeps
 * line breaks so one request translates many cues), MyMemory as a fallback.
 */
object Translator {
    suspend fun translateAll(lines: List<String>, onProgress: (Int) -> Unit = {}): List<String> = withContext(Dispatchers.IO) {
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            // Batch ~1500 chars; newline-separated lines come back in the same order.
            var j = i
            var chars = 0
            while (j < lines.size && (j == i || chars + lines[j].length < 1500)) {
                chars += lines[j].length + 1; j++
            }
            val batch = lines.subList(i, j)
            out += translateBatch(batch)
            i = j
            onProgress(i * 100 / lines.size)
        }
        out
    }

    private fun translateBatch(batch: List<String>): List<String> {
        runCatching {
            val res = google(batch.joinToString("\n")).split('\n').map { it.trim() }
            if (res.size == batch.size) return res
        }
        // Line count changed (rare) or batch failed: translate one by one, Google then MyMemory.
        return batch.map { line ->
            runCatching { google(line).replace('\n', ' ').trim() }
                .recoverCatching { myMemory(line) }
                .getOrElse { throw IllegalStateException("ترجمه ممکن نشد؛ اتصال اینترنت را بررسی کنید.", it) }
        }
    }

    private fun google(text: String): String {
        val body = Http.postForm(
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=fa&dt=t&ie=UTF-8&oe=UTF-8",
            mapOf("q" to text),
        )
        val parts = JSONArray(body).getJSONArray(0)
        return buildString { for (k in 0 until parts.length()) append(parts.getJSONArray(k).optString(0)) }
    }

    private fun myMemory(text: String): String {
        val json = JSONObject(Http.get("https://api.mymemory.translated.net/get?langpair=en|fa&q=${Http.enc(text.take(480))}"))
        return json.getJSONObject("responseData").getString("translatedText").also { check(it.isNotBlank()) }
    }
}

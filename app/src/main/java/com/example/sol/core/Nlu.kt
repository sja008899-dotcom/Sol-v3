package com.example.sol.core

import java.util.Calendar

/** Everything Sol can do without the language model. Anything else becomes [Chat]. */
sealed interface Command {
    data object Time : Command
    data class Date(val dayOffset: Int) : Command
    data object Battery : Command
    data object Stop : Command
    data class Timer(val seconds: Int) : Command
    data class Alarm(val hour: Int, val minute: Int) : Command
    data class Reminder(val atMillis: Long, val text: String) : Command
    data class Call(val target: String) : Command
    data class Sms(val target: String, val body: String) : Command
    data class Calc(val expression: String, val result: Double) : Command
    /** Online search: products (Torob + Digikala) or classified ads (Divar). */
    data class Shop(
        val query: String,
        val sort: ShopSort = ShopSort.RELEVANT,
        val maxToman: Long? = null,
        val divar: Boolean = false,
        val city: String? = null,
    ) : Command
    data class Chat(val text: String) : Command
}

enum class ShopSort { RELEVANT, CHEAP, QUALITY, POPULAR }

/**
 * Rule-based Persian intent parser. Small, deterministic and instant on a Cortex-A53 —
 * the LLM is only used for open-ended chat, never for "set a timer".
 */
object Nlu {
    private const val DAY_MS = 86_400_000L

    private val STOP = Regex("^(بس|بسه|بس کن|ساکت|ساکت شو|کافیه|کافی است|ولش کن|لغو|کنسل|stop)[ .!]*$")
    private val TIME_Q = Regex("(ساعت چند|چه ساعتی|ساعت رو بگو|الان ساعت)")
    private val DATE_Q = Regex("(چندمه|چندم است|چندمیه|تاریخ|چه روزی|چند شنبه|چندشنبه)")
    private val BATTERY = Regex("(باتری|شارژ گوشی|شارژ چقدر|چقدر شارژ)")
    private val TIMER_WORD = Regex("(تایمر|زمان سنج|زمانسنج)")
    private val REMIND_WORD = Regex("(یادم بنداز|یادم بیار|یادآوری کن|یاد آوری کن|یادآوری|یادآور|یادم باشه)")
    private val ALARM_WORD = Regex("(بیدارم کن|آلارم|هشدار|زنگ بیدارباش|ساعت کوک کن|کوک کن)")
    private val NOTIFY_LATER = Regex("(دیگه|بعد) (خبرم کن|صدام کن|بهم بگو)")

    private val DURATION = Regex("(\\d+)( و نیم)? ?(ثانیه|دقیقه|ساعت)|(نیم|ربع) ?(ساعت|دقیقه)")
    private val CLOCK = Regex(
        "ساعت (\\d{1,2})(?:[: ]و? ?(\\d{1,2}) ?(?:دقیقه)?)?( و نیم| و ربع| ربع کم| ربع)?" +
            " ?(صبح|ظهر|بعد از ظهر|بعدازظهر|عصر|شب|بامداد)?",
    )

    private val CALL_1 = Regex("^(?:به|با) (.+?) (?:زنگ بزن|زنگ بزنم|تماس بگیر|زنگ بگیر)")
    private val CALL_2 = Regex("^(?:زنگ بزن|تماس بگیر|تماس با|شماره بگیر)(?: به| با)? (.+)$")
    private val SMS_1 = Regex(
        "^به (.+?) (?:پیام|پیامک|اس ام اس|مسیج) (?:بده|بفرست|بزن)(?: و)?(?: بگو| که| بنویس)?[ :]*(.*)$",
    )
    private val SMS_2 = Regex("^(?:پیام|پیامک|اس ام اس) (?:بده |بفرست )?به (.+?)(?: بده| بفرست| بزن)?(?: که| بگو|:) ?(.*)$")

    private val PERCENT = Regex("(\\d+(?:\\.\\d+)?) ?درصد (?:از )?(\\d+(?:\\.\\d+)?)")
    private val OPS = linkedMapOf(
        "به علاوه" to "+", "بعلاوه" to "+", "جمع" to "+", "منهای" to "-", "منفی" to "-",
        "ضربدر" to "*", "ضرب در" to "*", "ضرب" to "*", "تقسیم بر" to "/", "تقسیم" to "/", "بخش بر" to "/",
        "×" to "*", "÷" to "/",
    )

    fun parse(raw: String, now: Calendar = Calendar.getInstance()): Command {
        val norm = PersianText.normalize(raw)
        val t = PersianText.wordsToDigits(norm.trimEnd('?', '.', '!', ' '))
        val lower = t.lowercase()

        if (STOP.matches(lower)) return Command.Stop
        parseSms(t)?.let { return it }
        parseCall(t)?.let { return it }

        if (REMIND_WORD.containsMatchIn(t)) parseReminder(t, now)?.let { return it }
        if (TIMER_WORD.containsMatchIn(t) || NOTIFY_LATER.containsMatchIn(t)) {
            durationSeconds(t)?.let { return Command.Timer(it) }
        }
        if (ALARM_WORD.containsMatchIn(t)) {
            // Alarms: "ساعت 7" means 07:00; the clock app picks today/tomorrow itself.
            parseClock(t, now, preferNextOccurrence = false)?.let { (h, m, _) -> return Command.Alarm(h, m) }
        }
        parseCalc(t)?.let { return it }
        parseShop(t)?.let { return it }

        if (TIME_Q.containsMatchIn(t) && !t.contains(Regex("\\d"))) return Command.Time
        if (DATE_Q.containsMatchIn(t)) {
            val offset = when {
                t.contains("پس فردا") -> 2
                t.contains("فردا") -> 1
                t.contains("دیروز") -> -1
                else -> 0
            }
            return Command.Date(offset)
        }
        if (BATTERY.containsMatchIn(t)) return Command.Battery
        return Command.Chat(norm)
    }

    /** Total seconds of all duration phrases: "1 ساعت و 20 دقیقه" → 4800, "نیم ساعت" → 1800. */
    fun durationSeconds(t: String): Int? {
        var total = 0
        for (m in DURATION.findAll(t)) {
            total += if (m.groupValues[1].isNotEmpty()) {
                val unit = unitSeconds(m.groupValues[3])
                m.groupValues[1].toInt() * unit + if (m.groupValues[2].isNotEmpty()) unit / 2 else 0
            } else {
                val unit = unitSeconds(m.groupValues[5])
                if (m.groupValues[4] == "نیم") unit / 2 else unit / 4
            }
        }
        return total.takeIf { it > 0 }
    }

    private fun unitSeconds(unit: String) = when (unit) {
        "ثانیه" -> 1
        "دقیقه" -> 60
        else -> 3600
    }

    /** Returns (hour24, minute, dayOffset) for the next occurrence of a spoken clock time. */
    fun parseClock(t: String, now: Calendar, preferNextOccurrence: Boolean = true): Triple<Int, Int, Int>? {
        val m = CLOCK.find(t) ?: return null
        var h = m.groupValues[1].toInt()
        var min = m.groupValues[2].toIntOrNull() ?: 0
        when (m.groupValues[3].trim()) {
            "و نیم" -> min = 30
            "و ربع" -> min = 15
            "ربع کم" -> { h -= 1; min = 45 }
        }
        if (h !in 0..24 || min !in 0..59) return null
        val part = m.groupValues[4]
        h = when (part) {
            "عصر", "بعد از ظهر", "بعدازظهر" -> if (h < 12) h + 12 else h
            "شب" -> when { h == 12 -> 0; h in 1..4 -> h; h < 12 -> h + 12; else -> h }
            "ظهر" -> if (h in 1..5) h + 12 else h
            else -> h % 24
        }
        var dayOffset = when {
            t.contains("پس فردا") -> 2
            t.contains("فردا") -> 1
            else -> 0
        }
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        if (dayOffset == 0) {
            if (preferNextOccurrence && part.isEmpty() && h in 1..11 && h * 60 + min <= nowMin && (h + 12) * 60 + min > nowMin) {
                h += 12 // "ساعت 5" said at 14:00 means 17:00, not tomorrow 05:00
            } else if (h * 60 + min <= nowMin) {
                dayOffset = 1
            }
        }
        return Triple(h, min, dayOffset)
    }

    private fun parseReminder(t: String, now: Calendar): Command.Reminder? {
        val at: Long = durationSeconds(t)?.takeIf { t.contains("دیگه") || t.contains("بعد") || t.contains("دیگر") }
            ?.let { now.timeInMillis + it * 1000L }
            ?: parseClock(t, now)?.let { (h, m, d) ->
                (now.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }.timeInMillis + d * DAY_MS
            }
            ?: return null
        val text = t.replace(REMIND_WORD, " ")
            .replace(CLOCK, " ").replace(DURATION, " ")
            .replace(Regex("(^| )(دیگه|دیگر|بعد|پس فردا|فردا|امروز|که|به من|بهم)( |$)"), " ")
            .replace(Regex("\\s+"), " ").trim()
        return Command.Reminder(at, text.ifBlank { "یادآوری" })
    }

    private fun parseCall(t: String): Command.Call? {
        val target = (CALL_1.find(t) ?: CALL_2.find(t))?.groupValues?.get(1)?.trim() ?: return null
        return target.takeIf { it.isNotBlank() }?.let { Command.Call(cleanTarget(it)) }
    }

    private fun parseSms(t: String): Command.Sms? {
        val m = SMS_1.find(t) ?: SMS_2.find(t) ?: return null
        return Command.Sms(cleanTarget(m.groupValues[1]), m.groupValues[2].trim())
    }

    private fun cleanTarget(s: String) = s.removeSuffix(" رو").removeSuffix(" را").trim()

    private fun parseCalc(t: String): Command.Calc? {
        PERCENT.find(t)?.let { m ->
            val p = m.groupValues[1].toDouble()
            val base = m.groupValues[2].toDouble()
            return Command.Calc("${fmt(p)}٪ از ${fmt(base)}", p * base / 100.0)
        }
        var expr = t
        for ((word, op) in OPS) expr = expr.replace(word, " $op ")
        val tokens = Regex("\\d+(?:\\.\\d+)?|[-+*/()]").findAll(expr).map { it.value }.toList()
        if (tokens.size < 3 || tokens.none { it in setOf("+", "-", "*", "/") }) return null
        // Reject if the sentence has other content words left (avoid "2 تا نان و 3 تا شیر" being math).
        val leftovers = expr.replace(Regex("\\d+(?:\\.\\d+)?|[-+*/()]"), " ")
            .replace(Regex("(چند میشه|چند می شود|چنده|چقدر میشه|چقدر می شود|حساب کن|بشه|میشه|مساوی|=|چند|چقدر|\\?)"), " ")
            .trim()
        if (leftovers.isNotEmpty()) return null
        val value = Calculator(tokens).evaluate() ?: return null
        return Command.Calc(tokens.joinToString(" "), value)
    }

    // ---- shopping / Divar ----
    private val SHOP_VERB = Regex(
        "(پیدا کن|پیدا کنی|پیداکن|بگرد|بگردی|جستجو کن|جست و جو کن|سرچ کن|نشونم بده|بهم نشون بده|نشان بده|" +
            "می خوام بخرم|میخوام بخرم|می خواهم بخرم|برام بخر|بخرم|چند می ارزه|قیمتش چنده|قیمت چنده|قیمتش چقدره)",
    )
    private val CHEAP = Regex("(ارزان ترین|ارزونترین|ارزون ترین|ارزانترین|کمترین قیمت|ارزون|ارزان|اقتصادی)")
    private val QUALITY = Regex("(با کیفیت ترین|باکیفیت ترین|بهترین کیفیت|با کیفیت|باکیفیت|بهترین|بهترینش)")
    private val POPULAR = Regex(
        "(بیشترین رضایت|بیشترین امتیاز|پرفروش ترین|پرفروشترین|محبوب ترین|پرطرفدار ترین|پرطرفدارترین|پر طرفدار|محبوب|پرفروش)",
    )
    private val MAX_PRICE = Regex(
        "(?:زیر|کمتر از|تا سقف|حداکثر|ارزون تر از|ارزان تر از|تا) (\\d+(?:\\.\\d+)?) ?(میلیارد|میلیون|هزار)? ?(?:تومن|تومان|تومنی|تومانی)?",
    )
    private val CITIES = mapOf(
        "تهران" to "tehran", "کرج" to "karaj", "مشهد" to "mashhad", "اصفهان" to "isfahan", "تبریز" to "tabriz",
        "شیراز" to "shiraz", "اهواز" to "ahvaz", "قم" to "qom", "کرمانشاه" to "kermanshah", "ارومیه" to "urmia",
        "رشت" to "rasht", "کرمان" to "kerman", "یزد" to "yazd", "همدان" to "hamedan", "اراک" to "arak",
        "زاهدان" to "zahedan", "قزوین" to "qazvin", "ساری" to "sari", "بندرعباس" to "bandar-abbas",
        "اردبیل" to "ardabil", "گرگان" to "gorgan", "زنجان" to "zanjan", "سنندج" to "sanandaj",
    )
    private val SHOP_FILLER = Regex(
        "(^| )(برام|برای من|واسم|واسه من|یه|یک|یک دونه|رو|را|تو|توی|در|از|سایت|اپ|آگهی|آگهی های|آگهیهای|آگهی های|" +
            "دیوار|ترب|دیجی کالا|دیجیکالا|بین|که|لطفا|لطفاً|و|با|شهر|اینترنت|اینترنتی|خرید|قیمت|بازار|هم|رو هم)(?= |$)",
    )

    fun citySlug(name: String): String? = CITIES[name]
    fun cityName(slug: String): String? = CITIES.entries.firstOrNull { it.value == slug }?.key
    val cityNames: List<String> get() = CITIES.keys.toList()

    private fun parseShop(t: String): Command.Shop? {
        val divar = t.contains("دیوار") || t.contains("آگهی") || t.contains("دست دوم")
        val sort = when {
            CHEAP.containsMatchIn(t) -> ShopSort.CHEAP
            POPULAR.containsMatchIn(t) -> ShopSort.POPULAR
            QUALITY.containsMatchIn(t) -> ShopSort.QUALITY
            else -> ShopSort.RELEVANT
        }
        val shopping = SHOP_VERB.containsMatchIn(t) || divar || t.startsWith("قیمت ") ||
            (sort != ShopSort.RELEVANT && MAX_PRICE.containsMatchIn(t))
        if (!shopping || t.contains("شماره") || t.contains("مخاطب")) return null
        val max = MAX_PRICE.find(t)?.let { m ->
            val n = m.groupValues[1].toDouble()
            val mul = when (m.groupValues[2]) {
                "میلیارد" -> 1e9; "میلیون" -> 1e6; "هزار" -> 1e3
                else -> if (n < 1000) 1e6 else 1.0 // "زیر ۵" in shopping talk means 5 million
            }
            (n * mul).toLong()
        }
        val city = if (divar) CITIES.keys.firstOrNull { Regex("(^| )$it( |$)").containsMatchIn(t) } else null
        var q = t.replace(MAX_PRICE, " ").replace(SHOP_VERB, " ")
            .replace(CHEAP, " ").replace(POPULAR, " ").replace(QUALITY, " ")
            .replace(Regex("(دست دوم)"), if (divar) " " else " دست دوم ")
        if (city != null) q = q.replace(Regex("(^| )$city( |$)"), " ")
        repeat(2) { q = q.replace(SHOP_FILLER, " ") }
        q = q.replace(Regex("[?؟!.,،]"), " ").replace(Regex("\\s+"), " ").trim().removePrefix("1 ")
        if (q.length < 2) return null
        return Command.Shop(q, sort, max, divar, city?.let { CITIES[it] })
    }

    fun fmt(d: Double): String =
        if (d == Math.floor(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString()
        else "%.4f".format(java.util.Locale.US, d).trimEnd('0').trimEnd('.')

    /** Tiny recursive-descent evaluator for + - * / and parentheses. */
    private class Calculator(private val tokens: List<String>) {
        private var pos = 0

        fun evaluate(): Double? = runCatching {
            val v = expr()
            if (pos != tokens.size || v.isNaN() || v.isInfinite()) null else v
        }.getOrNull()

        private fun expr(): Double {
            var v = term()
            while (pos < tokens.size && tokens[pos] in setOf("+", "-")) {
                v = if (tokens[pos++] == "+") v + term() else v - term()
            }
            return v
        }

        private fun term(): Double {
            var v = factor()
            while (pos < tokens.size && tokens[pos] in setOf("*", "/")) {
                v = if (tokens[pos++] == "*") v * factor() else v / factor()
            }
            return v
        }

        private fun factor(): Double {
            val tok = tokens[pos++]
            return when (tok) {
                "(" -> expr().also { pos++ }
                "-" -> -factor()
                else -> tok.toDouble()
            }
        }
    }
}

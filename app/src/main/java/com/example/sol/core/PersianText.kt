package com.example.sol.core

/** Persian text helpers: normalization, digits, and spoken-number → digit conversion. Pure Kotlin. */
object PersianText {
    private const val FA_DIGITS = "۰۱۲۳۴۵۶۷۸۹"
    private const val AR_DIGITS = "٠١٢٣٤٥٦٧٨٩"

    private val ONES = mapOf(
        "صفر" to 0, "یک" to 1, "یه" to 1, "دو" to 2, "سه" to 3, "چهار" to 4, "چار" to 4, "پنج" to 5,
        "شش" to 6, "شیش" to 6, "هفت" to 7, "هشت" to 8, "نه" to 9, "ده" to 10, "یازده" to 11,
        "دوازده" to 12, "سیزده" to 13, "چهارده" to 14, "پانزده" to 15, "پونزده" to 15, "شانزده" to 16,
        "شونزده" to 16, "هفده" to 17, "هیفده" to 17, "هجده" to 18, "هیجده" to 18, "نوزده" to 19,
        "بیست" to 20, "سی" to 30, "چهل" to 40, "پنجاه" to 50, "شصت" to 60, "هفتاد" to 70,
        "هشتاد" to 80, "نود" to 90, "صد" to 100, "یکصد" to 100, "دویست" to 200, "سیصد" to 300,
        "چهارصد" to 400, "پانصد" to 500, "پونصد" to 500, "ششصد" to 600, "هفتصد" to 700,
        "هشتصد" to 800, "نهصد" to 900,
    )
    private val MULTIPLIERS = mapOf("هزار" to 1_000L, "میلیون" to 1_000_000L, "میلیارد" to 1_000_000_000L)

    /** Unifies Arabic letters, digits, ZWNJ/spaces and strips diacritics so regexes stay simple. */
    fun normalize(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when {
                ch == 'ي' || ch == 'ى' -> sb.append('ی')
                ch == 'ك' -> sb.append('ک')
                ch == 'ة' -> sb.append('ه')
                ch in 'ً'..'ْ' || ch == 'ٰ' || ch == 'ـ' -> Unit // diacritics & tatweel
                FA_DIGITS.indexOf(ch) >= 0 -> sb.append('0' + FA_DIGITS.indexOf(ch))
                AR_DIGITS.indexOf(ch) >= 0 -> sb.append('0' + AR_DIGITS.indexOf(ch))
                ch == '‌' -> sb.append(' ') // ZWNJ → space: "می‌خوام" == "می خوام"
                ch == '؟' -> sb.append('?')
                ch == '،' -> sb.append(',')
                else -> sb.append(ch)
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    fun toPersianDigits(s: String): String = buildString(s.length) {
        for (ch in s) append(if (ch in '0'..'9') FA_DIGITS[ch - '0'] else ch)
    }

    fun faNum(n: Number): String = toPersianDigits(n.toString())

    /**
     * Converts spoken number words to digits: "بیست و پنج دقیقه" → "25 دقیقه", "دو هزار و سیصد" → "2300".
     * The ASR model outputs numbers as words, so every rule in [Nlu] works on digits only.
     */
    fun wordsToDigits(text: String): String {
        val tokens = text.split(' ')
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            if (!startsNumber(tokens, i)) {
                out += tokens[i]; i++; continue
            }
            var total = 0L
            var current = 0L
            var j = i
            while (j < tokens.size) {
                val tok = tokens[j]
                val one = ONES[tok]
                val mul = MULTIPLIERS[tok]
                when {
                    one != null -> current += one
                    tok.isNotEmpty() && tok.all { it in '0'..'9' } && j + 1 < tokens.size && tokens[j + 1] in MULTIPLIERS ->
                        current += tok.toLongOrNull() ?: break
                    mul != null -> { total += (if (current == 0L) 1L else current) * mul; current = 0L }
                    else -> break
                }
                j++
                // "بیست و پنج": keep going only if "و" is followed by another number word.
                if (j + 1 < tokens.size && tokens[j] == "و" && startsNumber(tokens, j + 1) &&
                    tokens[j + 1] !in setOf("نیم", "ربع")
                ) {
                    j++
                }
            }
            out += (total + current).toString()
            i = j
        }
        return out.joinToString(" ")
    }

    private fun isNumberWord(t: String) = t in ONES || t in MULTIPLIERS

    /** A number word, or digits followed by a multiplier ("5 میلیون"). */
    private fun startsNumber(tokens: List<String>, k: Int): Boolean {
        val t = tokens[k]
        return isNumberWord(t) ||
            (t.isNotEmpty() && t.all { it in '0'..'9' } && k + 1 < tokens.size && tokens[k + 1] in MULTIPLIERS)
    }
}

package com.example.sol.core

import java.util.Calendar

/** Gregorian ⇄ Jalali (Shamsi) conversion (jalaali algorithm) and Persian formatting. */
object Jalali {
    data class Date(val year: Int, val month: Int, val day: Int)

    val MONTHS = listOf(
        "فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور",
        "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند",
    )

    /** Index = Calendar.DAY_OF_WEEK (1 = Sunday). */
    private val WEEKDAYS = listOf("", "یکشنبه", "دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه", "جمعه", "شنبه")

    private val G_DAYS_BEFORE_MONTH = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)

    fun fromGregorian(gy: Int, gm: Int, gd: Int): Date {
        val gy2 = if (gm > 2) gy + 1 else gy
        var days = 355_666 + 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 + (gy2 + 399) / 400 +
            gd + G_DAYS_BEFORE_MONTH[gm - 1]
        var jy = -1595 + 33 * (days / 12_053)
        days %= 12_053
        jy += 4 * (days / 1461)
        days %= 1461
        if (days > 365) {
            jy += (days - 1) / 365
            days = (days - 1) % 365
        }
        val jm = if (days < 186) 1 + days / 31 else 7 + (days - 186) / 30
        val jd = 1 + if (days < 186) days % 31 else (days - 186) % 30
        return Date(jy, jm, jd)
    }

    fun of(cal: Calendar): Date =
        fromGregorian(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))

    /** "یکشنبه ۸ آذر ۱۴۰۵" */
    fun format(cal: Calendar): String {
        val d = of(cal)
        val weekday = WEEKDAYS[cal.get(Calendar.DAY_OF_WEEK)]
        return "$weekday ${PersianText.faNum(d.day)} ${MONTHS[d.month - 1]} ${PersianText.faNum(d.year)}"
    }

    /** "۱۴:۰۵" */
    fun clock(cal: Calendar): String = PersianText.toPersianDigits(
        String.format(java.util.Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)),
    )
}

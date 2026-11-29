package com.example.sol

import com.example.sol.core.Command
import com.example.sol.core.Jalali
import com.example.sol.core.Nlu
import com.example.sol.core.PersianText
import com.example.sol.voice.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class CoreTest {
    /** Sunday 29 Nov 2026, 14:00 = یکشنبه ۸ آذر ۱۴۰۵ */
    private fun now() = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 29, 14, 0, 0) }

    private fun parse(s: String) = Nlu.parse(s, now())

    @Test fun jalali() {
        assertEquals(Jalali.Date(1405, 9, 8), Jalali.fromGregorian(2026, 11, 29))
        assertEquals(Jalali.Date(1403, 1, 1), Jalali.fromGregorian(2024, 3, 20))
        assertEquals("یکشنبه ۸ آذر ۱۴۰۵", Jalali.format(now()))
    }

    @Test fun numberWords() {
        assertEquals("25 دقیقه", PersianText.wordsToDigits("بیست و پنج دقیقه"))
        assertEquals("2345 تومان", PersianText.wordsToDigits("دو هزار و سیصد و چهل و پنج تومان"))
        assertEquals("6 و نیم", PersianText.wordsToDigits("شش و نیم"))
        assertEquals("سلام دنیا", PersianText.normalize("سلام  دنيا"))
    }

    @Test fun timeDateBattery() {
        assertEquals(Command.Time, parse("ساعت چنده؟"))
        assertEquals(Command.Date(0), parse("امروز چندمه"))
        assertEquals(Command.Date(1), parse("فردا چند شنبه است"))
        assertEquals(Command.Battery, parse("باتری چقدره"))
        assertEquals(Command.Stop, parse("بس کن"))
    }

    @Test fun timers() {
        assertEquals(Command.Timer(600), parse("تایمر ده دقیقه"))
        assertEquals(Command.Timer(4800), parse("یه ساعت و بیست دقیقه دیگه خبرم کن"))
        assertEquals(Command.Timer(1800), parse("تایمر نیم ساعت"))
        assertEquals(Command.Timer(900), parse("ربع ساعت دیگه خبرم کن"))
    }

    @Test fun alarms() {
        assertEquals(Command.Alarm(6, 30), parse("ساعت شش و نیم صبح بیدارم کن"))
        assertEquals(Command.Alarm(7, 0), parse("آلارم ساعت ۷"))
        assertEquals(Command.Alarm(17, 20), parse("ساعت ۵ و ۲۰ دقیقه عصر بیدارم کن"))
    }

    @Test fun reminders() {
        val r = parse("ساعت پنج یادم بنداز دارو بخورم") as Command.Reminder
        assertEquals("دارو بخورم", r.text)
        val at = Calendar.getInstance().apply { timeInMillis = r.atMillis }
        assertEquals(17, at.get(Calendar.HOUR_OF_DAY)) // said at 14:00 → 17:00 today
        val r2 = parse("بیست دقیقه دیگه یادم بنداز که زنگ بزنم به مامان") as Command.Reminder
        assertEquals("زنگ بزنم به مامان", r2.text)
        assertEquals((now().timeInMillis + 20 * 60_000L).toDouble(), r2.atMillis.toDouble(), 2_000.0)
        val r3 = parse("فردا ساعت ۸ شب یادم بنداز قبض رو بدم") as Command.Reminder
        val at3 = Calendar.getInstance().apply { timeInMillis = r3.atMillis }
        assertEquals(20, at3.get(Calendar.HOUR_OF_DAY))
        assertEquals(30, at3.get(Calendar.DAY_OF_MONTH))
    }

    @Test fun callsAndSms() {
        assertEquals(Command.Call("علی"), parse("به علی زنگ بزن"))
        assertEquals(Command.Call("مامان"), parse("زنگ بزن به مامان"))
        assertEquals(Command.Call("09121234567"), parse("تماس با ۰۹۱۲۱۲۳۴۵۶۷"))
        assertEquals(Command.Sms("علی", "دیر میام"), parse("به علی پیام بده که دیر میام"))
        assertEquals(Command.Sms("رضا", "سلام"), parse("پیامک به رضا بفرست که سلام"))
    }

    @Test fun calculator() {
        assertEquals(200.0, (parse("بیست و پنج درصد هشتصد چند میشه") as Command.Calc).result, 1e-9)
        assertEquals(84.0, (parse("۱۲ ضربدر ۷") as Command.Calc).result, 1e-9)
        assertEquals(27.0, (parse("صد تقسیم بر چهار به علاوه دو") as Command.Calc).result, 1e-9)
        assertTrue(parse("دو تا نان و سه تا شیر بخر") is Command.Chat)
        assertTrue(parse("یه شعر بگو") is Command.Chat)
    }

    @Test fun speechText() {
        assertEquals("هزار و دویست و سی و چهار", SpeechText.words(1234))
        assertEquals("ساعت چهارده و پنج دقیقه است.", SpeechText.prepare("ساعت ۱۴:۰۵ است."))
        assertEquals("بیست و پنج درصد", SpeechText.prepare("۲۵٪"))
    }
}

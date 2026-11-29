package com.example.sol

import com.example.sol.core.Command
import com.example.sol.core.Nlu
import com.example.sol.core.ShopSort
import com.example.sol.net.Offer
import com.example.sol.net.ShopSearch
import com.example.sol.video.Cue
import com.example.sol.video.Resampler
import com.example.sol.video.Subtitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeaturesTest {
    private fun shop(s: String) = Nlu.parse(s) as Command.Shop

    @Test fun shopParsing() {
        assertEquals(Command.Shop("گوشی سامسونگ A15", ShopSort.CHEAP), shop("ارزان‌ترین گوشی سامسونگ A15 رو پیدا کن"))
        assertEquals(Command.Shop("هدفون بلوتوث", ShopSort.QUALITY, 2_000_000), shop("بهترین هدفون بلوتوث زیر دو میلیون پیدا کن"))
        assertEquals(Command.Shop("یخچال ساید بای ساید", ShopSort.CHEAP, 50_000_000), shop("ارزونترین یخچال ساید بای ساید زیر ۵۰ میلیون تومن"))
        assertEquals(Command.Shop("کفش ورزشی", ShopSort.POPULAR), shop("برام یه کفش ورزشی با بیشترین رضایت پیدا کن"))
        assertEquals(Command.Shop("پژو 206", divar = true, city = "tehran"), shop("تو دیوار پژو ۲۰۶ تهران پیدا کن"))
        assertEquals(Command.Shop("دوچرخه", divar = true), shop("دوچرخه دست دوم بگرد"))
        assertTrue(Nlu.parse("شماره علی رو پیدا کن") is Command.Chat)
        assertTrue(Nlu.parse("یه شعر بگو") is Command.Chat)
        assertEquals(Command.Timer(600), Nlu.parse("تایمر ده دقیقه")) // old commands unaffected
    }

    private fun offer(title: String, price: Long, src: String = "ترب", rating: Double? = null, n: Int? = null) =
        Offer(title, price, src, "", "https://x/$title", rating, n)

    @Test fun rankingDropsAccessoriesAndAppliesSort() {
        val list = listOf(
            offer("گوشی A15 128GB", 9_000_000), offer("قاب گوشی A15", 150_000), offer("گوشی A15 256GB", 11_000_000),
            offer("گوشی A15 کارکرده", 1_000_000), offer("گوشی A15 دیجی", 9_500_000, "دیجی‌کالا", 4.6, 900),
            offer("گوشی A15 دیجی ۲", 9_200_000, "دیجی‌کالا", 4.9, 4),
        )
        val cheap = ShopSearch.rank("گوشی A15", list, ShopSort.CHEAP, null)
        assertEquals("گوشی A15 128GB", cheap.first().title)
        assertTrue(cheap.none { it.title.startsWith("قاب") || it.priceToman!! < 2_000_000 })
        assertEquals(listOf("گوشی A15 128GB", "گوشی A15 دیجی ۲"), ShopSearch.rank("گوشی A15", list, ShopSort.CHEAP, 9_300_000).map { it.title })
        // 4.6 with 900 reviews beats 4.9 with 4 reviews
        assertEquals("گوشی A15 دیجی", ShopSearch.rank("گوشی A15", list, ShopSort.QUALITY, null).first().title)
        val cases = listOf(offer("قاب گوشی A15 سیلیکونی", 150_000), offer("قاب گوشی A15 چرمی", 250_000), offer("گوشی A15", 9_000_000))
        assertEquals(listOf("قاب گوشی A15 سیلیکونی", "قاب گوشی A15 چرمی", "گوشی A15"),
            ShopSearch.rank("قاب گوشی A15", cases, ShopSort.CHEAP, null).map { it.title })
    }

    @Test fun divarDeals() {
        assertEquals(250_000_000L, ShopSearch.parseToman("۲۵۰٬۰۰۰٬۰۰۰ تومان"))
        assertNull(ShopSearch.parseToman("توافقی"))
        val ads = listOf(500L, 520L, 480L, 510L, 400L, 100L).mapIndexed { i, p -> offer("پژو $i", p * 1_000_000, "دیوار") }
        val marked = ShopSearch.markDeals(ads, ShopSort.RELEVANT, null)
        assertTrue(marked.first { it.title == "پژو 4" }.tag!!.startsWith("زیر قیمت بازار"))
        assertTrue(marked.first { it.title == "پژو 5" }.tag!!.startsWith("قیمت مشکوک"))
        assertEquals("پژو 4", ShopSearch.markDeals(ads, ShopSort.CHEAP, null).first().title) // suspicious one excluded
    }

    @Test fun subtitles() {
        val long = "این یک جملهٔ خیلی طولانی است که باید به دو زیرنویس جدا تقسیم شود تا خواندنش روی صفحهٔ کوچک گوشی راحت باشد و جا شود"
        val cues = Subtitles.layout(listOf(Cue(0, 4_000, long), Cue(4_100, 4_500, "سلام")))
        assertEquals(3, cues.size)
        assertTrue(cues.all { it.text.length <= 80 })
        assertEquals(0L, cues[0].startMs)
        assertTrue(cues[1].endMs < cues[2].startMs) // never overlap
        assertTrue(cues[2].endMs - cues[2].startMs >= 1_200) // short line stays readable
        assertEquals(1, Subtitles.find(cues, cues[1].startMs + 10))
        assertEquals(-1, Subtitles.find(cues, 60_000))
        val srt = Subtitles.toSrt(listOf(Cue(61_500, 3_723_004, "سلام")))
        assertEquals("1\n00:01:01,500 --> 01:02:03,004\nسلام\n\n", srt)
    }

    @Test fun resamplerKeepsDuration() {
        val r = Resampler(48_000)
        var out = 0
        repeat(100) { out += r.process(FloatArray(4_800) { i -> kotlin.math.sin(i / 10f) }).size }
        assertTrue("got $out", out in 159_990..160_010) // 10 s of 48 kHz → 10 s of 16 kHz
        val r2 = Resampler(16_000)
        assertEquals(1_000, r2.process(FloatArray(1_000) { 0.5f }).size + r2.process(FloatArray(1) { 0.5f }).size)
    }
}

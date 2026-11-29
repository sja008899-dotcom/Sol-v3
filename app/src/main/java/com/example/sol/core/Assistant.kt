package com.example.sol.core

import android.Manifest
import com.example.sol.llm.Llm
import com.example.sol.models.Kind
import com.example.sol.models.ModelStore
import com.example.sol.net.Offer
import com.example.sol.net.ShopSearch
import com.example.sol.voice.Asr
import com.example.sol.voice.SpeechInput
import com.example.sol.voice.Tts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

/** One chat bubble. [confirm] shows "yes/no" buttons for a pending action. */
data class Msg(
    val id: Long,
    val fromUser: Boolean,
    val text: String,
    val confirm: String? = null,
    val offers: List<Offer> = emptyList(),
)

enum class Status(val labelFa: String) {
    IDLE(""), LISTENING("در حال شنیدن…"), TRANSCRIBING("در حال تشخیص گفتار…"),
    LOADING_MODEL("در حال آماده‌سازی مدل زبانی…"), THINKING("در حال فکر کردن…"), SPEAKING("در حال صحبت…"),
    SEARCHING("در حال جست‌وجو در اینترنت…"),
}

/** Lets the core ask the visible Activity for a runtime permission. */
fun interface PermissionGate {
    suspend fun request(permission: String): Boolean
}

/**
 * The whole assistant pipeline in one place:
 * mic → VAD → ASR → [Nlu] → phone action | LLM chat → bubble + Piper voice.
 * Engines are created lazily on first use and released when the app goes to background.
 */
class Assistant(
    private val prefs: Prefs,
    private val models: ModelStore,
    private val phone: Phone,
    private val reminders: Reminders,
    private val speechInput: SpeechInput,
    private val llm: Llm,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _messages = MutableStateFlow<List<Msg>>(emptyList())
    val messages: StateFlow<List<Msg>> = _messages
    private val _status = MutableStateFlow(Status.IDLE)
    val status: StateFlow<Status> = _status
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level

    var permissionGate: PermissionGate? = null
    private var job: Job? = null
    private var pending: (suspend () -> String)? = null
    private var asr: Pair<String, Asr>? = null
    private var tts: Pair<String, Tts>? = null
    private var nextId = 1L

    fun submitText(text: String) {
        if (text.isBlank()) return
        stop()
        job = scope.launch { handle(text.trim(), spoken = false) }
    }

    /** Mic button: start listening, or stop whatever is running. */
    fun toggleVoice() {
        if (_status.value != Status.IDLE) {
            if (_status.value == Status.LISTENING) speechInput.stop() else stop()
            return
        }
        job = scope.launch {
            if (permissionGate?.request(Manifest.permission.RECORD_AUDIO) != true) {
                say("برای صحبت با من اجازهٔ میکروفون لازم است؛ می‌توانید بنویسید.", speak = false)
                return@launch
            }
            val asrSpec = models.active(Kind.ASR) ?: run {
                say("مدل تشخیص گفتار نصب نیست. از تنظیمات «Shenava» را دانلود کنید.", speak = false)
                return@launch
            }
            _status.value = Status.LISTENING
            val audio = runCatching {
                withContext(Dispatchers.IO) { speechInput.listen(onLevel = { _level.value = it }) }
            }.getOrElse { e ->
                _status.value = Status.IDLE
                say(e.message ?: "میکروفون در دسترس نیست.", speak = false)
                return@launch
            }
            _level.value = 0f
            if (audio == null) {
                _status.value = Status.IDLE
                return@launch
            }
            _status.value = Status.TRANSCRIBING
            val text = runCatching {
                withContext(Dispatchers.Default) { asrFor(asrSpec.id).transcribe(audio) }
            }.getOrElse { e -> "".also { say("خطای تشخیص گفتار: ${e.message}", speak = false) } }
            if (text.isBlank()) {
                _status.value = Status.IDLE
                say("متوجه نشدم؛ لطفاً دوباره و کمی بلندتر بگویید.")
                return@launch
            }
            handle(text, spoken = true)
        }
    }

    /** Buttons on a confirmation bubble. */
    fun answerConfirm(yes: Boolean) {
        val action = pending ?: return
        pending = null
        clearConfirmButtons()
        job = scope.launch {
            if (yes) say(action()) else say("باشه، لغو شد.")
        }
    }

    fun stop() {
        job?.cancel()
        speechInput.stop()
        tts?.second?.stop()
        llm.stop()
        _status.value = Status.IDLE
    }

    /** Frees native memory when the UI is hidden; everything reloads lazily on next use. */
    fun releaseEngines() {
        stop()
        asr?.second?.release(); asr = null
        tts?.second?.release(); tts = null
        speechInput.release()
    }

    // ------------------------------------------------------------------------------------------

    private suspend fun handle(text: String, spoken: Boolean) {
        add(Msg(nextId++, true, text))
        pending?.let { action ->
            val yes = Regex("^(بله|آره|اره|باشه|بزن|تایید|تأیید|اوکی|حتما|بفرست)").containsMatchIn(text)
            val no = Regex("^(نه|خیر|لغو|نمی خوام|ولش)").containsMatchIn(text)
            if (yes || no) {
                pending = null
                clearConfirmButtons()
                say(if (yes) action() else "باشه، لغو شد.", speak = spoken)
                return
            }
            pending = null
            clearConfirmButtons()
        }
        val now = Calendar.getInstance()
        val reply: String = when (val cmd = Nlu.parse(text, now)) {
            Command.Stop -> { stop(); return }
            Command.Time -> "ساعت ${Jalali.clock(now)} است."
            is Command.Date -> {
                val day = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, cmd.dayOffset) }
                val which = when (cmd.dayOffset) { 0 -> "امروز"; 1 -> "فردا"; 2 -> "پس‌فردا"; else -> "دیروز" }
                "$which ${Jalali.format(day)} است."
            }
            Command.Battery -> phone.batteryPercent().let { (p, charging) ->
                "شارژ باتری ${PersianText.faNum(p)} درصد است" + if (charging) " و در حال شارژ است." else "."
            }
            is Command.Timer -> {
                val human = durationFa(cmd.seconds)
                if (phone.setTimer(cmd.seconds)) "تایمر $human گذاشته شد."
                else {
                    reminders.add(System.currentTimeMillis() + cmd.seconds * 1000L, "تایمر $human تمام شد")
                    "تایمر $human با اعلان Sol تنظیم شد."
                }
            }
            is Command.Alarm -> {
                val hm = PersianText.toPersianDigits("%02d:%02d".format(java.util.Locale.US, cmd.hour, cmd.minute))
                if (phone.setAlarm(cmd.hour, cmd.minute)) "زنگ ساعت $hm در برنامهٔ ساعت گوشی تنظیم شد."
                else "برنامهٔ ساعت گوشی پیدا نشد."
            }
            is Command.Reminder -> {
                ensureNotificationPermission()
                reminders.add(cmd.atMillis, cmd.text)
                val at = Calendar.getInstance().apply { timeInMillis = cmd.atMillis }
                val dayWord = if (at.get(Calendar.DAY_OF_YEAR) != now.get(Calendar.DAY_OF_YEAR)) "فردا " else ""
                "باشه، ${dayWord}ساعت ${Jalali.clock(at)} یادت می‌اندازم: ${cmd.text}" +
                    if (reminders.canBeExact) "" else "\n(برای زمان دقیق، «هشدار دقیق» را در تنظیمات فعال کنید.)"
            }
            is Command.Call -> {
                val question = prepareCall(cmd.target)
                say(question, speak = spoken || prefs.autoSpeak, confirm = if (pending != null) "call" else null)
                return
            }
            is Command.Sms -> prepareSms(cmd.target, cmd.body)
            is Command.Calc -> "${PersianText.toPersianDigits(cmd.expression)} می‌شود " +
                "${PersianText.toPersianDigits(Nlu.fmt(cmd.result))}."
            is Command.Shop -> { shop(cmd, spoken); return }
            is Command.Chat -> { chat(cmd.text, spoken); return }
        }
        say(reply, speak = spoken || prefs.autoSpeak)
    }

    private suspend fun chat(text: String, spoken: Boolean) {
        val spec = models.active(Kind.LLM)
        if (spec == null || !prefs.llmEnabled) {
            say(
                "این را بلد نیستم. می‌توانم ساعت و تاریخ بگویم، تایمر و زنگ و یادآور بگذارم، تماس بگیرم، " +
                    "پیامک آماده کنم، حساب کنم و کالا یا آگهی دیوار پیدا کنم." +
                    if (spec == null) " برای گفتگوی آزاد، مدل زبانی را از تنظیمات نصب کنید." else "",
                speak = spoken || prefs.autoSpeak,
            )
            return
        }
        val bubbleId = nextId++
        add(Msg(bubbleId, false, "…"))
        _status.value = if (llm.isLoaded) Status.THINKING else Status.LOADING_MODEL
        val result = llm.reply(models.llmFile(spec.id), spec.id.startsWith("qwen"), text) { partial ->
            scope.launch {
                _status.value = Status.THINKING
                update(bubbleId, partial)
            }
        }
        val answer = result.getOrElse { e -> "⚠️ ${e.message ?: "مدل زبانی پاسخ نداد."}" }
        update(bubbleId, answer)
        if (result.isSuccess && (spoken || prefs.autoSpeak)) speak(answer) else _status.value = Status.IDLE
    }

    private suspend fun shop(cmd: Command.Shop, spoken: Boolean) {
        _status.value = Status.SEARCHING
        val city = cmd.city ?: prefs.divarCity
        val result = if (cmd.divar) ShopSearch.divar(cmd.query, city, cmd.sort, cmd.maxToman)
        else ShopSearch.products(cmd.query, cmd.sort, cmd.maxToman)
        val offers = result.getOrElse { e ->
            say("جست‌وجو ممکن نشد (${e.message ?: "خطای شبکه"}). اتصال اینترنت را بررسی کنید.", speak = spoken)
            return
        }
        if (offers.isEmpty()) {
            say("برای «${cmd.query}» نتیجه‌ای${if (cmd.maxToman != null) " در این محدودهٔ قیمت" else ""} پیدا نکردم.", speak = spoken)
            return
        }
        val label = when (cmd.sort) {
            ShopSort.CHEAP -> "ارزان‌ترین"
            ShopSort.QUALITY -> "باکیفیت‌ترین (بر اساس امتیاز خریداران)"
            ShopSort.POPULAR -> "بیشترین رضایت خریداران"
            ShopSort.RELEVANT -> "نتایج"
        }
        val where = if (cmd.divar) "دیوار" + (city?.let { " (${Nlu.cityName(it) ?: it})" } ?: "") else "ترب و دیجی‌کالا"
        val header = "$label برای «${cmd.query}» در $where:"
        add(Msg(nextId++, false, header, offers = offers))
        // Speak only the top three, short: name + price.
        val top = offers.take(3).mapIndexed { i, o ->
            val price = o.priceToman?.let { "${tomanWords(it)} تومان" } ?: "قیمت توافقی"
            "${i + 1}. ${o.title.take(60)}، $price" + (o.tag?.takeIf { it.startsWith("زیر") }?.let { "، زیر قیمت بازار" } ?: "")
        }
        if (spoken || prefs.autoSpeak) speak("$label: " + top.joinToString(". ")) else _status.value = Status.IDLE
    }

    /** 12500000 → "۱۲ میلیون و ۵۰۰ هزار" (kept short for speech). */
    private fun tomanWords(t: Long): String = when {
        t >= 1_000_000_000 -> "${PersianText.faNum(t / 1_000_000_000)} میلیارد" +
            (t % 1_000_000_000 / 1_000_000).let { if (it > 0) " و ${PersianText.faNum(it)} میلیون" else "" }
        t >= 1_000_000 -> "${PersianText.faNum(t / 1_000_000)} میلیون" +
            (t % 1_000_000 / 1_000).let { if (it > 0) " و ${PersianText.faNum(it)} هزار" else "" }
        else -> PersianText.faNum(t)
    }

    private suspend fun prepareCall(target: String): String {
        val contact = resolve(target) ?: return "«$target» را در مخاطبین پیدا نکردم."
        pending = {
            val direct = permissionGate?.request(Manifest.permission.CALL_PHONE) == true
            if (phone.call(contact.number, direct)) "در حال تماس با ${contact.name}…" else "تماس ممکن نشد."
        }
        return "با ${contact.name} (${PersianText.toPersianDigits(contact.number)}) تماس بگیرم؟"
    }

    private suspend fun prepareSms(target: String, body: String): String {
        val contact = resolve(target) ?: return "«$target» را در مخاطبین پیدا نکردم."
        return if (phone.sms(contact.number, body)) "پیامک برای ${contact.name} آماده شد؛ دکمهٔ ارسال را بزنید."
        else "برنامهٔ پیامک پیدا نشد."
    }

    private suspend fun resolve(target: String): Phone.Contact? {
        val digits = target.filter { it.isDigit() || it == '+' }
        if (digits.length >= 3 && digits.length >= target.count { !it.isWhitespace() } - 1) {
            return Phone.Contact(digits, digits)
        }
        if (permissionGate?.request(Manifest.permission.READ_CONTACTS) != true) return null
        return withContext(Dispatchers.IO) { phone.findContact(target) }
    }

    private suspend fun ensureNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33) permissionGate?.request(Manifest.permission.POST_NOTIFICATIONS)
    }

    private suspend fun say(text: String, speak: Boolean = prefs.autoSpeak, confirm: String? = null) {
        if (text.isEmpty()) {
            _status.value = Status.IDLE
            return
        }
        add(Msg(nextId++, false, text, confirm))
        if (speak) speak(text) else _status.value = Status.IDLE
    }

    private suspend fun speak(text: String) {
        val spec = models.active(Kind.TTS) ?: run { _status.value = Status.IDLE; return }
        _status.value = Status.SPEAKING
        runCatching {
            withContext(Dispatchers.IO) { ttsFor(spec.id)?.speak(text, prefs.speechSpeed) }
        }
        _status.value = Status.IDLE
    }

    private fun asrFor(id: String): Asr = asr?.takeIf { it.first == id }?.second ?: run {
        asr?.second?.release()
        val (model, tokens) = models.asrFiles(id)
        Asr(model, tokens).also { asr = id to it }
    }

    private fun ttsFor(id: String): Tts? = tts?.takeIf { it.first == id }?.second ?: run {
        tts?.second?.release()
        val (model, tokens, data) = models.ttsFiles(id) ?: return null
        Tts(model, tokens, data).also { tts = id to it }
    }

    private fun add(m: Msg) {
        _messages.value = (_messages.value + m).takeLast(MAX_MESSAGES)
    }

    private fun update(id: Long, text: String) {
        _messages.value = _messages.value.map { if (it.id == id) it.copy(text = text) else it }
    }

    private fun clearConfirmButtons() {
        _messages.value = _messages.value.map { if (it.confirm != null) it.copy(confirm = null) else it }
    }

    private fun durationFa(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return listOfNotNull(
            h.takeIf { it > 0 }?.let { "${PersianText.faNum(it)} ساعت" },
            m.takeIf { it > 0 }?.let { "${PersianText.faNum(it)} دقیقه" },
            s.takeIf { it > 0 }?.let { "${PersianText.faNum(it)} ثانیه" },
        ).joinToString(" و ")
    }

    private companion object {
        const val MAX_MESSAGES = 80
    }
}

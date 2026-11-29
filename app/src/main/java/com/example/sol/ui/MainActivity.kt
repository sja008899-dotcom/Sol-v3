package com.example.sol.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.example.R
import com.example.sol.SolApp
import com.example.sol.core.Jalali
import com.example.sol.core.Msg
import com.example.sol.core.PermissionGate
import com.example.sol.core.PersianText
import com.example.sol.core.Status
import com.example.sol.models.Kind
import com.example.sol.models.ModelSpec
import com.example.sol.models.ModelState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Single Activity, plain Android Views built in code: no Compose/AppCompat/Fragments.
 * Cold start and scrolling stay smooth on the Cortex-A53, and the APK stays small.
 */
class MainActivity : Activity(), PermissionGate {
    private val graph by lazy { (application as SolApp).graph }
    private val scope = MainScope()
    private val font by lazy { runCatching { resources.getFont(R.font.vazirmatn) }.getOrDefault(Typeface.DEFAULT) }

    private lateinit var root: FrameLayout
    private lateinit var chatPage: View
    private lateinit var settingsPage: ScrollView
    private lateinit var messageList: LinearLayout
    private lateinit var messageScroll: ScrollView
    private lateinit var statusText: TextView
    private lateinit var levelBar: View
    private lateinit var micButton: TextView
    private lateinit var input: EditText
    private val bubbles = HashMap<Long, Pair<View, TextView>>()

    private var permissionWaiter: CompletableDeferred<Boolean>? = null
    private var importTarget: ModelSpec? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        root = FrameLayout(this)
        chatPage = buildChat()
        settingsPage = ScrollView(this).apply { visibility = View.GONE }
        root.addView(chatPage)
        root.addView(settingsPage)
        setContentView(root)
        graph.assistant.permissionGate = this

        scope.launch { graph.assistant.messages.collect { renderMessages(it) } }
        scope.launch {
            graph.assistant.status.combine(graph.assistant.level) { s, l -> s to l }.collect { (s, l) -> renderStatus(s, l) }
        }
        scope.launch { graph.models.states.collect { if (settingsPage.visibility == View.VISIBLE) buildSettings() } }
        if (graph.assistant.messages.value.isEmpty()) showWelcome()
        handleLaunch(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunch(intent)
    }

    /** Opened as the assistant (long-press home / headset button): start listening right away. */
    private fun handleLaunch(intent: Intent?) {
        if (intent?.action == Intent.ACTION_ASSIST || intent?.action == Intent.ACTION_VOICE_COMMAND) {
            if (graph.assistant.status.value == Status.IDLE) graph.assistant.toggleVoice()
        }
    }

    override fun onDestroy() {
        if (graph.assistant.permissionGate === this) graph.assistant.permissionGate = null
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Platform back handling; Sol has no AndroidX")
    override fun onBackPressed() {
        if (settingsPage.visibility == View.VISIBLE) showSettings(false) else super.onBackPressed()
    }

    // ---------------------------------------------------------------- chat page

    private fun buildChat(): View = vertical {
        setBackgroundColor(MIDNIGHT)
        addView(horizontal {
            setPadding(dp(16), dp(14), dp(16), dp(8))
            gravity = Gravity.CENTER_VERTICAL
            addView(vertical {
                addView(text("S O L", 26f, CYAN, bold = true))
                addView(text("${Jalali.format(Calendar.getInstance())} • کاملاً آفلاین", 13f, MUTED))
            }, LinearLayout.LayoutParams(0, wrap(), 1f))
            addView(pill("⚙ تنظیمات", SURFACE) { showSettings(true) })
        })
        addView(horizontal {
            setPadding(dp(16), 0, dp(16), dp(4))
            gravity = Gravity.CENTER_VERTICAL
            statusText = text("", 13f, AMBER)
            addView(statusText, LinearLayout.LayoutParams(0, wrap(), 1f))
            levelBar = View(context).apply { background = rounded(CYAN, dp(3)) }
            addView(levelBar, LinearLayout.LayoutParams(0, dp(6)))
        })
        messageList = vertical { setPadding(dp(12), dp(4), dp(12), dp(8)) }
        messageScroll = ScrollView(context).apply { addView(messageList); isFillViewport = true }
        addView(messageScroll, LinearLayout.LayoutParams(match(), 0, 1f))

        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(horizontal {
                setPadding(dp(8), dp(4), dp(8), dp(4))
                for (q in listOf("ساعت چنده؟", "امروز چندمه؟", "تایمر ۱۰ دقیقه", "۲۵ درصد ۸۰۰ چند میشه؟", "باتری چقدره؟")) {
                    addView(pill(q, SURFACE) { graph.assistant.submitText(q) })
                }
            })
        })

        addView(horizontal {
            setPadding(dp(10), dp(6), dp(10), dp(12))
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE)
            input = EditText(context).apply {
                hint = "بنویسید یا میکروفون را بزنید…"
                setHintTextColor(MUTED)
                setTextColor(TEXT)
                typeface = font
                textSize = 15f
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_ACTION_SEND
                background = rounded(MIDNIGHT, dp(22))
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setOnEditorActionListener { _, _, _ -> send(); true }
            }
            addView(input, LinearLayout.LayoutParams(0, wrap(), 1f))
            addView(pill("ارسال", CYAN, MIDNIGHT) { send() }, LinearLayout.LayoutParams(wrap(), wrap()).apply { marginStart = dp(6) })
            micButton = text("🎙", 26f, MIDNIGHT).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(GREEN) }
                setOnClickListener { graph.assistant.toggleVoice() }
                contentDescription = "صحبت با Sol"
            }
            addView(micButton, LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginStart = dp(8) })
        })
    }

    private fun send() {
        val t = input.text.toString()
        if (t.isNotBlank()) {
            input.setText("")
            graph.assistant.submitText(t)
        }
    }

    private fun showWelcome() {
        val ready = Kind.entries.filter { graph.models.active(it) == null }
        val hint = if (ready.isEmpty()) "" else
            "\nبرای کامل شدن، از «تنظیمات» این‌ها را نصب کنید: " + ready.joinToString("، ") { it.titleFa }
        addStaticBubble("سلام! من Sol هستم. بگویید «ساعت چنده؟»، «تایمر ۵ دقیقه»، «به علی زنگ بزن» یا هر سؤالی.$hint")
    }

    private fun addStaticBubble(text: String) {
        messageList.addView(bubble(text, fromUser = false).first)
    }

    private fun renderMessages(list: List<Msg>) {
        val ids = list.map { it.id }.toSet()
        bubbles.keys.filter { it !in ids }.forEach { id -> bubbles.remove(id)?.first?.let { messageList.removeView(it) } }
        for (m in list) {
            val existing = bubbles[m.id]
            if (existing == null) {
                val b = bubble(m.text, m.fromUser, m.confirm != null)
                bubbles[m.id] = b
                messageList.addView(b.first)
            } else {
                if (existing.second.text.toString() != m.text) existing.second.text = m.text
                if (m.confirm == null) existing.first.findViewWithTag<View>("confirm")?.visibility = View.GONE
            }
        }
        messageScroll.post { messageScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(text: String, fromUser: Boolean, confirm: Boolean = false): Pair<View, TextView> {
        val body = text(text, 15.5f, if (fromUser) MIDNIGHT else TEXT).apply { setLineSpacing(0f, 1.25f) }
        val box = vertical {
            background = rounded(if (fromUser) CYAN else SURFACE, dp(16))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addView(body)
            if (confirm) addView(horizontal {
                tag = "confirm"
                setPadding(0, dp(8), 0, 0)
                addView(pill("بله", GREEN, MIDNIGHT) { graph.assistant.answerConfirm(true) })
                addView(pill("لغو", MIDNIGHT) { graph.assistant.answerConfirm(false) })
            })
        }
        val row = FrameLayout(this).apply {
            setPadding(0, dp(4), 0, dp(4))
            // RTL: the user's own messages sit on the right like in Persian messengers.
            addView(box, FrameLayout.LayoutParams(wrap(), wrap()).apply {
                gravity = if (fromUser) Gravity.RIGHT else Gravity.LEFT
                if (fromUser) leftMargin = dp(48) else rightMargin = dp(48)
            })
        }
        return row to body
    }

    private fun renderStatus(s: Status, level: Float) {
        statusText.text = s.labelFa
        val busy = s != Status.IDLE
        micButton.text = if (busy) "■" else "🎙"
        (micButton.background as GradientDrawable).setColor(
            when (s) { Status.LISTENING -> AMBER; Status.IDLE -> GREEN; else -> CYAN },
        )
        levelBar.layoutParams = levelBar.layoutParams.apply {
            width = if (s == Status.LISTENING) dp(8) + (level * 600).toInt().coerceAtMost(dp(110)) else 0
        }
        levelBar.requestLayout()
    }

    // ---------------------------------------------------------------- settings page

    private fun showSettings(show: Boolean) {
        if (show) buildSettings()
        settingsPage.visibility = if (show) View.VISIBLE else View.GONE
        chatPage.visibility = if (show) View.GONE else View.VISIBLE
    }

    private fun buildSettings() {
        val prefs = graph.prefs
        val states = graph.models.states.value
        val y = settingsPage.scrollY
        settingsPage.removeAllViews()
        settingsPage.setBackgroundColor(MIDNIGHT)
        settingsPage.addView(vertical {
            setPadding(dp(16), dp(14), dp(16), dp(32))
            addView(horizontal {
                gravity = Gravity.CENTER_VERTICAL
                addView(text("تنظیمات", 22f, CYAN, bold = true), LinearLayout.LayoutParams(0, wrap(), 1f))
                addView(pill("بازگشت", SURFACE) { showSettings(false) })
            })
            addView(text(ramInfo(), 13f, MUTED).apply { setPadding(0, dp(6), 0, dp(6)) })

            for (kind in Kind.entries) {
                addView(section(kind.titleFa))
                for (spec in graph.models.catalog.filter { it.kind == kind }) addView(modelCard(spec, states[spec.id]))
            }

            addView(section("گفتار و پاسخ"))
            addView(switchRow("پاسخ صوتی خودکار", prefs.autoSpeak) { prefs.autoSpeak = it })
            addView(switchRow("گفتگوی آزاد با مدل زبانی", prefs.llmEnabled) { prefs.llmEnabled = it })
            addView(text("سرعت گفتار: ${PersianText.faNum((prefs.speechSpeed * 100).toInt())}٪", 14f, TEXT))
            addView(SeekBar(context).apply {
                max = 80
                progress = ((prefs.speechSpeed - 0.7f) * 100).toInt()
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                        if (fromUser) prefs.speechSpeed = 0.7f + p / 100f
                    }
                    override fun onStartTrackingTouch(sb: SeekBar) = Unit
                    override fun onStopTrackingTouch(sb: SeekBar) = buildSettings()
                })
            })
            addView(pill("تست صدای Sol", SURFACE) {
                showSettings(false); graph.assistant.submitText("ساعت چنده؟")
            })

            addView(section("سیستم"))
            if (!graph.reminders.canBeExact && Build.VERSION.SDK_INT >= 31) {
                addView(pill("فعال‌سازی هشدار دقیق برای یادآورها", SURFACE) {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                })
            }
            addView(pill("پاک‌سازی فایل‌های نسخهٔ قبل (Vosk، حافظه، مدل‌های قدیمی)", SURFACE) {
                val freed = graph.models.cleanupLegacy() / (1024 * 1024)
                toast("${PersianText.faNum(freed)} مگابایت آزاد شد")
            })
            addView(text("Sol ${com.example.BuildConfig.VERSION_NAME} • همهٔ پردازش‌ها روی گوشی انجام می‌شود.", 12f, MUTED).apply {
                setPadding(0, dp(16), 0, 0)
            })
        })
        settingsPage.post { settingsPage.scrollTo(0, y) }
    }

    private fun modelCard(spec: ModelSpec, state: ModelState?): View = vertical {
        background = rounded(SURFACE, dp(14))
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(match(), wrap()).apply { bottomMargin = dp(10) }
        val active = graph.models.active(spec.kind)?.id == spec.id
        addView(text(spec.titleFa + if (active) "  ✓ فعال" else "", 15f, if (active) GREEN else TEXT, bold = true))
        addView(text("${spec.noteFa} • ${PersianText.faNum(spec.sizeMb)} مگابایت", 12.5f, MUTED))
        val stateText = when (state) {
            is ModelState.Downloading -> "در حال دریافت… ${PersianText.faNum(state.percent)}٪"
            is ModelState.Failed -> "خطا: ${state.messageFa}"
            ModelState.Installed -> "نصب شده"
            else -> "نصب نشده"
        }
        addView(text(stateText, 13f, if (state is ModelState.Failed) RED else AMBER))
        addView(horizontal {
            setPadding(0, dp(6), 0, 0)
            when (state) {
                is ModelState.Downloading -> addView(pill("لغو", MIDNIGHT) { graph.models.cancel(spec.id) })
                ModelState.Installed -> {
                    if (!active) addView(pill("استفاده", CYAN, MIDNIGHT) { graph.models.select(spec); buildSettings() })
                    addView(pill("حذف", MIDNIGHT) { graph.models.delete(spec.id) })
                }
                else -> {
                    if (!spec.manualOnly) addView(pill("دانلود", CYAN, MIDNIGHT) {
                        scope.launch { graph.models.download(spec) }
                    })
                    addView(pill("انتخاب فایل", MIDNIGHT) { pickFiles(spec) })
                }
            }
        })
    }

    private fun pickFiles(spec: ModelSpec) {
        importTarget = spec
        val hint = when (spec.kind) {
            Kind.ASR -> "هر دو فایل model.onnx و tokens.txt را با هم انتخاب کنید"
            Kind.TTS -> "فایل .tar.bz2 صدا را انتخاب کنید"
            Kind.LLM -> "فایل .litertlm را انتخاب کنید"
        }
        toast(hint)
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
            REQ_IMPORT,
        )
    }

    @Deprecated("Platform API; no AndroidX Activity Result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val spec = importTarget ?: return
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || data == null) return
        val uris = buildList {
            data.clipData?.let { c -> for (i in 0 until c.itemCount) add(c.getItemAt(i).uri) }
            if (isEmpty()) data.data?.let { add(it) }
        }
        scope.launch {
            graph.models.import(spec, uris).onFailure { toast(it.message ?: "خطا") }
        }
    }

    private fun ramInfo(): String {
        val mi = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        val gb = { b: Long -> PersianText.toPersianDigits("%.1f".format(java.util.Locale.US, b / 1_073_741_824.0)) }
        return "RAM گوشی: ${gb(mi.totalMem)} گیگ • آزاد: ${gb(mi.availMem)} گیگ"
    }

    // ---------------------------------------------------------------- permissions

    override suspend fun request(permission: String): Boolean {
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return true
        val waiter = CompletableDeferred<Boolean>()
        permissionWaiter?.complete(false)
        permissionWaiter = waiter
        requestPermissions(arrayOf(permission), REQ_PERMISSION)
        return waiter.await()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_PERMISSION) {
            permissionWaiter?.complete(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            permissionWaiter = null
        }
    }

    // ---------------------------------------------------------------- tiny view DSL

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun wrap() = ViewGroup.LayoutParams.WRAP_CONTENT
    private fun match() = ViewGroup.LayoutParams.MATCH_PARENT

    private fun vertical(block: LinearLayout.() -> Unit) =
        LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; block() }

    private fun horizontal(block: LinearLayout.() -> Unit) =
        LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; block() }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        typeface = if (bold) Typeface.create(font, Typeface.BOLD) else font
    }

    private fun pill(label: String, bg: Int, fg: Int = TEXT, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13.5f
        typeface = font
        setTextColor(fg)
        background = rounded(bg, dp(18)).apply { if (bg == MIDNIGHT || bg == SURFACE) setStroke(dp(1), BORDER) }
        minHeight = dp(40); minimumHeight = dp(40)
        setPadding(dp(14), 0, dp(14), 0)
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(wrap(), wrap()).apply { marginEnd = dp(6); bottomMargin = dp(4) }
        setOnClickListener { onClick() }
    }

    private fun section(title: String) = text(title, 17f, CYAN, bold = true).apply { setPadding(0, dp(18), 0, dp(8)) }

    private fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 15f
        typeface = font
        setTextColor(TEXT)
        isChecked = checked
        setPadding(0, dp(6), 0, dp(6))
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius.toFloat()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQ_PERMISSION = 1
        const val REQ_IMPORT = 2
        val MIDNIGHT = Color.parseColor("#051226")
        val SURFACE = Color.parseColor("#0F2347")
        val BORDER = Color.parseColor("#2A4475")
        val CYAN = Color.parseColor("#65E4FF")
        val AMBER = Color.parseColor("#FFB84D")
        val GREEN = Color.parseColor("#3DDC97")
        val RED = Color.parseColor("#FF7A7A")
        val TEXT = Color.parseColor("#E8F1FF")
        val MUTED = Color.parseColor("#8FA3C0")
    }
}

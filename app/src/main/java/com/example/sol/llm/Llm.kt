package com.example.sol.llm

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * On-device chat with LiteRT-LM, CPU only.
 * The Galaxy A12's PowerVR GE8320 has no usable OpenCL path for LiteRT, which is why a GPU backend hangs
 * on "در حال بارگذاری… GPU". CPU is predictable; we bound every blocking step with a timeout and
 * free the ~0.6–1 GB of RAM after a few idle minutes.
 */
class Llm(private val cacheDir: File) {
    private val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "sol-llm") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var loadedPath: String? = null
    private var turns = 0
    private var idleJob: Job? = null
    @Volatile private var activeConversation: Conversation? = null

    val isLoaded get() = engine != null

    suspend fun reply(model: File, isQwen: Boolean, userText: String, onPartial: (String) -> Unit): Result<String> =
        withContext(dispatcher) {
            idleJob?.cancel()
            mutex.withLock {
                runCatching {
                    val conv = ensureConversation(model)
                    activeConversation = conv
                    val prompt = if (isQwen) "/no_think\n$userText" else userText
                    val sb = StringBuilder()
                    val finished = withTimeoutOrNull(REPLY_TIMEOUT_MS) {
                        try {
                            conv.sendMessageAsync(prompt).collect { chunk ->
                                sb.append(chunk.toString())
                                val clean = clean(sb.toString(), streaming = true)
                                if (clean.isNotEmpty()) onPartial(clean)
                                if (clean.length > MAX_REPLY_CHARS) conv.cancelProcess()
                            }
                        } catch (e: Exception) {
                            // cancelProcess() (length cap / user stop) ends the flow with an error: keep the text.
                            if (sb.isEmpty()) throw e
                        }
                        true
                    }
                    if (finished == null) runCatching { conv.cancelProcess() }
                    turns++
                    clean(sb.toString(), streaming = false).ifBlank { error("مدل پاسخی تولید نکرد") }
                }.also {
                    activeConversation = null
                    if (it.isFailure) resetConversation()
                }
            }.also { scheduleIdleUnload() }
        }

    fun stop() {
        runCatching { activeConversation?.cancelProcess() }
    }

    suspend fun unload() = withContext(dispatcher) { mutex.withLock { releaseLocked() } }

    private fun ensureConversation(model: File): Conversation {
        if (loadedPath != model.absolutePath) {
            releaseLocked()
            engine = initWithTimeout(EngineConfig(modelPath = model.absolutePath, backend = Backend.CPU(), cacheDir = cacheDir.path))
            loadedPath = model.absolutePath
        }
        // Short context = less RAM and faster prefill on a slow CPU: start fresh every few turns.
        if (turns >= MAX_TURNS) resetConversation()
        return conversation ?: engine!!.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(SYSTEM_PROMPT),
                samplerConfig = SamplerConfig(topK = 20, topP = 0.85, temperature = 0.5),
            ),
        ).also { conversation = it; turns = 0 }
    }

    /** Engine.initialize() is a blocking native call with no timeout; never let it freeze the app. */
    private fun initWithTimeout(cfg: EngineConfig): Engine {
        val task = FutureTask(Callable { Engine(cfg).also { it.initialize() } })
        Thread(task, "sol-llm-init").apply { isDaemon = true; start() }
        return try {
            task.get(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            Thread({ runCatching { task.get()?.close() } }, "sol-llm-reaper").apply { isDaemon = true; start() }
            error("بارگذاری مدل بیش از ${INIT_TIMEOUT_MS / 1000} ثانیه طول کشید؛ برنامه‌های دیگر را ببندید یا مدل سبک‌تر بگیرید.")
        } catch (e: ExecutionException) {
            throw IllegalStateException("فایل مدل باز نشد: ${e.cause?.message ?: "حافظه کافی نیست"}", e.cause)
        }
    }

    private fun resetConversation() {
        runCatching { conversation?.close() }
        conversation = null
        turns = 0
    }

    private fun releaseLocked() {
        resetConversation()
        runCatching { engine?.close() }
        engine = null
        loadedPath = null
    }

    private fun scheduleIdleUnload() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_UNLOAD_MS)
            mutex.withLock { releaseLocked() }
        }
    }

    companion object {
        private const val INIT_TIMEOUT_MS = 90_000L
        private const val REPLY_TIMEOUT_MS = 90_000L
        private const val IDLE_UNLOAD_MS = 3 * 60_000L
        private const val MAX_TURNS = 4
        private const val MAX_REPLY_CHARS = 700

        private const val SYSTEM_PROMPT =
            "تو «سول» هستی، دستیار صوتی فارسی‌زبان روی گوشی کاربر. همیشه به فارسی روان، مؤدب و کوتاه " +
                "(حداکثر سه جمله) جواب بده. از فهرست، علامت‌های قالب‌بندی و ایموجی استفاده نکن چون جوابت " +
                "با صدا خوانده می‌شود. اگر چیزی را نمی‌دانی صادقانه بگو نمی‌دانم و چیزی از خودت نساز."

        private val THINK = Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)

        fun clean(raw: String, streaming: Boolean): String {
            var s = THINK.replace(raw, "")
            val open = s.indexOf("<think>")
            if (open >= 0) s = if (streaming) s.substring(0, open) else s.replace("<think>", "")
            return s.replace("</think>", "").removePrefix("/no_think").trim()
        }
    }
}

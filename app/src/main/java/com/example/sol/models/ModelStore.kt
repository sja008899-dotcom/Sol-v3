package com.example.sol.models

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.sol.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

enum class Kind(val key: String, val titleFa: String) {
    ASR("asr", "تشخیص گفتار"),
    TTS("tts", "صدای Sol"),
    LLM("llm", "مدل زبانی"),
    EN_ASR("en_asr", "گفتار انگلیسی (ترجمهٔ ویدئو)"),
}

data class ModelSpec(
    val id: String,
    val kind: Kind,
    val titleFa: String,
    val noteFa: String,
    val sizeMb: Int,
    /** (url, local file name). A single ".tar.bz2" entry is extracted instead of saved. */
    val files: List<Pair<String, String>>,
    /** Gated on Hugging Face (login + license): only manual import is offered. */
    val manualOnly: Boolean = false,
)

sealed interface ModelState {
    data object Missing : ModelState
    data class Downloading(val percent: Int) : ModelState
    data object Installed : ModelState
    data class Failed(val messageFa: String) : ModelState
}

/** Catalog, downloader (resumable), archive extraction and manual import for every model Sol uses. */
class ModelStore(private val context: Context, private val prefs: Prefs) {

    val catalog = listOf(
        ModelSpec(
            "shenava-rizeh", Kind.ASR, "Shenava Rizeh (پیشنهادی)",
            "FastConformer فارسی، دقیق‌تر از Vosk؛ حدود ۱۵۰ مگ RAM.", 117,
            listOf(
                "$HF/Reza2kn/Shenava-Rizeh-v1.0-sherpa-onnx/resolve/main/model.onnx" to "model.onnx",
                "$HF/Reza2kn/Shenava-Rizeh-v1.0-sherpa-onnx/resolve/main/tokens.txt" to "tokens.txt",
            ),
        ),
        ModelSpec(
            "shenava-pizeh", Kind.ASR, "Shenava Pizeh (خیلی سبک)",
            "۶٫۹ میلیون پارامتر؛ برای کمبود حافظه، دقت کمتر.", 33,
            listOf(
                "$HF/Reza2kn/Shenava-Rizeh-Pizeh-v1.0-sherpa-onnx/resolve/main/model.onnx" to "model.onnx",
                "$HF/Reza2kn/Shenava-Rizeh-Pizeh-v1.0-sherpa-onnx/resolve/main/tokens.txt" to "tokens.txt",
            ),
        ),
        ModelSpec(
            "piper-amir", Kind.TTS, "Piper فارسی – امیر (پیشنهادی)",
            "صدای طبیعی، ۲۲ کیلوهرتز.", 67,
            listOf("$GH_TTS/vits-piper-fa_IR-amir-medium.tar.bz2" to "archive.tar.bz2"),
        ),
        ModelSpec(
            "piper-gyro", Kind.TTS, "Piper فارسی – ژیرو",
            "صدای دوم برای انتخاب سلیقه‌ای.", 67,
            listOf("$GH_TTS/vits-piper-fa_IR-gyro-medium.tar.bz2" to "archive.tar.bz2"),
        ),
        ModelSpec(
            "qwen3-0.6b", Kind.LLM, "Qwen3 0.6B INT4 (پیشنهادی)",
            "سبک‌ترین مدل گفتگو؛ حدود ۶۰۰ مگ RAM؛ فارسی متوسط.", 344,
            listOf("$HF/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm" to LLM_FILE),
        ),
        ModelSpec(
            "gemma3-1b", Kind.LLM, "Gemma 3 1B INT4",
            "فارسی بهتر، کندتر؛ حدود ۱ گیگ RAM. دانلود نیاز به ورود و پذیرش مجوز در Hugging Face دارد؛ " +
                "فایل gemma3-1b-it-int4.litertlm را دانلود و با «انتخاب فایل» وارد کنید.", 529,
            listOf("$HF/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.litertlm" to LLM_FILE),
            manualOnly = true,
        ),
        ModelSpec(
            "moonshine-base-en", Kind.EN_ASR, "Moonshine Base انگلیسی (پیشنهادی)",
            "برای زیرنویس ویدئو؛ دقیق؛ حدود ۲۵۰ مگ RAM هنگام پردازش.", 135,
            listOf("$GH_ASR/sherpa-onnx-moonshine-base-en-quantized-2026-02-27.tar.bz2" to "archive.tar.bz2"),
        ),
        ModelSpec(
            "moonshine-tiny-en", Kind.EN_ASR, "Moonshine Tiny انگلیسی (سریع)",
            "سه برابر سریع‌تر، دقت کمتر برای صدای شلوغ.", 43,
            listOf("$GH_ASR/sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27.tar.bz2" to "archive.tar.bz2"),
        ),
    )

    private val _states = MutableStateFlow(catalog.associate { it.id to stateOnDisk(it) })
    val states: StateFlow<Map<String, ModelState>> = _states
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    fun spec(id: String) = catalog.first { it.id == id }
    fun dir(id: String) = File(context.filesDir, "models/$id")
    fun isInstalled(id: String) = File(dir(id), DONE_MARKER).exists()

    /** The installed model the user selected for [kind], or the first installed one. */
    fun active(kind: Kind): ModelSpec? {
        val installed = catalog.filter { it.kind == kind && isInstalled(it.id) }
        return installed.firstOrNull { it.id == prefs.selected(kind.key) } ?: installed.firstOrNull()
    }

    fun select(spec: ModelSpec) = prefs.select(spec.kind.key, spec.id)

    private fun stateOnDisk(spec: ModelSpec): ModelState =
        if (isInstalled(spec.id)) ModelState.Installed else ModelState.Missing

    private fun setState(id: String, s: ModelState) {
        _states.value = _states.value + (id to s)
    }

    fun cancel(id: String) {
        cancelled += id
    }

    fun delete(id: String) {
        dir(id).deleteRecursively()
        setState(id, ModelState.Missing)
    }

    suspend fun download(spec: ModelSpec): Result<Unit> = withContext(Dispatchers.IO) {
        cancelled -= spec.id
        val target = dir(spec.id).apply { mkdirs() }
        runCatching {
            spec.files.forEachIndexed { index, (url, name) ->
                val part = File(target, "$name.part")
                fetch(url, part) { done, total ->
                    val filePct = if (total > 0) done * 100 / total else 0
                    setState(spec.id, ModelState.Downloading(((index * 100 + filePct) / spec.files.size).toInt()))
                }
                if (name.endsWith(".tar.bz2")) {
                    part.inputStream().use { extractTarBz2(it, target) }
                    part.delete()
                } else {
                    check(part.renameTo(File(target, name))) { "ذخیره فایل ناموفق بود" }
                }
            }
            finish(spec)
        }.onFailure { e ->
            setState(spec.id, ModelState.Failed(e.message ?: "خطای دانلود"))
        }
    }

    /** Manual install from files the user picked (offline transfer, gated models, slow networks). */
    suspend fun import(spec: ModelSpec, uris: List<Uri>): Result<Unit> = withContext(Dispatchers.IO) {
        val target = dir(spec.id).apply { mkdirs() }
        runCatching {
            setState(spec.id, ModelState.Downloading(0))
            for (uri in uris) {
                val name = displayName(uri).lowercase()
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    when {
                        name.endsWith(".tar.bz2") -> extractTarBz2(input, target)
                        spec.kind == Kind.LLM -> copyTo(input, File(target, LLM_FILE))
                        name.endsWith(".onnx") -> copyTo(input, File(target, "model.onnx"))
                        name.endsWith(".txt") -> copyTo(input, File(target, "tokens.txt"))
                        else -> error("فایل «$name» برای این مدل مناسب نیست")
                    }
                }
            }
            check(requiredFilesPresent(spec)) { "همهٔ فایل‌های لازم انتخاب نشد" }
            finish(spec)
        }.onFailure { e -> setState(spec.id, ModelState.Failed(e.message ?: "خطای ورود فایل")) }
    }

    private fun finish(spec: ModelSpec) {
        check(requiredFilesPresent(spec)) { "فایل‌های مدل ناقص است" }
        File(dir(spec.id), DONE_MARKER).writeText("ok")
        if (prefs.selected(spec.kind.key) == null) select(spec)
        setState(spec.id, ModelState.Installed)
    }

    private fun requiredFilesPresent(spec: ModelSpec): Boolean = when (spec.kind) {
        Kind.LLM -> File(dir(spec.id), LLM_FILE).length() > 0
        Kind.ASR -> File(dir(spec.id), "model.onnx").exists() && File(dir(spec.id), "tokens.txt").exists()
        Kind.TTS -> ttsFiles(spec.id) != null
        Kind.EN_ASR -> enAsrFiles(spec.id).toList().all { it.exists() }
    }

    // ---- paths used by the engines ----
    fun asrFiles(id: String) = File(dir(id), "model.onnx") to File(dir(id), "tokens.txt")
    fun llmFile(id: String) = File(dir(id), LLM_FILE)

    /** Moonshine v2: (encoder, merged decoder, tokens) */
    fun enAsrFiles(id: String) =
        Triple(File(dir(id), "encoder_model.ort"), File(dir(id), "decoder_model_merged.ort"), File(dir(id), "tokens.txt"))

    /** (model.onnx, tokens.txt, espeak-ng-data dir) */
    fun ttsFiles(id: String): Triple<File, File, File>? {
        val d = dir(id)
        val onnx = d.listFiles()?.firstOrNull { it.name.endsWith(".onnx") } ?: return null
        val tokens = File(d, "tokens.txt").takeIf { it.exists() } ?: return null
        val data = File(d, "espeak-ng-data").takeIf { it.isDirectory } ?: return null
        return Triple(onnx, tokens, data)
    }

    // ---- io helpers ----
    private fun fetch(url: String, part: File, progress: (Long, Long) -> Unit) {
        var redirects = 0
        var current = url
        while (true) {
            val have = if (part.exists()) part.length() else 0L
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Sol/3")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            val code = conn.responseCode
            if (code in 300..399 && redirects++ < 8) {
                current = URL(URL(current), conn.getHeaderField("Location")).toString()
                conn.disconnect()
                continue
            }
            if (code == 416) return conn.disconnect() // already complete
            check(code == 200 || code == 206) {
                if (code == 401 || code == 403) "این مدل نیاز به ورود در Hugging Face دارد (کد $code)"
                else "پاسخ سرور: $code"
            }
            val append = code == 206
            val total = conn.contentLengthLong.let { if (it > 0) it + (if (append) have else 0) else -1 }
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = if (append) have else 0L
                    var lastReport = 0L
                    while (true) {
                        if (cancelled.contains(part.parentFile!!.name)) error("لغو شد")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 512 * 1024) {
                            progress(done, total); lastReport = done
                        }
                    }
                }
            }
            conn.disconnect()
            return
        }
    }

    /** Extracts a sherpa-onnx TTS tarball, flattening the top folder and skipping foreign-language dictionaries. */
    private fun extractTarBz2(input: InputStream, target: File) {
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(input))).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                val rel = entry.name.substringAfter('/', "")
                if (rel.isEmpty() || entry.isDirectory || rel.startsWith("test_wavs")) continue
                val fileName = rel.substringAfterLast('/')
                // espeak-ng ships ~100 language dictionaries (17 MB); Persian (+English for mixed words) is enough.
                if (fileName.endsWith("_dict") && fileName != "fa_dict" && fileName != "en_dict") continue
                val out = File(target, rel)
                require(out.canonicalPath.startsWith(target.canonicalPath)) { "مسیر نامعتبر در آرشیو" }
                out.parentFile?.mkdirs()
                out.outputStream().use { tar.copyTo(it) }
            }
        }
    }

    private fun copyTo(input: InputStream, file: File) = file.outputStream().use { input.copyTo(it, 64 * 1024) }

    private fun displayName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty()

    /** Deletes files left by Sol v2 (Vosk, Room DB, old models…) — can free several GB. */
    fun cleanupLegacy(): Long {
        var freed = 0L
        val keep = setOf("models")
        context.filesDir.listFiles()?.filter { it.name !in keep }?.forEach { freed += sizeOf(it); it.deleteRecursively() }
        context.cacheDir.listFiles()?.forEach { freed += sizeOf(it); it.deleteRecursively() }
        context.getExternalFilesDir(null)?.listFiles()?.forEach { freed += sizeOf(it); it.deleteRecursively() }
        context.databaseList().forEach { name -> context.getDatabasePath(name).let { freed += sizeOf(it); it.delete() } }
        return freed
    }

    private fun sizeOf(f: File): Long = if (f.isDirectory) f.listFiles()?.sumOf { sizeOf(it) } ?: 0 else f.length()

    companion object {
        private const val HF = "https://huggingface.co"
        private const val GH_ASR = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
        private const val GH_TTS = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"
        const val LLM_FILE = "model.litertlm"
        private const val DONE_MARKER = ".installed"
    }
}

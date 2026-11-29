package com.example.sol.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.OverlaySettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.example.R
import com.example.sol.SolApp
import com.example.sol.models.Kind
import com.example.sol.net.Translator
import com.example.sol.voice.EnAsr
import com.google.common.collect.ImmutableList
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

/** One subtitle line, times in milliseconds. */
data class Cue(val startMs: Long, val endMs: Long, val text: String)

sealed interface VideoState {
    data object Idle : VideoState
    data class Running(val stepFa: String, val percent: Int) : VideoState
    data class Done(val video: Uri, val name: String, val cues: Int) : VideoState
    data class Failed(val messageFa: String) : VideoState
}

/** Shared progress for the UI; the work itself runs in [VideoService] so it survives leaving the app. */
object VideoJobs {
    private val _state = MutableStateFlow<VideoState>(VideoState.Idle)
    val state: StateFlow<VideoState> = _state

    internal fun set(s: VideoState) {
        _state.value = s
    }

    fun start(context: Context, video: Uri) {
        if (_state.value is VideoState.Running) return
        _state.value = VideoState.Running("شروع…", 0)
        val i = Intent(context, VideoService::class.java).setData(video).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
    }

    fun cancel(context: Context) {
        context.startService(Intent(context, VideoService::class.java).setAction(VideoService.ACTION_CANCEL))
    }
}

class VideoService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var lastNotified = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            job?.cancel()
            VideoJobs.set(VideoState.Failed("لغو شد."))
            stopSelf()
            return START_NOT_STICKY
        }
        val uri = intent?.data ?: return START_NOT_STICKY.also { stopSelf() }
        ensureChannel()
        val n = notification("در حال آماده‌سازی…", 0)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIF_ID, n)
        if (job?.isActive == true) return START_NOT_STICKY
        job = scope.launch {
            val result = runCatching {
                SubtitlePipeline(this@VideoService) { step, pct ->
                    VideoJobs.set(VideoState.Running(step, pct))
                    if (pct != lastNotified) {
                        lastNotified = pct
                        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(step, pct))
                    }
                }.run(uri)
            }
            result.onSuccess { VideoJobs.set(it) }
                .onFailure { e ->
                    if (e !is kotlinx.coroutines.CancellationException) {
                        VideoJobs.set(VideoState.Failed(e.message ?: "خطای پردازش ویدئو"))
                    }
                }
            done(result.getOrNull())
        }
        return START_NOT_STICKY
    }

    private fun done(state: VideoState?) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        val nm = getSystemService(NotificationManager::class.java)
        val open = PendingIntent.getActivity(
            this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when (state) {
            is VideoState.Done -> "زیرنویس فارسی اضافه شد: ${state.name}"
            else -> (VideoJobs.state.value as? VideoState.Failed)?.messageFa ?: "پردازش ویدئو متوقف شد"
        }
        nm.notify(
            NOTIF_ID + 1,
            Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("ترجمهٔ ویدئو").setContentText(text).setContentIntent(open).setAutoCancel(true).build(),
        )
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "ترجمهٔ ویدئو", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(step: String, pct: Int): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, VideoService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("ترجمهٔ ویدئو • ${pct}٪")
            .setContentText(step)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "لغو", cancel).build())
            .build()
    }

    companion object {
        const val ACTION_CANCEL = "com.example.sol.video.CANCEL"
        private const val CHANNEL = "sol_video"
        private const val NOTIF_ID = 4201
    }
}

/**
 * video → 16 kHz mono audio → Silero VAD segments → Moonshine (English) → online translation →
 * Persian subtitles burned into a new H.264 copy with Media3 Transformer (hardware encoder).
 * Weighted progress: speech 0–55 %, translation 55–62 %, encoding 62–100 %.
 */
private class SubtitlePipeline(
    private val context: Context,
    private val progress: (String, Int) -> Unit,
) {
    private val graph = (context.applicationContext as SolApp).graph

    suspend fun run(source: Uri): VideoState {
        val spec = graph.models.active(Kind.EN_ASR)
            ?: error("مدل گفتار انگلیسی نصب نیست. از تنظیمات «Moonshine» را دانلود کنید.")
        // Free the assistant's models first: the A12 has little RAM to spare.
        graph.assistant.releaseEngines()
        graph.llm.unload()

        val name = displayName(source).substringBeforeLast('.').ifBlank { "video" }
        val work = File(context.cacheDir, "video").apply { deleteRecursively(); mkdirs() }
        try {
            progress("کپی ویدئو…", 0)
            val input = File(work, "in.mp4")
            withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(source)!!.use { i -> input.outputStream().use { i.copyTo(it, 256 * 1024) } }
            }

            val english = withContext(Dispatchers.Default) { transcribe(input, spec.id) }
            check(english.isNotEmpty()) { "گفتار انگلیسی در این ویدئو پیدا نشد." }

            progress("ترجمه به فارسی…", 55)
            val fa = Translator.translateAll(english.map { it.text }) { p -> progress("ترجمه به فارسی…", 55 + p * 7 / 100) }
            val cues = Subtitles.layout(english.zip(fa) { c, t -> c.copy(text = t) })

            val srt = File(work, "$name-fa.srt").apply { writeText(Subtitles.toSrt(cues)) }
            val out = File(work, "out.mp4")
            burn(input, out, cues)

            progress("ذخیره در گالری…", 99)
            val saved = withContext(Dispatchers.IO) {
                saveSrt(srt)
                saveVideo(out, "$name-fa.mp4")
            }
            return VideoState.Done(saved, "$name-fa.mp4", cues.size)
        } finally {
            withContext(Dispatchers.IO) { work.deleteRecursively() }
        }
    }

    // ------------------------------------------------------------ speech

    private suspend fun transcribe(input: File, modelId: String): List<Cue> {
        val (enc, dec, tok) = graph.models.enAsrFiles(modelId)
        val asr = EnAsr(enc, dec, tok)
        val vad = Vad(
            context.assets,
            VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "silero_vad.onnx",
                    threshold = 0.5f,
                    minSilenceDuration = 0.3f,
                    minSpeechDuration = 0.25f,
                    windowSize = WINDOW,
                    maxSpeechDuration = 8f, // keeps each subtitle readable
                ),
                sampleRate = SR,
                numThreads = 1,
            ),
        )
        val cues = ArrayList<Cue>()
        fun drain() {
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                val text = asr.transcribe(seg.samples)
                if (text.any { it.isLetter() }) {
                    val start = seg.start * 1000L / SR
                    cues += Cue(start, start + seg.samples.size * 1000L / SR, text)
                }
            }
        }
        try {
            val pending = FloatArray(WINDOW)
            var filled = 0
            decodeAudio(input) { chunk, pct ->
                var i = 0
                while (i < chunk.size) {
                    val n = minOf(WINDOW - filled, chunk.size - i)
                    System.arraycopy(chunk, i, pending, filled, n)
                    filled += n; i += n
                    if (filled == WINDOW) {
                        vad.acceptWaveform(pending.copyOf())
                        filled = 0
                        drain()
                    }
                }
                progress("تشخیص گفتار انگلیسی… (${cues.size} جمله)", pct * 55 / 100)
            }
            vad.flush()
            drain()
        } finally {
            vad.release()
            asr.release()
        }
        return cues
    }

    /** Decodes the first audio track to 16 kHz mono floats, delivered in chunks with a 0–100 progress. */
    private suspend fun decodeAudio(file: File, onChunk: (FloatArray, Int) -> Unit) {
        val ex = MediaExtractor()
        ex.setDataSource(file.absolutePath)
        val track = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: run { ex.release(); error("این ویدئو صدا ندارد.") }
        ex.selectTrack(track)
        val format = ex.getTrackFormat(track)
        val durationUs = runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L).coerceAtLeast(1L)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var isFloat = false
        var resampler = Resampler(rate)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        val size = ex.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(idx, 0, size, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        resampler = Resampler(rate)
                    }
                    out >= 0 -> {
                        val buf = codec.getOutputBuffer(out)!!.order(ByteOrder.nativeOrder())
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val frames = info.size / (channels * if (isFloat) 4 else 2)
                        val mono = FloatArray(frames)
                        if (isFloat) {
                            val fb = buf.asFloatBuffer()
                            for (f in 0 until frames) {
                                var s = 0f
                                for (c in 0 until channels) s += fb.get(f * channels + c)
                                mono[f] = s / channels
                            }
                        } else {
                            val sb = buf.asShortBuffer()
                            for (f in 0 until frames) {
                                var s = 0f
                                for (c in 0 until channels) s += sb.get(f * channels + c)
                                mono[f] = s / (channels * 32768f)
                            }
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (frames > 0) {
                            val pct = (info.presentationTimeUs * 100 / durationUs).toInt().coerceIn(0, 100)
                            onChunk(resampler.process(mono), pct)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            ex.release()
        }
    }

    // ------------------------------------------------------------ burn-in

    @OptIn(markerClass = [UnstableApi::class])
    private suspend fun burn(input: File, output: File, cues: List<Cue>) = withContext(Dispatchers.Main) {
        val (w, h) = displaySize(input)
        val font = runCatching { context.resources.getFont(R.font.vazirmatn) }.getOrDefault(Typeface.DEFAULT_BOLD)
        val overlay = SubtitleOverlay(cues, w, h, font)
        val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
            .setEffects(Effects(emptyList<AudioProcessor>(), listOf<Effect>(OverlayEffect(ImmutableList.of<TextureOverlay>(overlay)))))
            .build()
        suspendCancellableCoroutine { cont ->
            var poll: Job? = null
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        poll?.cancel()
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        poll?.cancel()
                        if (cont.isActive) {
                            cont.resumeWithException(
                                IllegalStateException("ساخت ویدئوی زیرنویس‌دار ناموفق بود: ${exportException.errorCodeName}", exportException),
                            )
                        }
                    }
                })
                .build()
            transformer.start(item, output.absolutePath)
            val holder = ProgressHolder()
            poll = CoroutineScope(Dispatchers.Main).launch {
                while (true) {
                    if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        progress("افزودن زیرنویس به ویدئو…", 62 + holder.progress * 37 / 100)
                    }
                    delay(700)
                }
            }
            cont.invokeOnCancellation {
                poll?.cancel()
                CoroutineScope(Dispatchers.Main).launch { transformer.cancel() }
            }
        }
    }

    /** Width/height as the video is displayed (rotation applied). */
    private fun displaySize(file: File): Pair<Int, Int> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1280
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) h to w else w to h
        } finally {
            r.release()
        }
    }

    // ------------------------------------------------------------ saving

    private fun saveVideo(file: File, name: String): Uri {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Sol")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val cr = context.contentResolver
            val uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("ذخیره در گالری ناموفق بود")
            cr.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o, 256 * 1024) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            return uri
        }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Sol").apply { mkdirs() }
        val dest = File(dir, name)
        file.copyTo(dest, overwrite = true)
        MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
        return Uri.fromFile(dest)
    }

    /** The .srt also goes to Download/Sol so it can be edited or used with other players. */
    private fun saveSrt(file: File) {
        if (Build.VERSION.SDK_INT < 29) return
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Sol")
            }
            val cr = context.contentResolver
            cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                cr.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } }
            }
        }
    }

    private fun displayName(uri: Uri): String =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()

    private companion object {
        const val SR = 16_000
        const val WINDOW = 512
    }
}

/** Streaming linear resampler to 16 kHz with a light low-pass when downsampling (44.1/48 kHz). */
internal class Resampler(inRate: Int) {
    private val step = inRate / 16_000.0
    private var t = 0.0
    private var prev = 0f

    fun process(x: FloatArray): FloatArray {
        if (x.isEmpty()) return x
        val src = if (step >= 2.0) smooth(x) else x
        val out = FloatArray(ceil((src.size - t) / step).toInt().coerceAtLeast(0) + 1)
        var n = 0
        while (t < src.size - 1 && n < out.size) {
            val i = kotlin.math.floor(t).toInt()
            val frac = (t - i).toFloat()
            val a = if (i < 0) prev else src[i]
            val b = src[i + 1]
            out[n++] = a + (b - a) * frac
            t += step
        }
        prev = src[src.size - 1]
        t -= src.size
        return out.copyOf(n)
    }

    private var h1 = 0f
    private var h2 = 0f

    /** [1 2 1]/4 low-pass across chunk boundaries (one sample of delay — irrelevant for subtitles). */
    private fun smooth(x: FloatArray): FloatArray {
        val y = FloatArray(x.size)
        for (i in x.indices) {
            y[i] = (h2 + 2 * h1 + x[i]) / 4f
            h2 = h1; h1 = x[i]
        }
        return y
    }
}

/** Subtitle text timing and SRT output. Pure Kotlin, unit-tested. */
object Subtitles {
    private const val MAX_CHARS = 80
    private const val MIN_MS = 1_200L
    private const val TAIL_MS = 600L

    /** Splits long lines into several timed cues and lets short ones stay on screen a bit longer. */
    fun layout(cues: List<Cue>): List<Cue> {
        val split = cues.filter { it.text.isNotBlank() }.flatMap { c ->
            val text = c.text.replace(Regex("\\s+"), " ").trim()
            if (text.length <= MAX_CHARS) return@flatMap listOf(c.copy(text = text))
            val parts = chunk(text, ceil(text.length / MAX_CHARS.toDouble()).toInt())
            val total = parts.sumOf { it.length }.coerceAtLeast(1)
            var t = c.startMs
            parts.map { p ->
                val d = (c.endMs - c.startMs) * p.length / total
                Cue(t, t + d, p).also { t += d }
            }
        }
        return split.mapIndexed { i, c ->
            val nextStart = split.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE
            val end = maxOf(c.endMs + TAIL_MS, c.startMs + MIN_MS).coerceAtMost(nextStart - 1).coerceAtLeast(c.endMs)
            c.copy(endMs = end)
        }
    }

    /** Splits text into [n] word-aligned pieces of similar length. */
    private fun chunk(text: String, n: Int): List<String> {
        val words = text.split(' ')
        val target = text.length / n
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (w in words) {
            if (cur.isNotEmpty() && cur.length + w.length > target && out.size < n - 1) {
                out += cur.toString(); cur.clear()
            }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(w)
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    fun toSrt(cues: List<Cue>): String = buildString {
        cues.forEachIndexed { i, c ->
            append(i + 1).append('\n')
            append(time(c.startMs)).append(" --> ").append(time(c.endMs)).append('\n')
            append(c.text).append("\n\n")
        }
    }

    private fun time(ms: Long) = String.format(
        java.util.Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000,
    )

    /** Index of the cue showing at [ms], or -1. Cues are sorted and non-overlapping. */
    fun find(cues: List<Cue>, ms: Long): Int {
        var lo = 0
        var hi = cues.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = cues[mid]
            when {
                ms < c.startMs -> hi = mid - 1
                ms >= c.endMs -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }
}

/**
 * Draws the current Persian subtitle (white text, black outline, Vazirmatn) at the bottom of the frame.
 * Media3 re-uploads the texture only when the returned Bitmap changes, so each cue is rendered once.
 */
@OptIn(markerClass = [UnstableApi::class])
private class SubtitleOverlay(
    private val cues: List<Cue>,
    private val frameW: Int,
    private val frameH: Int,
    private val font: Typeface,
) : BitmapOverlay() {
    private val empty = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    private var currentIndex = -2
    private var current: Bitmap = empty
    private val settings: OverlaySettings = StaticOverlaySettings.Builder()
        .setOverlayFrameAnchor(0f, -1f) // bottom-centre of the subtitle bitmap…
        .setBackgroundFrameAnchor(0f, -0.93f) // …sits just above the bottom of the frame
        .build()

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val idx = Subtitles.find(cues, presentationTimeUs / 1000)
        if (idx != currentIndex) {
            currentIndex = idx
            current = if (idx < 0) empty else render(cues[idx].text)
        }
        return current
    }

    private fun render(text: String): Bitmap {
        val size = minOf(frameW, frameH) * 0.055f
        val width = (frameW * 0.9f).toInt().coerceAtLeast(64)
        val fill = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(font, Typeface.BOLD); textSize = size; color = Color.WHITE
        }
        val stroke = TextPaint(fill).apply {
            style = Paint.Style.STROKE; strokeWidth = size * 0.16f; strokeJoin = Paint.Join.ROUND; color = Color.BLACK
        }
        fun layout(p: TextPaint) = StaticLayout.Builder.obtain(text, 0, text.length, p, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setLineSpacing(0f, 1.1f)
            .setMaxLines(3)
            .build()
        val l1 = layout(stroke)
        val l2 = layout(fill)
        val pad = (size * 0.2f).toInt()
        val bmp = Bitmap.createBitmap(width + pad * 2, l1.height + pad * 2, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            translate(pad.toFloat(), pad.toFloat())
            l1.draw(this)
            l2.draw(this)
        }
        return bmp
    }
}

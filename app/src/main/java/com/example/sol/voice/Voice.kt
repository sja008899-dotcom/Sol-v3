package com.example.sol.voice

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.example.sol.core.PersianText
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.io.File
import kotlin.math.sqrt

private const val SAMPLE_RATE = 16_000

/**
 * Microphone + Silero VAD. Returns one utterance (speech only, silence trimmed) or null.
 * Silero is a 640 KB neural VAD — far more robust to fans/traffic than an energy threshold,
 * and it ends the utterance after real silence instead of at Vosk's first short pause.
 */
class SpeechInput(private val assets: AssetManager) {
    private var vad: Vad? = null
    @Volatile private var stopRequested = false

    private fun vad(): Vad = vad ?: Vad(
        assets,
        VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "silero_vad.onnx",
                threshold = 0.5f,
                minSilenceDuration = 0.8f, // end of sentence = 0.8 s of silence
                minSpeechDuration = 0.25f,
                windowSize = 512,
                maxSpeechDuration = 20f,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
        ),
    ).also { vad = it }

    /** Stops the current [listen] call and returns what was heard so far. */
    fun stop() {
        stopRequested = true
    }

    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO
    suspend fun listen(onLevel: (Float) -> Unit, noSpeechTimeoutMs: Long = 7_000, maxMs: Long = 20_000): FloatArray? {
        stopRequested = false
        val v = vad().apply { reset() }
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SAMPLE_RATE),
        )
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "میکروفون در دسترس نیست" }
        val shorts = ShortArray(512)
        val floats = FloatArray(512)
        val speech = ArrayList<FloatArray>()
        val started = System.currentTimeMillis()
        var heard = false
        try {
            rec.startRecording()
            while (currentCoroutineContext().isActive && !stopRequested) {
                val n = rec.read(shorts, 0, shorts.size)
                if (n <= 0) continue
                var sum = 0f
                for (i in 0 until n) {
                    floats[i] = shorts[i] / 32768f
                    sum += floats[i] * floats[i]
                }
                onLevel(sqrt(sum / n))
                val elapsed = System.currentTimeMillis() - started
                if (elapsed < WARMUP_MS) continue // start beep / tail of Sol's own voice
                v.acceptWaveform(if (n == floats.size) floats else floats.copyOf(n))
                heard = heard || v.isSpeechDetected()
                if (drain(v, speech) && !v.isSpeechDetected()) break // utterance ended by silence
                if (!heard && elapsed > noSpeechTimeoutMs) break
                if (elapsed > maxMs) break
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        v.flush()
        drain(v, speech)
        if (speech.isEmpty()) return null
        val out = FloatArray(speech.sumOf { it.size })
        var off = 0
        for (seg in speech) {
            seg.copyInto(out, off); off += seg.size
        }
        return out.takeIf { it.size > SAMPLE_RATE / 4 }
    }

    private fun drain(v: Vad, into: MutableList<FloatArray>): Boolean {
        var any = false
        while (!v.empty()) {
            into += v.front().samples
            v.pop()
            any = true
        }
        return any
    }

    fun release() {
        vad?.release(); vad = null
    }

    private companion object {
        const val WARMUP_MS = 150L
    }
}

/** Offline Persian ASR (NeMo FastConformer CTC via sherpa-onnx). */
class Asr(model: File, tokens: File) {
    private val recognizer = OfflineRecognizer(
        null,
        OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(model = model.absolutePath),
                tokens = tokens.absolutePath,
                numThreads = 4, // Helio P35: 4 big-ish A53 cores; more threads only add contention
            ),
        ),
    )

    fun transcribe(samples: FloatArray): String {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            PersianText.normalize(recognizer.getResult(stream).text)
        } finally {
            stream.release()
        }
    }

    fun release() = recognizer.release()
}

/** Offline English ASR for video subtitles (Moonshine v2 via sherpa-onnx). */
class EnAsr(encoder: File, decoder: File, tokens: File) {
    private val recognizer = OfflineRecognizer(
        null,
        OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    encoder = encoder.absolutePath,
                    mergedDecoder = decoder.absolutePath,
                ),
                tokens = tokens.absolutePath,
                numThreads = 4,
            ),
        ),
    )

    fun transcribe(samples: FloatArray): String {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    fun release() = recognizer.release()
}

/** Piper Persian voice (VITS via sherpa-onnx), streamed to AudioTrack while it is generated. */
class Tts(model: File, tokens: File, dataDir: File) {
    private val tts = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = model.absolutePath,
                    tokens = tokens.absolutePath,
                    dataDir = dataDir.absolutePath,
                ),
                numThreads = 2,
            ),
            maxNumSentences = 1,
        ),
    )
    @Volatile private var stopRequested = false
    @Volatile private var track: AudioTrack? = null

    /** Blocking: call from a background thread. Returns false if stopped early. */
    fun speak(text: String, speed: Float): Boolean {
        stopRequested = false
        val clean = SpeechText.prepare(text)
        if (clean.isBlank()) return true
        val sr = tts.sampleRate()
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT) * 2,
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        var written = 0
        try {
            t.play()
            tts.generateWithCallback(clean, sid = 0, speed = speed) { samples ->
                if (stopRequested) return@generateWithCallback 0
                t.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                written += samples.size
                1
            }
            if (!stopRequested) {
                // Wait for the buffered tail to finish playing.
                val endFrame = written
                val deadline = System.currentTimeMillis() + 3_000
                while (!stopRequested && t.playbackHeadPosition < endFrame && System.currentTimeMillis() < deadline) {
                    Thread.sleep(30)
                }
            }
        } finally {
            runCatching { t.stop() }
            t.release()
            track = null
        }
        return !stopRequested
    }

    fun stop() {
        stopRequested = true
        runCatching { track?.pause(); track?.flush() }
    }

    fun release() = tts.release()
}

/** Makes LLM/markdown text speakable: strips symbols, reads numbers as Persian words. */
object SpeechText {
    private val ONES = listOf("", "یک", "دو", "سه", "چهار", "پنج", "شش", "هفت", "هشت", "نه")
    private val TEENS = listOf("ده", "یازده", "دوازده", "سیزده", "چهارده", "پانزده", "شانزده", "هفده", "هجده", "نوزده")
    private val TENS = listOf("", "", "بیست", "سی", "چهل", "پنجاه", "شصت", "هفتاد", "هشتاد", "نود")
    private val HUNDREDS = listOf("", "صد", "دویست", "سیصد", "چهارصد", "پانصد", "ششصد", "هفتصد", "هشتصد", "نهصد")

    fun prepare(text: String): String {
        val latin = PersianText.normalize(text)
            .replace(Regex("[*#_`>|~•]+"), " ")
            .replace(Regex("(\\d{1,2}):(\\d{2})")) { m ->
                val h = m.groupValues[1].toInt()
                val min = m.groupValues[2].toInt()
                if (min == 0) words(h.toLong()) else "${words(h.toLong())} و ${words(min.toLong())} دقیقه"
            }
            .replace("٪", " درصد").replace("%", " درصد")
        return Regex("\\d+(\\.\\d+)?").replace(latin) { m ->
            val parts = m.value.split('.')
            val whole = parts[0].toLongOrNull()?.let { words(it) } ?: m.value
            if (parts.size == 2) "$whole ممیز ${words(parts[1].trimEnd('0').ifEmpty { "0" }.toLong())}" else whole
        }.replace(Regex("\\s+"), " ").trim()
    }

    fun words(n: Long): String {
        if (n == 0L) return "صفر"
        if (n < 0) return "منفی " + words(-n)
        val parts = ArrayList<String>()
        var rest = n
        for ((value, name) in listOf(1_000_000_000L to "میلیارد", 1_000_000L to "میلیون", 1_000L to "هزار")) {
            if (rest >= value) {
                val q = (rest / value).toInt()
                parts += if (q == 1 && value == 1_000L) name else "${under1000(q)} $name"
                rest %= value
            }
        }
        if (rest > 0) parts += under1000(rest.toInt())
        return parts.joinToString(" و ")
    }

    private fun under1000(n: Int): String {
        val parts = ArrayList<String>()
        if (n >= 100) parts += HUNDREDS[n / 100]
        val r = n % 100
        when {
            r in 10..19 -> parts += TEENS[r - 10]
            r >= 20 -> {
                parts += TENS[r / 10]
                if (r % 10 > 0) parts += ONES[r % 10]
            }
            r > 0 -> parts += ONES[r]
        }
        return parts.joinToString(" و ")
    }
}

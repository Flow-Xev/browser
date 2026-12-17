package com.bansify.browser.ui.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.math.ln
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Built-in offline speech recognizer (Vosk / Kaldi), for TV boxes whose only RecognitionService
 * (e.g. Jio's voice assistant) opens the mic but never returns text to other apps.
 *
 * The small English model (~40 MB zip, vosk-model-small-en-us-0.15) is downloaded on first use
 * into the app's files dir, never bundled. Audio comes from AudioRecord at 16 kHz mono,
 * VOICE_RECOGNITION first, then MIC.
 */
object VoskEngine {
    const val MODEL_NAME = "vosk-model-small-en-us-0.15"
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/$MODEL_NAME.zip"
    private const val SAMPLE_RATE = 16000

    private val loadMutex = Mutex()
    @Volatile
    private var model: Model? = null

    private fun modelRoot(context: Context) = File(context.filesDir, "vosk")
    private fun modelDir(context: Context) = File(modelRoot(context), MODEL_NAME)
    private fun readyMarker(context: Context) = File(modelDir(context), ".bansify_ready")

    fun isModelReady(context: Context): Boolean = readyMarker(context).exists()

    /** Downloads + unpacks the model if needed. [onProgress] gets (bytesDone, bytesTotal or -1). */
    suspend fun ensureModel(context: Context, onProgress: suspend (Long, Long) -> Unit) =
        withContext(Dispatchers.IO) {
            if (isModelReady(context)) return@withContext
            val root = modelRoot(context).apply { mkdirs() }
            val tmpZip = File(root, "$MODEL_NAME.zip.part")
            var url = URL(MODEL_URL)
            lateinit var conn: HttpURLConnection
            var redirects = 0
            while (true) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "BansifyBrowser-TV")
                }
                val code = conn.responseCode
                if (code in 300..399 && redirects < 5) {
                    val loc = conn.getHeaderField("Location") ?: break
                    url = URL(url, loc)
                    conn.disconnect()
                    redirects++
                    continue
                }
                if (code !in 200..299) throw java.io.IOException("Model download failed: HTTP $code")
                break
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(tmpZip).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 256 * 1024) {
                            lastReport = done
                            onProgress(done, total)
                        }
                    }
                    onProgress(done, total)
                }
            }
            conn.disconnect()
            // Unzip (zip contains the MODEL_NAME/ folder).
            val target = modelDir(context)
            target.deleteRecursively()
            val rootCanonical = root.canonicalPath + File.separator
            ZipInputStream(tmpZip.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val out = File(root, entry.name)
                    if (!out.canonicalPath.startsWith(rootCanonical)) continue // zip-slip guard
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { zis.copyTo(it) }
                    }
                }
            }
            tmpZip.delete()
            if (!File(target, "conf").exists() && !File(target, "am").exists()) {
                throw java.io.IOException("Model archive layout unexpected")
            }
            readyMarker(context).writeText("ok")
        }

    suspend fun loadModel(context: Context): Model = loadMutex.withLock {
        model?.let { return@withLock it }
        withContext(Dispatchers.IO) {
            runCatching { LibVosk.setLogLevel(LogLevel.WARNINGS) }
            Model(modelDir(context).absolutePath).also { model = it }
        }
    }

    sealed interface Event {
        data class Level(val level: Float) : Event
        data class Partial(val text: String) : Event
        data class Source(val name: String) : Event
    }

    /**
     * Records and recognizes one utterance. Returns the final text ("" when nothing was said).
     * Must be called with RECORD_AUDIO granted.
     */
    @SuppressLint("MissingPermission")
    suspend fun listenOnce(
        context: Context,
        onEvent: suspend (Event) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val m = loadModel(context)
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
            MediaRecorder.AudioSource.MIC to "MIC"
        )
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(4096)
        var lastError: Throwable? = null
        for ((source, name) in sources) {
            val record = runCatching {
                AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
            }.getOrNull()
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                record?.release()
                continue
            }
            val rec = Recognizer(m, SAMPLE_RATE.toFloat())
            try {
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    continue
                }
                onEvent(Event.Source(name))
                val buf = ShortArray(minBuf / 2)
                val startedAt = System.currentTimeMillis()
                var heardAudio = false
                var lastPartial = ""
                var lastPartialChangeAt = startedAt
                while (isActive) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var sum = 0.0
                    for (i in 0 until n) {
                        val v = buf[i].toDouble()
                        sum += v * v
                    }
                    val rms = sqrt(sum / n)
                    val level = ((ln(rms.coerceAtLeast(1.0)) - 3.4) / (8.7 - 3.4)).toFloat().coerceIn(0f, 1f)
                    if (level > 0.12f) heardAudio = true
                    onEvent(Event.Level(level))

                    if (rec.acceptWaveForm(buf, n)) {
                        val text = JSONObject(rec.result).optString("text").trim()
                        if (text.isNotEmpty()) return@withContext text
                    } else {
                        val partial = JSONObject(rec.partialResult).optString("partial").trim()
                        if (partial != lastPartial) {
                            lastPartial = partial
                            lastPartialChangeAt = System.currentTimeMillis()
                            if (partial.isNotEmpty()) onEvent(Event.Partial(partial))
                        }
                    }
                    val now = System.currentTimeMillis()
                    // Speech seen but stalled for 1.6s: finish with what we have.
                    if (lastPartial.isNotEmpty() && now - lastPartialChangeAt > 1_600L) break
                    // Nothing understandable for 9s: give up on this attempt.
                    if (lastPartial.isEmpty() && now - startedAt > 9_000L) {
                        if (!heardAudio && source == MediaRecorder.AudioSource.VOICE_RECOGNITION) {
                            // Pure silence on VOICE_RECOGNITION: retry with MIC source.
                            lastError = java.io.IOException("silence on $name")
                        }
                        break
                    }
                    if (now - startedAt > 20_000L) break
                }
                val finalText = JSONObject(rec.finalResult).optString("text").trim()
                if (finalText.isNotEmpty()) return@withContext finalText
                if (heardAudio || lastError == null) return@withContext ""
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                lastError = t
            } finally {
                runCatching { record.stop() }
                record.release()
                runCatching { rec.close() }
            }
        }
        if (lastError != null && lastError !is java.io.IOException) throw lastError!!
        if (lastError?.message?.startsWith("silence") == true) return@withContext ""
        throw java.io.IOException("No microphone source could be opened")
    }
}

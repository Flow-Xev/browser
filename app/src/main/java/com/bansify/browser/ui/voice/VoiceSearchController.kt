package com.bansify.browser.ui.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Robust voice search for Android TV boxes (and phones).
 *
 * Why the old flow failed on boxes like the Jio JMSD200A: it only fired
 * RecognizerIntent.ACTION_RECOGNIZE_SPEECH. Many operator TV boxes have no activity for that
 * intent (or one that never returns a result), RECORD_AUDIO was never requested at runtime, and
 * on Android 11+ package visibility hid the installed RecognitionService, so even
 * SpeechRecognizer.isRecognitionAvailable() reported nothing.
 *
 * Chain used here:
 *  1. RECORD_AUDIO runtime permission (asked by the host before [start]).
 *  2. Every installed android.speech.RecognitionService, preferred ones first (Katniss, Google
 *     app, Speech Services, ...), bound explicitly with createSpeechRecognizer(ctx, component).
 *     Errors are shown by name; engine-level errors move on to the next service.
 *  3. RecognizerIntent.ACTION_RECOGNIZE_SPEECH via the host's activity-result launcher.
 *  4. ACTION_WEB_SEARCH / ACTION_VOICE_COMMAND / ACTION_ASSIST when resolvable.
 *  5. Microphone test: AudioRecord (VOICE_RECOGNITION, then MIC) with a live level meter so the
 *     user can see whether remote audio reaches Android at all.
 */
@Stable
class VoiceSearchController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onResult: (String) -> Unit,
    private val launchRecognizerIntent: (Intent) -> Boolean
) {
    var visible by mutableStateOf(false)
        private set
    var title by mutableStateOf("Voice search")
        private set
    var status by mutableStateOf("")
        private set
    var partialText by mutableStateOf("")
        private set
    var level by mutableFloatStateOf(0f)
        private set
    var peakLevel by mutableFloatStateOf(0f)
        private set
    var isListening by mutableStateOf(false)
        private set
    var isMicTest by mutableStateOf(false)
        private set

    private val prefs = context.getSharedPreferences("bansify_voice", Context.MODE_PRIVATE)

    /** Engine choice: AUTO (system Google engine if present, else built-in), BUILTIN, SYSTEM. */
    var engine by mutableStateOf(
        runCatching { VoiceEngine.valueOf(prefs.getString("engine", null) ?: "AUTO") }.getOrDefault(VoiceEngine.AUTO)
    )
        private set

    fun selectEngine(choice: VoiceEngine) {
        engine = choice
        prefs.edit().putString("engine", choice.name).apply()
        if (choice == VoiceEngine.SYSTEM) {
            // Give system engines a fresh chance when the user explicitly picks them.
            prefs.edit().remove("failed_services").apply()
        }
        start()
    }

    private var recognizer: SpeechRecognizer? = null
    private var watchdogJob: Job? = null
    private var builtInJob: Job? = null
    private var builtInTried = false
    private var lastProgressMs = 0L
    private var services: List<ComponentName> = emptyList()
    private var serviceIndex = 0
    private var micTestJob: Job? = null
    private val errorLog = mutableListOf<String>()

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Entry point after RECORD_AUDIO is granted. */
    fun start() {
        stopEverything()
        errorLog.clear()
        visible = true
        isMicTest = false
        partialText = ""
        peakLevel = 0f
        level = 0f
        builtInTried = false
        val all = findRecognitionServices(context)
        val google = all.filter { it.packageName in GOOGLE_PACKAGES }
        val failed = prefs.getStringSet("failed_services", emptySet()).orEmpty()
        serviceIndex = 0
        when (engine) {
            VoiceEngine.BUILTIN -> {
                services = emptyList()
                startBuiltIn()
            }
            VoiceEngine.SYSTEM -> {
                services = all
                if (all.isEmpty()) {
                    errorLog += "No RecognitionService installed"
                    if (SpeechRecognizer.isRecognitionAvailable(context)) startRecognizer(null) else startBuiltIn()
                } else {
                    startRecognizer(all[0])
                }
            }
            VoiceEngine.AUTO -> {
                services = if (google.isNotEmpty()) {
                    all
                } else {
                    // Non-Google engines (e.g. Jio's voice assistant) often open the mic but never
                    // return text: try one of them once (short timeout), then use the built-in one.
                    all.filter { it.flattenToShortString() !in failed }.take(1)
                }
                if (services.isEmpty()) startBuiltIn() else startRecognizer(services[0])
            }
        }
    }

    private fun markServiceFailed(component: ComponentName?) {
        component ?: return
        if (component.packageName in GOOGLE_PACKAGES) return
        val set = prefs.getStringSet("failed_services", emptySet()).orEmpty().toMutableSet()
        set += component.flattenToShortString()
        prefs.edit().putStringSet("failed_services", set).apply()
    }

    private fun startBuiltIn() {
        stopEverything()
        builtInTried = true
        visible = true
        isMicTest = false
        partialText = ""
        builtInJob = scope.launch {
            try {
                if (!VoskEngine.isModelReady(context)) {
                    title = "Downloading speech model"
                    status = "One-time download of the offline English model (~40 MB)…"
                    VoskEngine.ensureModel(context) { done, total ->
                        withContext(Dispatchers.Main) {
                            val mb = done / (1024f * 1024f)
                            if (total > 0) {
                                level = (done.toFloat() / total).coerceIn(0f, 1f)
                                status = "Downloading offline speech model: %.1f / %.1f MB".format(mb, total / (1024f * 1024f))
                            } else {
                                status = "Downloading offline speech model: %.1f MB".format(mb)
                            }
                        }
                    }
                    level = 0f
                }
                title = "Loading speech engine…"
                status = "Built-in offline recognizer"
                VoskEngine.loadModel(context)
                title = "Listening…"
                status = "Speak now (built-in offline engine)"
                isListening = true
                val text = VoskEngine.listenOnce(context) { ev ->
                    withContext(Dispatchers.Main) {
                        when (ev) {
                            is VoskEngine.Event.Level -> {
                                level = ev.level
                                if (ev.level > peakLevel) peakLevel = ev.level
                            }
                            is VoskEngine.Event.Partial -> partialText = ev.text
                            is VoskEngine.Event.Source -> status = "Speak now (built-in engine, mic: ${ev.name})"
                        }
                    }
                }
                isListening = false
                if (text.isNotBlank()) {
                    visible = false
                    onResult(text)
                } else {
                    title = "Didn't catch that"
                    status = (if (peakLevel < 0.08f) "No sound reached the app from the remote mic. " else "") +
                        "Press Retry and speak after \"Speak now\", or use Test mic."
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                isListening = false
                errorLog += "Built-in engine: ${t.message ?: t.javaClass.simpleName}"
                fallbackToIntents()
            }
        }
    }

    fun onPermissionDenied() {
        visible = true
        isListening = false
        title = "Microphone blocked"
        status = "RECORD_AUDIO permission was denied. Allow the microphone for Bansify in " +
            "Settings > Apps > Bansify > Permissions, then try again."
    }

    fun retry() = start()

    fun dismiss() {
        stopEverything()
        visible = false
    }

    /** Result from the RecognizerIntent activity fallback. */
    fun onIntentResult(spoken: String?) {
        if (!spoken.isNullOrBlank()) {
            visible = false
            onResult(spoken)
        } else {
            errorLog += "Voice activity returned no text"
            visible = true
            title = "Voice search"
            status = "The system voice app returned no text. " + errorSummary() +
                "\nUse \"Test mic\" to check whether audio from the remote reaches the box."
        }
    }

    private fun errorSummary(): String =
        if (errorLog.isEmpty()) "" else "Tried: " + errorLog.joinToString("; ") + "."

    private fun stopEverything() {
        isListening = false
        micTestJob?.cancel()
        micTestJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        builtInJob?.cancel()
        builtInJob = null
        recognizer?.let { r ->
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
        recognizer = null
    }

    private fun recognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }

    private fun labelFor(component: ComponentName?): String {
        if (component == null) return "default recognizer"
        return runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(component.packageName, 0)).toString()
        }.getOrDefault(component.packageName)
    }

    private fun startRecognizer(component: ComponentName?) {
        stopEverything()
        val label = labelFor(component)
        title = "Listening…"
        status = "Speak now ($label)"
        partialText = ""
        val rec = runCatching {
            if (component != null) SpeechRecognizer.createSpeechRecognizer(context, component)
            else SpeechRecognizer.createSpeechRecognizer(context)
        }.getOrElse { t ->
            errorLog += "$label: ${t.javaClass.simpleName}"
            markServiceFailed(component)
            nextService()
            return
        }
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                status = "Speak now ($label)"
            }

            override fun onBeginningOfSpeech() {
                lastProgressMs = android.os.SystemClock.uptimeMillis() + 4_000L
                status = "Hearing you… ($label)"
            }

            override fun onRmsChanged(rmsdB: Float) {
                // rmsdB is roughly -2..10
                val l = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                level = l
                if (l > peakLevel) peakLevel = l
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                isListening = false
                status = "Recognizing… ($label)"
            }

            override fun onError(error: Int) {
                if (recognizer !== rec) return
                isListening = false
                val name = speechErrorName(error)
                errorLog += "$label: $name"
                val isGoogleEngine = component != null && component.packageName in GOOGLE_PACKAGES
                val noSpeech = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                when {
                    noSpeech && isGoogleEngine -> {
                        // The engine works but heard nothing usable.
                        title = "Didn't catch that"
                        status = "$name from $label. " +
                            (if (peakLevel < 0.08f) "No sound level was detected from the mic. " else "") +
                            "Press Retry and speak right after the prompt, or use Test mic."
                        stopEverything()
                    }
                    else -> {
                        markServiceFailed(component)
                        nextService()
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (recognizer !== rec) return
                isListening = false
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!text.isNullOrBlank()) {
                    stopEverything()
                    visible = false
                    onResult(text)
                } else {
                    errorLog += "$label: empty result"
                    markServiceFailed(component)
                    nextService()
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let {
                        partialText = it
                        lastProgressMs = android.os.SystemClock.uptimeMillis()
                    }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        lastProgressMs = android.os.SystemClock.uptimeMillis()
        val started = runCatching { rec.startListening(recognizerIntent()) }
        if (started.isFailure) {
            errorLog += "$label: ${started.exceptionOrNull()?.javaClass?.simpleName}"
            markServiceFailed(component)
            nextService()
            return
        }
        // Some engines (Jio's voice assistant) switch the mic on but never call back.
        val timeoutMs = if (component != null && component.packageName in GOOGLE_PACKAGES) 15_000L else 8_000L
        watchdogJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(500L)
                if (recognizer !== rec) return@launch
                if (android.os.SystemClock.uptimeMillis() - lastProgressMs > timeoutMs) {
                    errorLog += "$label: no result after ${timeoutMs / 1000}s"
                    markServiceFailed(component)
                    nextService()
                    return@launch
                }
            }
        }
    }

    private fun nextService() {
        stopEverything()
        serviceIndex++
        if (serviceIndex < services.size) {
            startRecognizer(services[serviceIndex])
        } else if (!builtInTried) {
            startBuiltIn()
        } else {
            fallbackToIntents()
        }
    }

    private fun fallbackToIntents() {
        stopEverything()
        title = "Opening system voice input…"
        status = errorSummary()
        // 3. Classic RecognizerIntent activity (result comes back through onIntentResult).
        val classic = recognizerIntent()
        if (classic.resolveActivity(context.packageManager) != null && launchRecognizerIntent(classic)) {
            status = "Waiting for the system voice app… " + errorSummary()
            return
        }
        errorLog += "No voice input activity"
        // 4. Voice search / assistant apps (they search on their own; no text comes back).
        val externals = listOf(
            Intent(RecognizerIntent.ACTION_WEB_SEARCH),
            Intent(RecognizerIntent.ACTION_VOICE_SEARCH_HANDS_FREE),
            Intent(Intent.ACTION_VOICE_COMMAND),
            Intent(Intent.ACTION_ASSIST)
        )
        for (intent in externals) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(context.packageManager) == null) continue
            try {
                context.startActivity(intent)
                visible = false
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        errorLog += "No voice search / assistant app"
        // 5. Nothing can turn speech into text: show the mic meter so the user can verify audio.
        startMicTest(noEngine = true)
    }

    /** Records from the mic and shows the level, to prove remote audio arrives. */
    @SuppressLint("MissingPermission")
    fun startMicTest(noEngine: Boolean = false) {
        stopEverything()
        visible = true
        isMicTest = true
        level = 0f
        peakLevel = 0f
        title = if (noEngine) "No speech engine on this device" else "Microphone test"
        val engineHint = if (noEngine) {
            "This box has no speech-to-text service. Install \"Speech Services by Google\" or the " +
                "Google app (Android TV: \"Google\" / Katniss) to enable voice search. " + errorSummary() + "\n"
        } else ""
        if (!hasMicPermission()) {
            status = engineHint + "Microphone permission is not granted."
            return
        }
        status = engineHint + "Speak into the remote: the bar should move."
        micTestJob = scope.launch(Dispatchers.IO) {
            val sources = listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC",
                MediaRecorder.AudioSource.DEFAULT to "DEFAULT"
            )
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(2048)
            for ((source, name) in sources) {
                if (!isActive) return@launch
                val record = runCatching {
                    AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                }.getOrNull()
                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    record?.release()
                    withContext(Dispatchers.Main) { status = engineHint + "Audio source $name unavailable, trying next…" }
                    continue
                }
                var heardSomething = false
                try {
                    record.startRecording()
                    withContext(Dispatchers.Main) { status = engineHint + "Recording from $name. Speak into the remote: the bar should move." }
                    val buf = ShortArray(minBuf / 2)
                    val endAt = System.currentTimeMillis() + 15_000L
                    var silentSince = System.currentTimeMillis()
                    while (isActive && System.currentTimeMillis() < endAt) {
                        val n = record.read(buf, 0, buf.size)
                        if (n <= 0) continue
                        var sum = 0.0
                        for (i in 0 until n) {
                            val v = buf[i].toDouble()
                            sum += v * v
                        }
                        val rms = sqrt(sum / n)
                        // Map ~ 30..6000 RMS onto 0..1 logarithmically.
                        val l = ((kotlin.math.ln(rms.coerceAtLeast(1.0)) - 3.4) / (8.7 - 3.4)).toFloat().coerceIn(0f, 1f)
                        if (l > 0.12f) {
                            heardSomething = true
                            silentSince = System.currentTimeMillis()
                        }
                        withContext(Dispatchers.Main) {
                            level = l
                            if (l > peakLevel) peakLevel = l
                        }
                        // Pure digital silence for 5s on this source: try the next source.
                        if (!heardSomething && System.currentTimeMillis() - silentSince > 5_000L) break
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { record.stop() }
                    record.release()
                }
                if (heardSomething) {
                    withContext(Dispatchers.Main) {
                        status = engineHint + "Audio from the remote is arriving on $name. " +
                            if (noEngine) "Voice search needs a speech engine (see above)." else "Press Retry to search by voice."
                        level = 0f
                    }
                    return@launch
                }
            }
            withContext(Dispatchers.Main) {
                status = engineHint + "No audio reached Android from any mic source. Re-pair the remote's " +
                    "voice/Bluetooth connection or check the box's microphone settings."
                level = 0f
            }
        }
    }

    companion object {
        val GOOGLE_PACKAGES = setOf(
            "com.google.android.katniss",
            "com.google.android.tvrecommendations",
            "com.google.android.googlequicksearchbox",
            "com.google.android.tts",
            "com.google.android.as",
            "com.google.android.apps.speechservices"
        )

        private val PREFERRED_PACKAGES = listOf(
            "com.google.android.katniss",
            "com.google.android.tvrecommendations",
            "com.google.android.googlequicksearchbox",
            "com.google.android.tts",
            "com.google.android.as",
            "com.google.android.apps.speechservices",
            "com.samsung.android.bixby.agent",
            "com.amazon.vizzini"
        )

        fun findRecognitionServices(context: Context): List<ComponentName> {
            val pm = context.packageManager
            val infos = runCatching {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            }.getOrDefault(emptyList())
            val comps = infos.mapNotNull { ri ->
                val si = ri.serviceInfo ?: return@mapNotNull null
                ComponentName(si.packageName, si.name)
            }.distinct()
            return comps.sortedBy { c ->
                val idx = PREFERRED_PACKAGES.indexOf(c.packageName)
                if (idx >= 0) idx else PREFERRED_PACKAGES.size
            }
        }

        fun speechErrorName(error: Int): String = when (error) {
            1 -> "ERROR_NETWORK_TIMEOUT"
            2 -> "ERROR_NETWORK"
            3 -> "ERROR_AUDIO"
            4 -> "ERROR_SERVER"
            5 -> "ERROR_CLIENT"
            6 -> "ERROR_SPEECH_TIMEOUT"
            7 -> "ERROR_NO_MATCH"
            8 -> "ERROR_RECOGNIZER_BUSY"
            9 -> "ERROR_INSUFFICIENT_PERMISSIONS"
            10 -> "ERROR_TOO_MANY_REQUESTS"
            11 -> "ERROR_SERVER_DISCONNECTED"
            12 -> "ERROR_LANGUAGE_NOT_SUPPORTED"
            13 -> "ERROR_LANGUAGE_UNAVAILABLE"
            14 -> "ERROR_CANNOT_CHECK_SUPPORT"
            15 -> "ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"
            else -> "ERROR_$error"
        }
    }
}

enum class VoiceEngine(val label: String) {
    AUTO("Auto"),
    BUILTIN("Built-in"),
    SYSTEM("System")
}

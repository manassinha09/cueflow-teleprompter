package com.novaflow.cueflow

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.Keep
import java.util.Locale
import kotlin.math.sqrt

@Keep
internal class WhisperEngine {
    external fun open(path: String): Long
    external fun decode(handle: Long, pcm: FloatArray, threads: Int = 3): ByteArray?
    external fun close(handle: Long)

    companion object {
        init {
            System.loadLibrary("cueflow_whisper")
        }
    }
}

internal const val DEFAULT_SCROLL_LINES = 2
internal val tapLineRange = 1..10
private val spokenCounts = buildMap {
    val units = "one two three four five six seven eight nine".split(" ")
    units.forEachIndexed { index, word -> put(word, index + 1) }
    "ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(" ")
        .forEachIndexed { index, word -> put(word, index + 10) }
    "twenty thirty forty fifty sixty seventy eighty ninety".split(" ").forEachIndexed { index, tens ->
        val value = (index + 2) * 10
        put(tens, value)
        units.forEachIndexed { digit, unit -> put("$tens $unit", value + digit + 1) }
    }
    // Common Whisper transcriptions of “two”.
    put("to", 2)
    put("too", 2)
}

internal fun lineCountLabel(count: Int) = if (count == 1) "1 line" else "$count lines"

internal fun scrollCommandLines(transcript: String, allowShort: Boolean = true, defaultLines: Int = DEFAULT_SCROLL_LINES): Int? {
    val normalized = transcript.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()
    val full = SCROLL_COMMAND.find(normalized) ?: SCROLLED_COMMAND.matchEntire(normalized)
    if (full != null) {
        val (firstDirection, firstCount, lastCount, lastDirection) = full.destructured
        val countText = firstCount.ifEmpty { lastCount }
        val count = countText.toIntOrNull()?.takeIf { it > 0 } ?: spokenCounts[countText] ?: return null
        return if (firstDirection == "up" || lastDirection == "up") -count else count
    }
    val short = if (allowShort) SHORT_SCROLL_COMMAND.find(normalized) else null
    return short?.let { if (it.groupValues[1] == "up") -defaultLines else defaultLines }
}

private const val COUNT = "([0-9]+|[a-z]+(?: [a-z]+)?)"
private const val SCROLL_ARGUMENTS = "(?:(up|down) $COUNT lines?|$COUNT lines? (up|down))"
private val SCROLL_COMMAND = Regex("\\bscroll $SCROLL_ARGUMENTS\\b")
// Only accept the inflected form as a standalone command, so narration like
// "I scrolled down two lines" does not become a navigation action.
private val SCROLLED_COMMAND = Regex("scrolled $SCROLL_ARGUMENTS")
private val SHORT_SCROLL_COMMAND = Regex("\\bscroll (up|down)$")

internal class SpeechFollower(
    private val context: Context,
    script: String,
    private val onMatch: (Int) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onScroll: (Int) -> Unit = {},
    // Opt-in observer for deterministic offline evaluation; the app never logs raw speech.
    private val onRecognition: ((String) -> Unit)? = null,
    private val useSherpa: Boolean = true,
    private val preparedModel: SpeechModelLoader? = null,
    private val defaultScrollLines: Int = DEFAULT_SCROLL_LINES,
) {
    private val matcher = ScriptMatcher(script)
    private val diagnostics = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val main = Handler(Looper.getMainLooper())
    // Retain the opening words if recording starts while Zipformer is still preloading.
    private val ring = FloatArray(if (useSherpa) 128_000 else 48_000)
    private var samplesWritten = 0L
    private var resampler = SpeechResampler()
    private val power = context.getSystemService(PowerManager::class.java)
    @Volatile private var stopped = false
    @Volatile private var inputFinished = false
    @Volatile private var revision = 0
    private var audioStart = 0L

    fun start(sampleRate: Int = 48_000) {
        if (sampleRate != 48_000) resampler = SpeechResampler(sampleRate)
        val loader = preparedModel ?: SpeechModelLoader(context, useSherpa)
        if (!loader.execute {
            try {
                follow(loader)
            } finally {
                if (preparedModel == null) loader.close()
            }
        }) status("Speech unavailable: the model was closed.")
    }

    fun stop() {
        stopped = true
    }

    fun finishInput() {
        if (useSherpa) inputFinished = true else stop()
    }

    @Synchronized
    fun seekTo(offset: Int, preserveAudio: Boolean = false) {
        matcher.seekTo(offset)
        resetAudioWindow(if (preserveAudio) audioStart else samplesWritten)
    }

    /** Discard overlapping audio and any decode still running for the old reading position. */
    private fun resetAudioWindow(start: Long = samplesWritten) {
        audioStart = start
        revision++
    }

    @Synchronized
    fun offer(pcm: ShortArray, size: Int) {
        // Only the recognition copy is filtered; recording retains the microphone's sample rate.
        resampler.offer(pcm, size) { sample ->
            ring[(samplesWritten % ring.size).toInt()] = sample
            samplesWritten++
        }
    }

    @Synchronized
    private fun snapshot(after: Long, streaming: Boolean = false): SpeechWindow? {
        val draining = streaming && inputFinished
        val minimum = if (streaming) 1_600 else if (after == 0L) 12_000 else 8_000
        if (!draining && samplesWritten - after < minimum) return null
        val oldest = samplesWritten - ring.size
        val start = if (streaming) maxOf(audioStart, oldest, after) else maxOf(audioStart, oldest)
        val end = if (streaming) minOf(samplesWritten, start + 3_200) else samplesWritten
        val endOfInput = draining && end == samplesWritten
        val size = (end - start).toInt()
        val minimumWindow = if (streaming) 1_600 else 12_000
        if (!endOfInput && size < minimumWindow) return null
        return SpeechWindow(end, FloatArray(size) { ring[((start + it) % ring.size).toInt()] }, revision, endOfInput)
    }

    private fun follow(loader: SpeechModelLoader) {
        if (stopped) return
        val failure = runCatching {
            val model = loader.getOrLoad { status(if (useSherpa) "Loading Sherpa-ONNX…" else "Loading Whisper…") }
            if (stopped) return
            when (model) {
                is LoadedSpeechModel.Zipformer -> followSherpa(model)
                is LoadedSpeechModel.Whisper -> followWhisper(model)
            }
        }.exceptionOrNull()
        if (failure != null) status("Speech unavailable: ${failure.message ?: failure.javaClass.simpleName}")
    }

    private fun followWhisper(model: LoadedSpeechModel.Whisper) {
        status("Listening · ${model.name}")
        var last = 0L
        var pendingShortRevision: Int? = null
        while (!stopped) {
            val window = snapshot(last)
            if (window == null) {
                Thread.sleep(100)
                continue
            }
            val audio = window.samples
            // A slow decode may finish after the speaker pauses. Check every new sample
            // so the end of an utterance is still decoded.
            val recent = minOf(window.end - last, audio.size.toLong()).toInt()
            last = window.end
            fun quietTail(count: Int): Boolean {
                var energy = 0.0
                for (i in audio.size - count until audio.size) energy += audio[i] * audio[i]
                return sqrt(energy / count) < 0.003
            }
            if (quietTail(recent) && pendingShortRevision != window.revision) continue
            val start = System.nanoTime()
            val threads = if (android.os.Build.VERSION.SDK_INT >= 29 &&
                power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) 2 else 3
            val transcript = checkNotNull(model.engine.decode(model.handle, audio, threads)) { "Whisper decoding failed." }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val text = transcript.toString(Charsets.UTF_8)
            // “Scroll up” can be the beginning of “scroll up five lines.” Whisper has no
            // endpoint event, so revisit that short hypothesis after a quarter-second of quiet.
            val allowShort = quietTail(minOf(audio.size, 4_000))
            pendingShortRevision = if (!allowShort && scrollCommandLines(text) != null &&
                scrollCommandLines(text, allowShort = false) == null) window.revision else null
            if (!publish(window, text, elapsedMs, allowShortCommand = allowShort)) {
                last = synchronized(this) { audioStart }
            }
        }
    }

    private fun followSherpa(model: LoadedSpeechModel.Zipformer) {
        val recognizer = model.recognizer
        // Give the feature extractor some silence before the first spoken syllable.
        fun newStream() = recognizer.createStream().also { it.acceptWaveform(FloatArray(3_200), 16_000) }
        var stream = newStream()
        try {
            status("Listening · Zipformer")
            var last = 0L
            var streamRevision = revision
            var lastText = ""
            while (!stopped) {
                val window = snapshot(last, streaming = true)
                if (window == null) {
                    Thread.sleep(30)
                    continue
                }
                if (window.revision != streamRevision || window.end - window.samples.size > last) {
                    stream.release()
                    stream = newStream()
                    streamRevision = window.revision
                    lastText = ""
                }
                val start = System.nanoTime()
                if (window.samples.isNotEmpty()) stream.acceptWaveform(window.samples, 16_000)
                if (window.endOfInput) {
                    // Supply the model's right context even if Stop immediately follows a word.
                    stream.acceptWaveform(FloatArray(12_800), 16_000)
                    stream.inputFinished()
                }
                var decoded = false
                while (!stopped && recognizer.isReady(stream)) {
                    recognizer.decode(stream)
                    decoded = true
                }
                if (decoded || window.endOfInput) {
                    val text = recognizer.getResult(stream).text
                    val endpoint = window.endOfInput || recognizer.isEndpoint(stream)
                    if (text.isNotBlank() && (text != lastText || endpoint)) {
                        val elapsed = (System.nanoTime() - start) / 1_000_000
                        val accepted = publish(window, text, elapsed, allowShortCommand = endpoint, finalized = endpoint)
                        if (!accepted && !window.endOfInput) continue
                    }
                    if (window.endOfInput) break
                    if (endpoint) {
                        recognizer.reset(stream)
                        lastText = ""
                    } else {
                        lastText = text
                    }
                }
                last = window.end
            }
        } finally {
            stream.release()
        }
    }

    @Synchronized
    private fun publish(
        window: SpeechWindow,
        text: String,
        elapsedMs: Long,
        allowShortCommand: Boolean = true,
        finalized: Boolean = false,
    ): Boolean {
        if (window.revision != revision || stopped) return false
        onRecognition?.invoke(text)
        val lines = if (window.endOfInput) null else scrollCommandLines(text, allowShortCommand, defaultScrollLines)
        val offset = if (lines == null) matcher.advance(text, finalized) else null
        if (lines != null) resetAudioWindow(window.end)
        val resultRevision = revision
        if (diagnostics && offset != null) {
            Log.d("CueFlowSpeech", "Matched script offset $offset in ${elapsedMs}ms")
        }
        main.post {
            if (!stopped && revision == resultRevision) {
                if (lines != null) {
                    onScroll(lines)
                    val direction = if (lines < 0) "up" else "down"
                    onStatus("Scrolled $direction ${lineCountLabel(kotlin.math.abs(lines))}")
                } else {
                    if (offset != null) onMatch(offset)
                    val engine = if (useSherpa) "Zipformer" else "Whisper"
                    onStatus("${if (offset == null) "Listening" else "Following"} · $engine · ${elapsedMs} ms")
                }
            }
        }
        return true
    }

    private data class SpeechWindow(val end: Long, val samples: FloatArray, val revision: Int, val endOfInput: Boolean)

    private fun status(text: String) {
        main.post { if (!stopped) onStatus(text) }
    }
}

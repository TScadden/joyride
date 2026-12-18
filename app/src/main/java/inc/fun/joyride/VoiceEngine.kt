package inc.`fun`.joyride

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * Phase 4 voice engines: thin wrappers over sherpa-onnx 2.0.4 (AAR
 * fetched in CI, pinned by SHA-256 — see build workflow). Everything
 * runs on-device from the VoiceStore model dirs; no audio ever leaves
 * the phone. Configs mirror upstream's own model helpers for these
 * exact archives (file names, modelType), so the native side sees the
 * arrangement it was tested with.
 */
private fun asrModelConfig(dir: File) = OnlineModelConfig(
    transducer = OnlineTransducerModelConfig(
        encoder = File(dir, "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx").path,
        decoder = File(dir, "decoder-epoch-99-avg-1-chunk-16-left-128.onnx").path,
        joiner = File(dir, "joiner-epoch-99-avg-1-chunk-16-left-128.onnx").path,
    ),
    tokens = File(dir, "tokens.txt").path,
    numThreads = 2,
    provider = "cpu",
    modelType = "zipformer2",
)

/** Streaming speech-to-text for command dictation. */
class SherpaAsr(context: Context) {
    private val recognizer = OnlineRecognizer(
        assetManager = null,
        config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = asrModelConfig(VoiceStore.dir(context, VoiceCatalog.ASR)),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0.0f),
                rule2 = EndpointRule(true, 1.2f, 0.0f),
                rule3 = EndpointRule(false, 0.0f, 20.0f),
            ),
            enableEndpoint = true,
        ),
    )
    private var stream: OnlineStream? = null

    fun begin() {
        end()
        stream = recognizer.createStream()
    }

    fun feed(samples: FloatArray) {
        val s = stream ?: return
        s.acceptWaveform(samples, 16000)
        while (recognizer.isReady(s)) recognizer.decode(s)
    }

    fun text(): String = stream?.let { recognizer.getResult(it).text.trim() } ?: ""

    fun isEndpoint(): Boolean = stream?.let { recognizer.isEndpoint(it) } ?: false

    /** Flush the tail after the mic closes and return the final text. */
    fun finish(): String {
        val s = stream ?: return ""
        s.inputFinished()
        while (recognizer.isReady(s)) recognizer.decode(s)
        return recognizer.getResult(s).text.trim()
    }

    fun end() {
        stream?.release()
        stream = null
    }

    fun release() {
        end()
        recognizer.release()
    }
}

/**
 * Wake-word spotter for "Rusty". The keyword file (written by
 * VoiceStore at install time) holds the single BPE line for this
 * model's vocabulary. If the KWS model is not installed, the service
 * falls back to matching the ASR transcript with [WakeWord].
 */
class SherpaKws(context: Context) {
    private val dir = VoiceStore.dir(context, VoiceCatalog.KWS)
    private val spotter = KeywordSpotter(
        assetManager = null,
        config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, "encoder-epoch-12-avg-2-chunk-16-left-64.onnx").path,
                    decoder = File(dir, "decoder-epoch-12-avg-2-chunk-16-left-64.onnx").path,
                    joiner = File(dir, "joiner-epoch-12-avg-2-chunk-16-left-64.onnx").path,
                ),
                tokens = File(dir, "tokens.txt").path,
                numThreads = 1,
                provider = "cpu",
                modelType = "zipformer2",
            ),
            keywordsFile = File(dir, "keywords.txt").path,
            keywordsScore = 1.5f,
            keywordsThreshold = 0.25f,
        ),
    )
    private var stream: OnlineStream? = null

    fun begin() {
        end()
        stream = spotter.createStream()
    }

    /** Feed one chunk; true the moment the wake word is spotted. */
    fun feed(samples: FloatArray): Boolean {
        val s = stream ?: return false
        s.acceptWaveform(samples, 16000)
        while (spotter.isReady(s)) spotter.decode(s)
        val keyword = spotter.getResult(s).keyword
        if (keyword.isNotBlank()) {
            spotter.reset(s)
            return true
        }
        return false
    }

    fun end() {
        stream?.release()
        stream = null
    }

    fun release() {
        end()
        spotter.release()
    }
}

/** Kokoro text-to-speech with plain AudioTrack playback. */
class SherpaTts(context: Context) {
    private val dir = VoiceStore.dir(context, VoiceCatalog.TTS)
    private val tts = OfflineTts(
        assetManager = null,
        config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = File(dir, "model.int8.onnx").path,
                    voices = File(dir, "voices.bin").path,
                    tokens = File(dir, "tokens.txt").path,
                    dataDir = File(dir, "espeak-ng-data").path,
                ),
                numThreads = 2,
                provider = "cpu",
            ),
            maxNumSentences = 1,
        ),
    )

    /** Generate and play [text]; blocks until playback finishes. */
    fun speak(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val audio = tts.generate(clean.take(400), sid = 0, speed = 1.0f)
        if (audio.samples.isEmpty()) return
        val rate = audio.sampleRate
        val minBuffer = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setBufferSizeInBytes(maxOf(minBuffer, audio.samples.size * 4))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(audio.samples, 0, audio.samples.size, AudioTrack.WRITE_BLOCKING)
            track.play()
            val waitMs = audio.samples.size * 1000L / rate + 250
            Thread.sleep(waitMs)
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    fun release() = tts.release()
}

package com.aura.assistant.wakeword

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.res.AssetManager
import java.nio.FloatBuffer

/** Streaming frontend used to train the bundled 16 x 96 "Hey Isha" classifier. */
internal class HeyIshaDetector(assets: AssetManager) : AutoCloseable {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SIZE = 1280
        private const val OVERLAP = 480
        private const val BANDS = 32
        private const val MEL_FRAMES = 76
        private const val EMBEDDING_DIM = 96
        private const val EMBEDDING_FRAMES = 16
    }

    private val env = OrtEnvironment.getEnvironment()
    private val sessions = mutableListOf<OrtSession>()
    private val mel: OrtSession
    private val embedding: OrtSession
    private val classifier: OrtSession
    private val input = FloatArray(OVERLAP + FRAME_SIZE)
    private val melHistory = FloatArray(MEL_FRAMES * BANDS) { 1f }
    private val features = FloatArray(EMBEDDING_FRAMES * EMBEDDING_DIM)
    private var featureCount = 0

    init {
        try {
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                fun load(file: String): OrtSession = assets.open("wakeword/$file.onnx").use {
                    env.createSession(it.readBytes(), options).also(sessions::add)
                }
                mel = load("melspectrogram")
                embedding = load("embedding_model")
                classifier = load("hey_isha")
            }
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun process(pcm: ShortArray): Float {
        require(pcm.size == FRAME_SIZE)
        // The training extractor casts signed PCM to float without scaling its amplitude.
        for (i in pcm.indices) input[OVERLAP + i] = pcm[i].toFloat()
        val bands = infer(mel, input, longArrayOf(1, input.size.toLong()))
        input.copyInto(input, 0, FRAME_SIZE, input.size)
        require(bands.size == 8 * BANDS)
        melHistory.copyInto(melHistory, 0, bands.size)
        val tail = melHistory.size - bands.size
        for (i in bands.indices) melHistory[tail + i] = bands[i] / 10f + 2f
        val vector = infer(embedding, melHistory, longArrayOf(1, MEL_FRAMES.toLong(), BANDS.toLong(), 1))
        require(vector.size == EMBEDDING_DIM)
        features.copyInto(features, 0, EMBEDDING_DIM)
        vector.copyInto(features, features.size - EMBEDDING_DIM)
        if (featureCount < EMBEDDING_FRAMES) featureCount++
        if (featureCount < EMBEDDING_FRAMES) return 0f
        return infer(classifier, features, longArrayOf(1, EMBEDDING_FRAMES.toLong(), EMBEDDING_DIM.toLong())).single()
    }

    private fun infer(session: OrtSession, values: FloatArray, shape: LongArray): FloatArray =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(values), shape).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { results ->
                val buffer = (results[0] as OnnxTensor).floatBuffer
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
        }

    override fun close() {
        sessions.asReversed().forEach { it.close() }
        sessions.clear()
    }
}

internal class WakeWordConfirmation {
    private var streak = 0
    private var highStreak = 0

    /**
     * Accepts a wake-word score frame.
     *
     * Thresholds (tuned for LAVA LEX402 physical hardware, Ansh's voice, ambient home/room noise):
     *  - Low-confidence band  (0.72–0.86): requires 4 consecutive voiced frames  (was 3 @ 0.68 → too many false triggers from ambient noise/TV)
     *  - High-confidence band (≥ 0.88):    requires 2 consecutive voiced frames  (was ≥ 0.86, raised to cut TV false fires)
     *
     * [speechRecentlyHeard] must be true (live RMS ≥ 0.030) for BOTH streak types — noise/music
     * that briefly scores above threshold but lacks sustained voiced RMS is rejected.
     */
    fun accepts(score: Float, speechRecentlyHeard: Boolean): Boolean {
        streak     = if (speechRecentlyHeard && score >= 0.72f) streak + 1     else 0
        highStreak = if (speechRecentlyHeard && score >= 0.88f) highStreak + 1 else 0
        return streak >= 4 || highStreak >= 2
    }
}

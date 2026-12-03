package com.music.bitchord.playback

import android.content.Context
import android.util.Log
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Persistent per-track loudness store, keyed by mediaId (`videoId` or local id).
 *
 * Stores each track's loudness offset relative to -14 LUFS (`loudnessDb = lufs + 14.0`,
 * matching YouTube's `audioConfig.loudnessDb` convention: positive values are louder
 * than -14 LUFS and need attenuation; negative values are quieter and need boost).
 *
 * Persisting this map solves the main reason loudness normalization failed for
 * downloaded, cached, and local tracks: [com.music.bitchord.data.innertube.StreamResolver]
 * only held YouTube's figure in RAM for tracks resolved in the current process.
 */
class LoudnessStore(private val fileProvider: () -> File) {

    constructor(context: Context) : this({ File(context.filesDir, FILE_NAME) })

    private val file by lazy(fileProvider)
    private val json = Json { ignoreUnknownKeys = true }
    private val loudnessMap = ConcurrentHashMap<String, Float>()

    @Volatile
    private var loaded = false

    @Volatile
    private var dirty = false

    /** Loads persisted values from disk. Call on a background thread during service startup. */
    fun preload() {
        ensureLoaded()
    }

    /**
     * Stored `loudnessDb` (relative to -14 LUFS) for [trackId], or null when unknown.
     *
     * Audio-thread safe: if [preload] has not completed yet, returns whatever is
     * currently in memory without performing blocking disk IO.
     */
    fun loudnessDbFor(trackId: String): Double? {
        if (trackId.isBlank()) return null
        return loudnessMap[trackId]?.toDouble()
    }

    /**
     * Records [loudnessDb] (relative to -14 LUFS) for [trackId].
     *
     * Ignores out-of-range or tiny delta updates so repeated live refinements do
     * not churn disk IO.
     */
    fun record(trackId: String, loudnessDb: Double) {
        if (trackId.isBlank() || !loudnessDb.isFinite()) return
        val clamped = loudnessDb.coerceIn(MIN_STORED_LOUDNESS_DB, MAX_STORED_LOUDNESS_DB).toFloat()
        val existing = loudnessMap[trackId]
        if (existing != null && abs(existing - clamped) < WORTH_REWRITING_DB) return
        loudnessMap[trackId] = clamped
        dirty = true
    }

    /** Writes pending updates atomically to disk when dirty. Call from an IO dispatcher. */
    fun flush() {
        if (!dirty) return
        dirty = false
        runCatching {
            prune()
            val target = file
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, target.name + ".tmp")
            temporary.writeText(json.encodeToString(SERIALIZER, loudnessMap.toMap()))
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
        }.onFailure {
            Log.w(TAG, "Could not store loudness map", it)
            dirty = true
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            loaded = true
            val target = file
            if (!target.exists()) return
            runCatching {
                val decoded = json.decodeFromString(SERIALIZER, target.readText())
                for ((key, value) in decoded) {
                    if (key.isNotBlank() && value.isFinite()) {
                        // Do not overwrite fresher figures already recorded during startup.
                        loudnessMap.putIfAbsent(key, value)
                    }
                }
            }.onFailure {
                Log.w(TAG, "Discarding unreadable loudness store", it)
                target.delete()
            }
        }
    }

    private fun prune() {
        if (loudnessMap.size <= MAX_ENTRIES) return
        loudnessMap.keys.take(loudnessMap.size - MAX_ENTRIES).forEach(loudnessMap::remove)
    }

    companion object {
        private const val TAG = "BitChordLoudness"
        private const val FILE_NAME = "loudness_lufs.json"

        /** Reference target loudness matching YouTube Music / BS.1770 normalization. */
        const val TARGET_LUFS = -14.0

        private const val MAX_ENTRIES = 5000
        private const val WORTH_REWRITING_DB = 0.25f
        private const val MIN_STORED_LOUDNESS_DB = -36.0
        private const val MAX_STORED_LOUDNESS_DB = 24.0

        private val SERIALIZER = MapSerializer(String.serializer(), Float.serializer())

        /** Converts absolute integrated LUFS (e.g. -9.5) to YouTube-compatible loudnessDb (+4.5). */
        fun lufsToLoudnessDb(integratedLufs: Double): Double = integratedLufs - TARGET_LUFS

        /** Converts YouTube-compatible loudnessDb (+4.5) to absolute integrated LUFS (-9.5). */
        fun loudnessDbToLufs(loudnessDb: Double): Double = TARGET_LUFS + loudnessDb
    }
}

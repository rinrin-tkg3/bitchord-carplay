package com.music.bitchord.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates cold-start network priority so the Home feed (`FEmusic_home`) and
 * its visible thumbnails get the shared [Http.client] and network pipe first.
 *
 * Background startup tasks — especially Wi-Fi-only heavy transfers such as
 * Download recovery, PlaylistSync, DriveBackup, Automix model downloads,
 * AudioCache full-track prefetching, and Library/Liked Music multi-page crawls —
 * await [awaitHomeReady] so opening the app on Wi-Fi never starves Home behind
 * megabytes of background traffic.
 */
object StartupTrafficGate {

    @Volatile
    private var homeReady: CompletableDeferred<Unit> = CompletableDeferred()

    val isHomeReady: Boolean
        get() = homeReady.isCompleted

    /** Called once the initial Home feed request has settled (success or failure). */
    fun markHomeReady() {
        homeReady.complete(Unit)
    }

    /**
     * Suspends until the initial Home feed has settled, or until [maxWaitMs]
     * elapses so background jobs can never stall indefinitely if Home is offline
     * or slow.
     */
    suspend fun awaitHomeReady(maxWaitMs: Long = 5_000L): Boolean {
        val gate = homeReady
        if (gate.isCompleted) return true
        return withTimeoutOrNull(maxWaitMs) { gate.await() } != null
    }

    /** Resets the gate for unit tests or a fresh cold launch simulation. */
    internal fun resetForTest() {
        homeReady = CompletableDeferred()
    }
}

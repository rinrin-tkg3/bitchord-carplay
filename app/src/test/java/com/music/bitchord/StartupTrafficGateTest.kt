package com.music.bitchord

import com.music.bitchord.data.StartupTrafficGate
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupTrafficGateTest {

    @After
    fun tearDown() {
        StartupTrafficGate.resetForTest()
    }

    @Test
    fun `awaitHomeReady unblocks immediately once markHomeReady is called`() = runBlocking {
        StartupTrafficGate.resetForTest()
        assertFalse(StartupTrafficGate.isHomeReady)

        val waiter = async { StartupTrafficGate.awaitHomeReady(maxWaitMs = 2_000L) }
        delay(20L)
        StartupTrafficGate.markHomeReady()

        assertTrue(waiter.await())
        assertTrue(StartupTrafficGate.isHomeReady)
    }

    @Test
    fun `awaitHomeReady returns false after timeout when Home never settles`() = runBlocking {
        StartupTrafficGate.resetForTest()
        assertFalse(StartupTrafficGate.awaitHomeReady(maxWaitMs = 50L))
        assertFalse(StartupTrafficGate.isHomeReady)
    }
}

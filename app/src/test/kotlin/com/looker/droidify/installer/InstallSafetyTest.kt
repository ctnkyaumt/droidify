package com.looker.droidify.installer

import com.looker.droidify.installer.model.InstallState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class InstallSafetyTest {

    @Test
    fun `normal completion returns block result`() = runTest {
        val installed = safeInstall(5.seconds) { InstallState.Installed }
        assertEquals(InstallState.Installed, installed)

        val failedOutcome = safeInstallOutcome(5.seconds) { InstallState.Failed }
        val completed = assertIs<SafeInstallOutcome.Completed>(failedOutcome)
        assertEquals(InstallState.Failed, completed.state)
    }

    @Test
    fun `timeout returns Failed and TimedOut outcome`() = runTest {
        val state = safeInstall(50.milliseconds) {
            delay(10.seconds)
            InstallState.Installed
        }
        assertEquals(InstallState.Failed, state)

        val outcome = safeInstallOutcome(50.milliseconds) {
            delay(10.seconds)
            InstallState.Installed
        }
        assertEquals(SafeInstallOutcome.TimedOut, outcome)
    }

    @Test
    fun `exception returns Failed and Error outcome`() = runTest {
        val state = safeInstall(5.seconds) {
            throw IllegalStateException("installer crashed")
        }
        assertEquals(InstallState.Failed, state)

        val outcome = safeInstallOutcome(5.seconds) {
            throw IllegalStateException("boom")
        }
        val error = assertIs<SafeInstallOutcome.Error>(outcome)
        assertEquals("boom", error.throwable.message)
    }

    @Test
    fun `CancellationException propagates`() = runTest {
        assertFailsWith<CancellationException> {
            safeInstall(5.seconds) {
                throw CancellationException("user cancelled")
            }
        }

        val started = CompletableDeferred<Unit>()
        var cancelledInSafeInstall = false
        val job = launch {
            try {
                safeInstall(5.seconds) {
                    started.complete(Unit)
                    delay(10.seconds)
                    InstallState.Installed
                }
            } catch (e: CancellationException) {
                cancelledInSafeInstall = true
                throw e
            }
        }
        started.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(cancelledInSafeInstall)
    }
}
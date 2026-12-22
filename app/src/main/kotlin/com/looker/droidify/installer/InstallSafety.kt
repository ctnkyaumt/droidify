package com.looker.droidify.installer

import com.looker.droidify.installer.model.InstallState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

internal sealed interface SafeInstallOutcome {
    data class Completed(val state: InstallState) : SafeInstallOutcome
    data object TimedOut : SafeInstallOutcome
    data class Error(val throwable: Throwable) : SafeInstallOutcome
}

/**
 * Runs an install [block] with a hard upper bound and full failure isolation so that a single
 * misbehaving installer backend can never block the install queue forever.
 *
 * Guarantees:
 *  - returns [SafeInstallOutcome.Completed] when the install completes within [timeout],
 *  - returns [SafeInstallOutcome.TimedOut] when the backend never reports a result (timeout),
 *  - returns [SafeInstallOutcome.Error] when the backend throws (IO errors, parsing errors,
 *    PackageInstaller exceptions, etc.),
 *  - re-throws [CancellationException] so structured/cooperative cancellation keeps working
 *    (e.g. the user pressing "Cancel" or the app scope shutting down).
 *
 * This is intentionally free of Android dependencies so it can be unit tested in isolation.
 */
internal suspend fun safeInstallOutcome(
    timeout: Duration,
    block: suspend () -> InstallState,
): SafeInstallOutcome {
    val result = runCatching {
        withTimeoutOrNull(timeout) { block() }
    }
    // A real cancellation must keep propagating; every other failure becomes Error.
    result.exceptionOrNull()?.let { error ->
        if (error is CancellationException) throw error
        return SafeInstallOutcome.Error(error)
    }
    val state = result.getOrNull() ?: return SafeInstallOutcome.TimedOut
    return SafeInstallOutcome.Completed(state)
}

/**
 * Convenience wrapper around [safeInstallOutcome] returning [InstallState.Failed] on timeout
 * or error while preserving [CancellationException] propagation.
 */
internal suspend fun safeInstall(
    timeout: Duration,
    block: suspend () -> InstallState,
): InstallState = when (val outcome = safeInstallOutcome(timeout, block)) {
    is SafeInstallOutcome.Completed -> outcome.state
    SafeInstallOutcome.TimedOut, is SafeInstallOutcome.Error -> InstallState.Failed
}
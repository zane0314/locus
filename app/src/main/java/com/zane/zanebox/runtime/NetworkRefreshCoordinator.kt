package com.zane.zanebox.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class RefreshOutcome {
    SUCCEEDED,
    ALL_FAILED,
    DEFERRED,
    SKIPPED,
}

/**
 * Runs a single transactional commit for network-change latency updates and computes the
 * authoritative [RefreshOutcome] only after the transaction succeeds without throwing.
 *
 * Distinguishes:
 * - Transaction succeeded with >=1 validated positive ping (even if stored ping value was unchanged) -> SUCCEEDED
 * - Transaction succeeded with 0 validated positive pings and >=1 rejected stale positive ping -> DEFERRED
 * - Transaction succeeded with all nodes unreachable -> ALL_FAILED
 * - Transaction threw before commit -> ALL_FAILED (never misreports SUCCEEDED)
 */
internal fun commitNetworkRefreshStatus(
    hasUpdates: Boolean,
    commit: (onValidatedPositive: () -> Unit, onRejectedPositive: () -> Unit) -> Int,
    onChanged: (Int) -> Unit,
    onCommitError: (Throwable) -> Unit = {},
    onCommittedSucceeded: (Int) -> Unit = {},
): RefreshOutcome {
    var validatedSucceeded = 0
    var rejectedSuccess = false
    if (hasUpdates) {
        val changed = try {
            var txValidated = 0
            var txRejected = false
            val count = commit(
                { txValidated++ },
                { txRejected = true },
            )
            validatedSucceeded = txValidated
            rejectedSuccess = txRejected
            count
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            onCommitError(e)
            onCommittedSucceeded(0)
            return RefreshOutcome.ALL_FAILED
        }
        if (changed > 0) onChanged(changed)
    }
    onCommittedSucceeded(validatedSucceeded)
    return when {
        validatedSucceeded > 0 -> RefreshOutcome.SUCCEEDED
        rejectedSuccess -> RefreshOutcome.DEFERRED
        else -> RefreshOutcome.ALL_FAILED
    }
}

/**
 * Determines whether a sampler API failure should be reported as a runtime warning.
 * Errors occurring during core stop, restart (generation change), cancellation, or Clash API
 * teardown are expected transitions and must be silenced.
 */
internal fun shouldReportSamplerError(
    isActive: Boolean,
    sameGeneration: Boolean,
    state: RuntimeState,
    clashApiActive: Boolean,
): Boolean = isActive && sameGeneration && state == RuntimeState.CONNECTED && clashApiActive

/**
 * Runs a transactional status commit for fixed smart-node auto-testing.
 * Returns `true` only when the SQLite transaction succeeded (even if 0 rows changed due to
 * identical values or concurrent node modification), and `false` when the write threw an
 * exception so callers do not advance `lastFixedNodeTestMs`.
 */
internal fun commitFixedSmartNodeStatus(
    commit: () -> Int,
    onChanged: (Int) -> Unit,
    onCommitError: (Throwable) -> Unit = {},
): Boolean {
    val changed = try {
        commit()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        onCommitError(e)
        return false
    }
    if (changed > 0) onChanged(changed)
    return true
}

/**
 * Debounces physical network transitions and runs at most one follow-up retry
 * when the first post-switch latency refresh sees zero reachable nodes or was deferred.
 */
internal class NetworkRefreshCoordinator(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 1500L,
    private val retryDelayMs: Long = 4000L,
    private val lock: Any = Any(),
    private val runRefresh: suspend (Long) -> RefreshOutcome,
) {
    private val activeJobs = LinkedHashSet<Job>()
    private var currentJob: Job? = null
    private var currentEpoch: Long = 0L
    private var lastSignature: String = ""
    private var deferredSignature: String = ""

    fun isEpochActive(epoch: Long): Boolean = synchronized(lock) { epoch == currentEpoch }

    fun reset(initialSignature: String = "") {
        synchronized(lock) {
            currentEpoch++
            currentJob?.cancel()
            currentJob = null
            activeJobs.forEach { it.cancel() }
            lastSignature = initialSignature
            deferredSignature = ""
        }
    }

    private fun launchRefreshLocked(signature: String, delayMs: Long): Job {
        val epoch = ++currentEpoch
        currentJob?.cancel()
        return scope.launch {
            try {
                if (delayMs > 0L) delay(delayMs)
                if (!isEpochActive(epoch)) return@launch
                val outcome = runRefresh(epoch)
                if (isEpochActive(epoch) && (outcome == RefreshOutcome.ALL_FAILED || outcome == RefreshOutcome.DEFERRED)) {
                    if (retryDelayMs > 0L) delay(retryDelayMs)
                    if (isEpochActive(epoch)) runRefresh(epoch)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Runtime owns user-facing error reporting; never crash the background scope.
            }
        }.also { launched ->
            currentJob = launched
            activeJobs.add(launched)
            deferredSignature = ""
        }
    }

    fun onNetworkChanged(signature: String, validated: Boolean) {
        val nextJob: Job? = synchronized(lock) {
            if (!validated || signature.isBlank()) {
                currentEpoch++
                currentJob?.cancel()
                currentJob = null
                lastSignature = ""
                deferredSignature = ""
                return@synchronized null
            }
            if (signature == lastSignature) return@synchronized null
            lastSignature = signature
            launchRefreshLocked(signature, debounceMs)
        }
        nextJob?.invokeOnCompletion {
            synchronized(lock) {
                activeJobs.remove(nextJob)
                if (currentJob === nextJob) currentJob = null
            }
        }
    }

    suspend fun suspendAndDefer() {
        val snapshot = synchronized(lock) {
            val pending = currentJob != null || activeJobs.isNotEmpty()
            if (pending && lastSignature.isNotBlank()) {
                deferredSignature = lastSignature
            }
            currentEpoch++
            currentJob?.cancel()
            currentJob = null
            activeJobs.forEach { it.cancel() }
            activeJobs.toList()
        }
        snapshot.forEach { it.join() }
    }

    fun resumeIfDeferred() {
        val nextJob: Job? = synchronized(lock) {
            val sig = deferredSignature
            if (sig.isBlank() || sig != lastSignature || currentJob != null) {
                return@synchronized null
            }
            launchRefreshLocked(sig, debounceMs)
        }
        nextJob?.invokeOnCompletion {
            synchronized(lock) {
                activeJobs.remove(nextJob)
                if (currentJob === nextJob) currentJob = null
            }
        }
    }

    fun cancel() {
        synchronized(lock) {
            currentEpoch++
            currentJob?.cancel()
            currentJob = null
            activeJobs.forEach { it.cancel() }
            deferredSignature = ""
        }
    }

    suspend fun cancelAndJoin() {
        val snapshot = synchronized(lock) {
            currentEpoch++
            currentJob?.cancel()
            currentJob = null
            activeJobs.forEach { it.cancel() }
            deferredSignature = ""
            activeJobs.toList()
        }
        snapshot.forEach { it.join() }
    }
}

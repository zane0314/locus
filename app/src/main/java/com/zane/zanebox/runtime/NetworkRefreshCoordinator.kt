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

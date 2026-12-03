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

    fun isEpochActive(epoch: Long): Boolean = synchronized(lock) { epoch == currentEpoch }

    fun reset(initialSignature: String = "") {
        synchronized(lock) {
            currentEpoch++
            currentJob?.cancel()
            currentJob = null
            activeJobs.forEach { it.cancel() }
            lastSignature = initialSignature
        }
    }

    fun onNetworkChanged(signature: String, validated: Boolean) {
        val nextJob: Job? = synchronized(lock) {
            if (!validated || signature.isBlank()) {
                currentEpoch++
                currentJob?.cancel()
                currentJob = null
                lastSignature = ""
                return@synchronized null
            }
            if (signature == lastSignature) return@synchronized null
            lastSignature = signature
            val epoch = ++currentEpoch
            currentJob?.cancel()
            scope.launch {
                try {
                    if (debounceMs > 0L) delay(debounceMs)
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
            }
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
        }
    }

    suspend fun cancelAndJoin() {
        val snapshot = synchronized(lock) {
            currentEpoch++
            currentJob?.cancel()
            currentJob = null
            activeJobs.forEach { it.cancel() }
            activeJobs.toList()
        }
        snapshot.forEach { it.join() }
    }
}

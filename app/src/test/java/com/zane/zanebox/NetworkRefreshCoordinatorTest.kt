package com.zane.zanebox

import com.zane.zanebox.runtime.NetworkRefreshCoordinator
import com.zane.zanebox.runtime.RefreshOutcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class NetworkRefreshCoordinatorTest {
    @Test
    fun rapidNetworkSwitchesDebounceToSingleRefresh() = runBlocking {
        val runs = AtomicInteger(0)
        val coordinator = NetworkRefreshCoordinator(this, debounceMs = 40L, retryDelayMs = 40L) { _ ->
            runs.incrementAndGet()
            RefreshOutcome.SUCCEEDED
        }
        coordinator.onNetworkChanged("1|wlan0|1.1.1.1", validated = true)
        delay(10)
        coordinator.onNetworkChanged("2|rmnet0|8.8.8.8", validated = true)
        delay(10)
        coordinator.onNetworkChanged("3|wlan0|1.1.1.1", validated = true)
        delay(120)
        assertEquals(1, runs.get())
        coordinator.cancel()
    }

    @Test
    fun allFailedFirstRoundRetriesOnceAndStops() = runBlocking {
        val runs = AtomicInteger(0)
        val coordinator = NetworkRefreshCoordinator(this, debounceMs = 20L, retryDelayMs = 30L) { _ ->
            runs.incrementAndGet()
            RefreshOutcome.ALL_FAILED
        }
        coordinator.onNetworkChanged("10|rmnet0|8.8.8.8", validated = true)
        delay(140)
        assertEquals(2, runs.get())
        coordinator.cancel()
    }

    @Test
    fun losingValidationClearsDedupSoSameNetworkRevalidatingRefreshes() = runBlocking {
        val runs = AtomicInteger(0)
        val coordinator = NetworkRefreshCoordinator(this, debounceMs = 25L, retryDelayMs = 30L) { _ ->
            runs.incrementAndGet()
            RefreshOutcome.SUCCEEDED
        }
        coordinator.onNetworkChanged("11|wlan0|1.1.1.1", validated = true)
        delay(10)
        coordinator.onNetworkChanged("", validated = false)
        delay(40)
        assertEquals(0, runs.get())
        coordinator.onNetworkChanged("11|wlan0|1.1.1.1", validated = true)
        delay(70)
        assertEquals(1, runs.get())
        coordinator.cancel()
    }

    @Test
    fun deferredRoundRetriesOnce() = runBlocking {
        val runs = AtomicInteger(0)
        val coordinator = NetworkRefreshCoordinator(this, debounceMs = 20L, retryDelayMs = 30L) { _ ->
            if (runs.incrementAndGet() == 1) RefreshOutcome.DEFERRED else RefreshOutcome.SUCCEEDED
        }
        coordinator.onNetworkChanged("12|wlan0|1.1.1.1", validated = true)
        delay(140)
        assertEquals(2, runs.get())
        coordinator.cancel()
    }

    @Test
    fun manualTestDuringDebounceSuspendsAndResumesPendingNetworkRefresh() = runBlocking {
        val runs = AtomicInteger(0)
        val coordinator = NetworkRefreshCoordinator(this, debounceMs = 40L, retryDelayMs = 40L) { _ ->
            runs.incrementAndGet()
            RefreshOutcome.SUCCEEDED
        }
        coordinator.onNetworkChanged("13|wlan0|1.1.1.1", validated = true)
        delay(15)
        coordinator.suspendAndDefer()
        delay(70)
        assertEquals(0, runs.get())
        coordinator.resumeIfDeferred()
        delay(90)
        assertEquals(1, runs.get())
        coordinator.cancel()
    }
}

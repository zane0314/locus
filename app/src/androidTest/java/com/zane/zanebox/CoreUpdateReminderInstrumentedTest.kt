package com.zane.zanebox

import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.core.CoreReleaseSpec
import com.zane.zanebox.core.CoreSlotStore
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.data.AppData
import com.zane.zanebox.data.Group
import com.zane.zanebox.data.Node
import com.zane.zanebox.ui.AppViewModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class CoreUpdateReminderInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val vm get() = ViewModelProvider(compose.activity)[AppViewModel::class.java]
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class LocalManifestServer(
        private val routes: Map<String, ByteArray>,
    ) : AutoCloseable {
        val requestedPaths = CopyOnWriteArrayList<String>()
        private val running = AtomicBoolean(true)
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort

        private val thread = Thread {
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val firstLine = reader.readLine().orEmpty()
                        val path = firstLine.split(' ').getOrNull(1).orEmpty()
                        requestedPaths.add(path)
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val body = routes[path]
                        val out = s.getOutputStream()
                        if (body != null) {
                            val header = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.UTF_8))
                            out.write(body)
                        } else {
                            val header = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.UTF_8))
                        }
                        out.flush()
                    }
                } catch (_: Throwable) {
                    // Ignore client reset
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun url(path: String): String = "http://127.0.0.1:$port$path"

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1000) }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun readDrillFile(argKey: String): ByteArray {
        val path = InstrumentationRegistry.getArguments().getString(argKey)
            ?: throw AssertionError("Missing instrumentation arg: $argKey (run via tests/verify_208_core_reminder.sh)")
        val file = File(path)
        assertTrue("Missing drill file $path", file.isFile)
        return file.readBytes()
    }

    private fun installActiveSlot(slotStore: CoreSlotStore, kind: String, version: String) {
        val soName = when (kind) {
            MultiCorePlanner.CORE_SING_BOX -> "liblocus_singbox.so"
            MultiCorePlanner.CORE_XRAY -> "libextra_xray.so"
            else -> "libextra_mihomo.so"
        }
        val payload = "$kind-$version-active-slot-payload".toByteArray(Charsets.UTF_8)
        val tmp = File(context.cacheDir, "test-$kind-$version.so").apply { writeBytes(payload) }
        val spec = CoreReleaseSpec(
            kind = kind,
            coreVersion = version,
            upstreamVersion = version,
            abiVersion = 1,
            minAppVersionCode = 1,
            soName = soName,
            assetName = "$kind.so.xz",
            compressedSha256 = sha256Hex(payload),
            compressedBytes = payload.size.toLong(),
            soSha256 = sha256Hex(payload),
            soBytes = payload.size.toLong(),
            releaseNotes = "",
            urls = listOf("http://127.0.0.1:1/$kind.so.xz"),
        )
        slotStore.stageToInactiveSlot(kind, tmp, spec, requireElf16k = false)
        slotStore.commitPendingSlot(kind)
    }

    private fun resetCoreStorage() {
        val coresDir = ExtraCoreManager.coresDir(context)
        coresDir.deleteRecursively()
        coresDir.mkdirs()
        vm.coreUpdater.restoreCachedManifest()
    }

    private fun waitUntil(timeoutMs: Long = 15_000L, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > deadline) {
                throw AssertionError("Condition not met within ${timeoutMs}ms")
            }
            Thread.sleep(50)
        }
    }

    private fun seedBaseAppData(skin: String = "linear") {
        val outbound = """{"type":"socks","server":"127.0.0.1","server_port":9}"""
        val data = AppData(
            nodes = listOf(
                Node(1, 1, "验收节点 01", outbound, order = 0),
                Node(2, 1, "验收节点 02", outbound, order = 1),
            ),
            groups = listOf(Group(1, "验收分组")),
            settings = mapOf(
                "appLanguage" to "zh-CN",
                "selectedNodeId" to "1",
                "browseGroupId" to "1",
                "uiSkin" to skin,
                "autoTestSelectedNode" to "false",
            ),
        )
        compose.runOnIdle { vm.edit { data } }
        compose.waitUntil(15_000) { !vm.busy.value && vm.data.value.nodes.size == 2 && vm.data.value.setting("uiSkin") == skin }
    }

    @Test
    fun homeAndSettingsBannerDisplayNavigateDismissRestartReappearAndClear() {
        resetCoreStorage()
        seedBaseAppData("linear")

        val server = LocalManifestServer(
            routes = mapOf(
                "/sb-latest/cores-manifest.json" to readDrillFile("manifestSbLatest"),
                "/sb-latest/cores-manifest.json.sig" to readDrillFile("manifestSbLatestSig"),
                "/v1/cores-manifest.json" to readDrillFile("manifestV1"),
                "/v1/cores-manifest.json.sig" to readDrillFile("manifestV1Sig"),
                "/v2/cores-manifest.json" to readDrillFile("manifestV2"),
                "/v2/cores-manifest.json.sig" to readDrillFile("manifestV2Sig"),
            ),
        )
        try {
            // A) Only builtin sing-box (1.14.10), remote sing-box is also 1.14.10, Xray/mihomo have updates -> both banners hidden
            compose.runOnIdle { vm.setting("coreManifestUrl", server.url("/sb-latest/cores-manifest.json")) }
            compose.waitUntil(10_000) { vm.data.value.setting("coreManifestUrl").contains("/sb-latest/") }
            compose.runOnIdle { vm.checkCoreUpdates() }
            waitUntil { vm.coreUpdater.currentManifest()?.manifestSeq == 2026122051L }
            compose.waitForIdle()
            compose.onNodeWithTag("home_core_update_banner").assertDoesNotExist()
            compose.onNodeWithTag("tab_2").performClick()
            compose.onNodeWithTag("settings_core_update_banner").assertDoesNotExist()
            compose.onNodeWithTag("home_tab").performClick()

            // B) Install valid active Xray (26.11.09), keep mihomo uninstalled -> remote v1 has all 3 newer -> show only 2 (sing-box + Xray)
            installActiveSlot(vm.coreUpdater.slotStore, MultiCorePlanner.CORE_XRAY, "26.11.09")
            compose.runOnIdle { vm.setting("coreManifestUrl", server.url("/v1/cores-manifest.json")) }
            compose.waitUntil(10_000) { vm.data.value.setting("coreManifestUrl").contains("/v1/") }
            compose.runOnIdle { vm.checkCoreUpdates() }
            waitUntil { vm.coreUpdateReminder.value.updatable.map { it.kind } == listOf("sing-box", "xray") }
            compose.waitForIdle()

            // Verify Home compact banner + height + jump to core management
            compose.onNodeWithTag("home_core_update_banner").assertIsDisplayed()
            compose.onNodeWithText("2 个内核有新版本").assertIsDisplayed()
            val homeBounds = compose.onNodeWithTag("home_core_update_banner").fetchSemanticsNode().boundsInRoot
            val density = compose.density.density
            val heightDp = (homeBounds.bottom - homeBounds.top) / density
            assertTrue("Expected compact home banner ~40-44dp, got ${heightDp}dp", heightDp in 38f..46f)

            compose.onNodeWithTag("home_core_update_view").performClick()
            compose.waitForIdle()
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithTag("core_check_updates").assertIsDisplayed(); true }.getOrDefault(false)
            }
            compose.onNodeWithTag("page_back").performClick()

            // Verify Settings persistent detailed banner + jump to core management
            compose.onNodeWithTag("tab_2").performClick()
            compose.onNodeWithTag("settings_core_update_banner").assertIsDisplayed()
            compose.onNodeWithText("2 个内核可更新").assertIsDisplayed()
            compose.onNodeWithTag("settings_core_update_item_sing-box").assertIsDisplayed()
            compose.onNodeWithTag("settings_core_update_item_xray").assertIsDisplayed()
            compose.onNodeWithTag("settings_core_update_item_mihomo").assertDoesNotExist()
            compose.onNodeWithTag("settings_core_update_action").performClick()
            compose.waitForIdle()
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithTag("core_check_updates").assertIsDisplayed(); true }.getOrDefault(false)
            }
            compose.onNodeWithTag("page_back").performClick()

            // C) Dismiss on Home -> hides Home only, Settings stays visible, persists across activity recreate
            compose.onNodeWithTag("home_tab").performClick()
            compose.onNodeWithTag("home_core_update_dismiss").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("home_core_update_banner").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("tab_2").performClick()
            compose.onNodeWithTag("settings_core_update_banner").assertIsDisplayed()

            compose.onNodeWithTag("home_tab").performClick()
            compose.runOnUiThread { compose.activity.recreate() }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("white_connection_card").fetchSemanticsNodes().isNotEmpty() }
            vm.coreUpdater.restoreCachedManifest()
            compose.waitForIdle()
            compose.onNodeWithTag("home_core_update_banner").assertDoesNotExist()
            compose.onNodeWithTag("tab_2").performClick()
            compose.onNodeWithTag("settings_core_update_banner").assertIsDisplayed()

            // D) New version arrives (v2: sing-box 1.14.12-locus.1) -> Home banner reappears!
            compose.onNodeWithTag("home_tab").performClick()
            compose.runOnIdle { vm.setting("coreManifestUrl", server.url("/v2/cores-manifest.json")) }
            compose.waitUntil(10_000) { vm.data.value.setting("coreManifestUrl").contains("/v2/") }
            compose.runOnIdle { vm.checkCoreUpdates() }
            waitUntil { vm.coreUpdater.currentManifest()?.manifestSeq == 2026122053L }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("home_core_update_banner").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("home_core_update_banner").assertIsDisplayed()

            // E) Delete Xray -> only sing-box left; activate sing-box 1.14.12-locus.1 -> both banners vanish!
            vm.coreUpdater.slotStore.resetToBuiltin(MultiCorePlanner.CORE_XRAY)
            vm.extraCores.refreshStatuses()
            vm.coreUpdater.refreshStatuses()
            waitUntil { vm.coreUpdateReminder.value.updatable.map { it.kind } == listOf("sing-box") }
            compose.waitForIdle()
            compose.onNodeWithText("sing-box 有新版本").assertIsDisplayed()

            installActiveSlot(vm.coreUpdater.slotStore, MultiCorePlanner.CORE_SING_BOX, "1.14.12-locus.1")
            vm.coreUpdater.refreshStatuses()
            waitUntil { vm.coreUpdateReminder.value.updatable.isEmpty() }
            compose.waitForIdle()
            compose.onNodeWithTag("home_core_update_banner").assertDoesNotExist()
            compose.onNodeWithTag("tab_2").performClick()
            compose.onNodeWithTag("settings_core_update_banner").assertDoesNotExist()

            // Verify ZERO unexpected .so.xz downloads occurred
            val extraDownloads = server.requestedPaths.filter { it.endsWith(".so.xz") || it.endsWith(".so") }
            assertTrue("Unexpected core download requests: $extraDownloads", extraDownloads.isEmpty())
            assertTrue("Expected manifest requests", server.requestedPaths.any { it.endsWith("cores-manifest.json") })

            // Verify UI process never loaded any proxy core library
            val maps = File("/proc/self/maps").readText()
            assertFalse("UI process must never map liblocus_singbox.so", maps.contains("liblocus_singbox.so"))
            assertFalse("UI process must never map libextra_xray.so", maps.contains("libextra_xray.so"))
            assertFalse("UI process must never map libextra_mihomo.so", maps.contains("libextra_mihomo.so"))
        } finally {
            server.close()
        }
    }

    @Test
    fun nineSkinsRenderBothBannersWithinBoundsWithoutOverlap() {
        resetCoreStorage()
        seedBaseAppData("linear")
        installActiveSlot(vm.coreUpdater.slotStore, MultiCorePlanner.CORE_XRAY, "26.11.09")

        val server = LocalManifestServer(
            routes = mapOf(
                "/v1/cores-manifest.json" to readDrillFile("manifestV1"),
                "/v1/cores-manifest.json.sig" to readDrillFile("manifestV1Sig"),
            ),
        )
        try {
            compose.runOnIdle { vm.setting("coreManifestUrl", server.url("/v1/cores-manifest.json")) }
            compose.waitUntil(10_000) { vm.data.value.setting("coreManifestUrl").contains("/v1/") }
            compose.runOnIdle { vm.checkCoreUpdates() }
            waitUntil { vm.coreUpdateReminder.value.updatable.size == 2 }

            val screenWidthPx = context.resources.displayMetrics.widthPixels.toFloat()
            val density = compose.density.density
            val allSkins = listOf("prism", "linear", "claude", "supabase", "miro", "soot", "raycast", "vercel", "apple")

            for (skin in allSkins) {
                compose.runOnIdle { vm.setting("uiSkin", skin) }
                compose.waitUntil(10_000) { vm.data.value.setting("uiSkin") == skin && !vm.busy.value }
                compose.waitForIdle()

                // Home banner check
                compose.onNodeWithTag("home_core_update_banner").assertIsDisplayed()
                compose.onNodeWithTag("home_core_update_view").assertIsDisplayed()
                compose.onNodeWithTag("home_core_update_dismiss").assertIsDisplayed()
                val homeRect = compose.onNodeWithTag("home_core_update_banner").fetchSemanticsNode().boundsInRoot
                val homeHeightDp = (homeRect.bottom - homeRect.top) / density
                assertTrue("[$skin] home banner height=${homeHeightDp}dp out of 38..46dp", homeHeightDp in 38f..46f)
                assertTrue("[$skin] home banner exceeds screen width", homeRect.right <= screenWidthPx + 2f)

                // Settings banner check
                compose.onNodeWithTag("tab_2").performClick()
                compose.onNodeWithTag("settings_core_update_banner").assertIsDisplayed()
                compose.onNodeWithTag("settings_core_update_action").assertIsDisplayed()
                compose.onNodeWithTag("settings_core_update_item_sing-box").assertIsDisplayed()
                compose.onNodeWithTag("settings_core_update_item_xray").assertIsDisplayed()
                val settingsRect = compose.onNodeWithTag("settings_core_update_banner").fetchSemanticsNode().boundsInRoot
                assertTrue("[$skin] settings banner exceeds screen width", settingsRect.right <= screenWidthPx + 2f)

                // Return to Home
                if (skin == "prism") {
                    compose.onNodeWithTag("main_back").performClick()
                } else {
                    compose.onNodeWithTag("home_tab").performClick()
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun singBoxRealRestartCommitsPendingSlotAndAutoClearsBanners() {
        resetCoreStorage()
        seedBaseAppData("linear")

        val server = LocalManifestServer(
            routes = mapOf(
                "/v1/cores-manifest.json" to readDrillFile("manifestV1"),
                "/v1/cores-manifest.json.sig" to readDrillFile("manifestV1Sig"),
            ),
        )
        try {
            // 1) Check updates -> builtin 1.14.10 vs remote 1.14.11-locus.1 -> both banners visible
            compose.runOnIdle { vm.setting("coreManifestUrl", server.url("/v1/cores-manifest.json")) }
            compose.waitUntil(10_000) { vm.data.value.setting("coreManifestUrl").contains("/v1/") }
            compose.runOnIdle { vm.checkCoreUpdates() }
            waitUntil { vm.coreUpdateReminder.value.updatable.map { it.kind } == listOf("sing-box") }
            compose.waitForIdle()
            compose.onNodeWithTag("home_core_update_banner").assertIsDisplayed()

            // 2) Record current :bg PID before restart
            vm.service.queryCoreInfo()
            waitUntil { vm.liveCoreInfo.value.isNotBlank() && org.json.JSONObject(vm.liveCoreInfo.value).optInt("pid", 0) > 0 }
            val oldPid = org.json.JSONObject(vm.liveCoreInfo.value).getInt("pid")

            // 3) Stage real AArch64 16 KiB liblocus_singbox.so into pendingSlot as 1.14.11-locus.1
            val builtinSo = File(context.applicationInfo.nativeLibraryDir, "liblocus_singbox.so")
            assertTrue("Missing builtin liblocus_singbox.so", builtinSo.isFile)
            val stagedCopy = File(context.cacheDir, "staged-singbox-test.so")
            builtinSo.copyTo(stagedCopy, overwrite = true)
            val soSha = sha256Hex(stagedCopy.readBytes())
            val spec = CoreReleaseSpec(
                kind = MultiCorePlanner.CORE_SING_BOX,
                coreVersion = "1.14.11-locus.1",
                upstreamVersion = "1.14.11",
                abiVersion = 1,
                minAppVersionCode = 1,
                soName = "liblocus_singbox.so",
                assetName = "locus-core-singbox-arm64-v8a.so.xz",
                compressedSha256 = soSha,
                compressedBytes = stagedCopy.length(),
                soSha256 = soSha,
                soBytes = stagedCopy.length(),
                releaseNotes = "Real restart test",
                urls = listOf("http://127.0.0.1:1/singbox.so.xz"),
            )
            vm.coreUpdater.slotStore.stageToInactiveSlot(
                kind = MultiCorePlanner.CORE_SING_BOX,
                stagedSo = stagedCopy,
                spec = spec,
                requireElf16k = true,
            )
            // Before restart, pendingSlot is NOT active yet -> banner still visible
            vm.coreUpdater.refreshStatuses()
            compose.waitForIdle()
            compose.onNodeWithTag("home_core_update_banner").assertIsDisplayed()

            // 4) Trigger real :bg restart (NO manual refreshStatuses() call!)
            vm.service.restartBgProcess()

            // Wait for rebind + new :bg PID + EXTERNAL_SLOT committed automatically
            waitUntil(25_000L) {
                val raw = vm.liveCoreInfo.value
                if (raw.isBlank()) return@waitUntil false
                val obj = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return@waitUntil false
                val newPid = obj.optInt("pid", 0)
                newPid > 0 && newPid != oldPid && obj.optString("source") == "EXTERNAL_SLOT"
            }
            val slotState = vm.coreUpdater.slotStore.readState(MultiCorePlanner.CORE_SING_BOX)
            assertNotNull("pendingSlot should be promoted to activeSlot", slotState.activeSlot)
            assertNull("pendingSlot should be cleared after commit", slotState.pendingSlot)
            assertEquals("1.14.11-locus.1", slotState.activeVersion)

            // 5) Both Home and Settings banners must disappear automatically without manual refresh
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("home_core_update_banner").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("tab_2").performClick()
            compose.onNodeWithTag("settings_core_update_banner").assertDoesNotExist()
        } finally {
            server.close()
        }
    }
}

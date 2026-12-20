package com.zane.zanebox.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

data class CoreSlotState(
    val activeSlot: String? = null,
    val activeVersion: String = "",
    val activeUpstreamVersion: String = "",
    val activeSha256: String = "",
    val activeSoName: String = "",
    val activeSoBytes: Long = 0L,
    val previousSlot: String? = null,
    val previousVersion: String = "",
    val previousUpstreamVersion: String = "",
    val previousSha256: String = "",
    val previousSoName: String = "",
    val previousSoBytes: Long = 0L,
    val pendingSlot: String? = null,
    val pendingVersion: String = "",
    val pendingUpstreamVersion: String = "",
    val pendingSha256: String = "",
    val pendingSoName: String = "",
    val pendingSoBytes: Long = 0L,
    val pendingBootAttempts: Int = 0,
    val blockedVersions: Set<String> = emptySet(),
    val lastRollbackReason: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("activeSlot", activeSlot ?: JSONObject.NULL)
        .put("activeVersion", activeVersion)
        .put("activeUpstreamVersion", activeUpstreamVersion)
        .put("activeSha256", activeSha256)
        .put("activeSoName", activeSoName)
        .put("activeSoBytes", activeSoBytes)
        .put("previousSlot", previousSlot ?: JSONObject.NULL)
        .put("previousVersion", previousVersion)
        .put("previousUpstreamVersion", previousUpstreamVersion)
        .put("previousSha256", previousSha256)
        .put("previousSoName", previousSoName)
        .put("previousSoBytes", previousSoBytes)
        .put("pendingSlot", pendingSlot ?: JSONObject.NULL)
        .put("pendingVersion", pendingVersion)
        .put("pendingUpstreamVersion", pendingUpstreamVersion)
        .put("pendingSha256", pendingSha256)
        .put("pendingSoName", pendingSoName)
        .put("pendingSoBytes", pendingSoBytes)
        .put("pendingBootAttempts", pendingBootAttempts)
        .put("blockedVersions", JSONArray(blockedVersions.sorted()))
        .put("lastRollbackReason", lastRollbackReason)

    companion object {
        fun fromJson(obj: JSONObject): CoreSlotState {
            val blockedArr = obj.optJSONArray("blockedVersions") ?: JSONArray()
            val blocked = LinkedHashSet<String>()
            for (i in 0 until blockedArr.length()) {
                val v = blockedArr.optString(i).trim()
                if (v.isNotEmpty()) blocked.add(v)
            }
            fun optNullStr(key: String): String? =
                if (obj.isNull(key)) null else obj.optString(key, "").trim().ifEmpty { null }
            val activeVer = obj.optString("activeVersion", "")
            val prevVer = obj.optString("previousVersion", "")
            val pendingVer = obj.optString("pendingVersion", "")
            return CoreSlotState(
                activeSlot = optNullStr("activeSlot"),
                activeVersion = activeVer,
                activeUpstreamVersion = obj.optString("activeUpstreamVersion", "").ifBlank { activeVer },
                activeSha256 = obj.optString("activeSha256", ""),
                activeSoName = obj.optString("activeSoName", ""),
                activeSoBytes = obj.optLong("activeSoBytes", 0L),
                previousSlot = optNullStr("previousSlot"),
                previousVersion = prevVer,
                previousUpstreamVersion = obj.optString("previousUpstreamVersion", "").ifBlank { prevVer },
                previousSha256 = obj.optString("previousSha256", ""),
                previousSoName = obj.optString("previousSoName", ""),
                previousSoBytes = obj.optLong("previousSoBytes", 0L),
                pendingSlot = optNullStr("pendingSlot"),
                pendingVersion = pendingVer,
                pendingUpstreamVersion = obj.optString("pendingUpstreamVersion", "").ifBlank { pendingVer },
                pendingSha256 = obj.optString("pendingSha256", ""),
                pendingSoName = obj.optString("pendingSoName", ""),
                pendingSoBytes = obj.optLong("pendingSoBytes", 0L),
                pendingBootAttempts = obj.optInt("pendingBootAttempts", 0),
                blockedVersions = blocked,
                lastRollbackReason = obj.optString("lastRollbackReason", ""),
            )
        }
    }
}

data class ResolvedCoreLoadCandidate(
    val file: File,
    val slot: String,
    val version: String,
    val sha256: String,
    val isPending: Boolean,
    val expectedRuntimeVersion: String = version,
)

data class PersistedManifestCache(
    val manifestBytes: ByteArray,
    val signature: String,
    val checkedAtMs: Long,
    val lastAttemptAtMs: Long,
)

/**
 * Manages A/B dual-slot storage (`filesDir/cores/<kind>/{slot_a,slot_b,state.json}`),
 * `manifestSeq` persistence, ELF AArch64 + 16 KiB PT_LOAD verification, crash-loop
 * `pendingBootAttempts` tracking, and automatic rollback to previous slot or builtin fallback.
 */
class CoreSlotStore(private val rootDir: File) {
    companion object {
        const val SLOT_A = "slot_a"
        const val SLOT_B = "slot_b"
        private const val ELF_MAGIC_0: Byte = 0x7F
        private const val ELF_CLASS_64: Byte = 2
        private const val ELF_DATA_LSB: Byte = 1
        private const val EM_AARCH64 = 183
        private const val PT_LOAD = 1
        private const val ALIGN_16K = 16384L

        fun inactiveSlot(activeSlot: String?): String =
            if (activeSlot == SLOT_A) SLOT_B else SLOT_A

        /**
         * Verifies that [soFile] is a valid 64-bit little-endian AArch64 ELF shared object
         * whose every `PT_LOAD` program header has `p_align >= 16384` (Android 15 16 KiB page rule).
         */
        fun verifyElfArm6416k(soFile: File): String? {
            if (!soFile.isFile || soFile.length() < 64L) {
                return "ELF 文件过小或不存在"
            }
            return try {
                RandomAccessFile(soFile, "r").use { raf ->
                    val ehdr = ByteArray(64)
                    raf.readFully(ehdr)
                    if (ehdr[0] != ELF_MAGIC_0 || ehdr[1] != 'E'.code.toByte() ||
                        ehdr[2] != 'L'.code.toByte() || ehdr[3] != 'F'.code.toByte()
                    ) {
                        return "无效的 ELF 魔数"
                    }
                    if (ehdr[4] != ELF_CLASS_64 || ehdr[5] != ELF_DATA_LSB) {
                        return "非 64 位小端 ELF"
                    }
                    val bb = ByteBuffer.wrap(ehdr).order(ByteOrder.LITTLE_ENDIAN)
                    val eMachine = bb.getShort(18).toInt() and 0xFFFF
                    if (eMachine != EM_AARCH64) {
                        return "ELF 架构非 AArch64 (machine=$eMachine)"
                    }
                    val ePhoff = bb.getLong(32)
                    val ePhentsize = bb.getShort(54).toInt() and 0xFFFF
                    val ePhnum = bb.getShort(56).toInt() and 0xFFFF
                    if (ePhoff <= 0L || ePhentsize < 56 || ePhnum <= 0 || ePhnum > 128) {
                        return "ELF Program Header 表无效"
                    }
                    val tableBytes = ePhentsize.toLong() * ePhnum.toLong()
                    if (ePhoff + tableBytes > soFile.length()) {
                        return "ELF Program Header 超出文件边界"
                    }
                    var loadCount = 0
                    val phBuf = ByteArray(ePhentsize)
                    for (i in 0 until ePhnum) {
                        raf.seek(ePhoff + i.toLong() * ePhentsize.toLong())
                        raf.readFully(phBuf)
                        val pbb = ByteBuffer.wrap(phBuf).order(ByteOrder.LITTLE_ENDIAN)
                        val pType = pbb.getInt(0)
                        if (pType == PT_LOAD) {
                            loadCount++
                            val pAlign = pbb.getLong(48)
                            if (pAlign < ALIGN_16K || (pAlign % ALIGN_16K) != 0L) {
                                return "ELF PT_LOAD 未按 16 KiB 对齐 (align=$pAlign)"
                            }
                        }
                    }
                    if (loadCount == 0) {
                        return "ELF 缺少 PT_LOAD 段"
                    }
                    null
                }
            } catch (e: Exception) {
                "ELF 校验失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun kindDir(kind: String): File = File(rootDir, kind.lowercase(Locale.ROOT))
    private fun stateFile(kind: String): File = File(kindDir(kind), "state.json")
    private fun manifestStateFile(): File = File(rootDir, "manifest_state.json")
    private fun manifestCacheFile(): File = File(rootDir, "manifest_cache.json")
    private fun reminderStateFile(): File = File(rootDir, "update_reminder_state.json")

    fun slotFile(kind: String, slot: String, soName: String): File =
        File(File(kindDir(kind), slot), soName)

    @Synchronized
    fun readState(kind: String): CoreSlotState {
        val file = stateFile(kind)
        if (!file.isFile) return CoreSlotState()
        return runCatching {
            CoreSlotState.fromJson(JSONObject(file.readText(Charsets.UTF_8)))
        }.getOrDefault(CoreSlotState())
    }

    @Synchronized
    fun writeState(kind: String, state: CoreSlotState) {
        val dir = kindDir(kind)
        if (!dir.exists()) check(dir.mkdirs() || dir.isDirectory) { "无法创建内核槽位目录" }
        writeAtomicJson(stateFile(kind), state.toJson())
    }

    @Synchronized
    fun readMaxManifestSeq(): Long {
        val f = manifestStateFile()
        if (!f.isFile) return 0L
        return runCatching { JSONObject(f.readText(Charsets.UTF_8)).optLong("maxManifestSeq", 0L) }.getOrDefault(0L)
    }

    @Synchronized
    fun recordManifestSeq(seq: Long) {
        if (!rootDir.exists()) check(rootDir.mkdirs() || rootDir.isDirectory) { "无法创建内核目录" }
        val current = readMaxManifestSeq()
        if (seq > current) {
            writeAtomicJson(manifestStateFile(), JSONObject().put("maxManifestSeq", seq))
        }
    }

    @Synchronized
    fun readManifestCache(): PersistedManifestCache? {
        val f = manifestCacheFile()
        if (!f.isFile) return null
        return runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val b64 = obj.optString("manifestBase64", "").trim()
            val sig = obj.optString("signature", "").trim()
            val checkedAtMs = obj.optLong("checkedAtMs", 0L)
            val lastAttemptAtMs = obj.optLong("lastAttemptAtMs", checkedAtMs)
            val bytes = if (b64.isNotEmpty()) java.util.Base64.getDecoder().decode(b64) else ByteArray(0)
            PersistedManifestCache(
                manifestBytes = bytes,
                signature = sig,
                checkedAtMs = checkedAtMs,
                lastAttemptAtMs = lastAttemptAtMs,
            )
        }.getOrNull()
    }

    @Synchronized
    fun writeManifestCache(rawManifestBytes: ByteArray, signature: String, checkedAtMs: Long) {
        if (!rootDir.exists()) check(rootDir.mkdirs() || rootDir.isDirectory) { "无法创建内核目录" }
        val b64 = java.util.Base64.getEncoder().encodeToString(rawManifestBytes)
        val obj = JSONObject()
            .put("manifestBase64", b64)
            .put("signature", signature.trim())
            .put("checkedAtMs", checkedAtMs)
            .put("lastAttemptAtMs", checkedAtMs)
        writeAtomicJson(manifestCacheFile(), obj)
    }

    /**
     * Records an automatic check attempt timestamp WITHOUT overwriting any existing valid
     * manifest payload, signature, or `checkedAtMs`.
     */
    @Synchronized
    fun recordAutoCheckAttempt(attemptAtMs: Long) {
        if (!rootDir.exists()) check(rootDir.mkdirs() || rootDir.isDirectory) { "无法创建内核目录" }
        val f = manifestCacheFile()
        val existing = if (f.isFile) {
            runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
        } else {
            JSONObject()
        }
        existing.put("lastAttemptAtMs", attemptAtMs)
        writeAtomicJson(f, existing)
    }

    @Synchronized
    fun readDismissedHomeTargets(): Map<String, String> {
        val f = reminderStateFile()
        if (!f.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val dismissed = root.optJSONObject("dismissedHomeTargets") ?: return@runCatching emptyMap()
            val out = linkedMapOf<String, String>()
            val keys = dismissed.keys()
            while (keys.hasNext()) {
                val k = keys.next().lowercase(Locale.ROOT)
                val v = dismissed.optString(k, "").trim()
                if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    @Synchronized
    fun writeDismissedHomeTargets(targets: Map<String, String>) {
        if (!rootDir.exists()) check(rootDir.mkdirs() || rootDir.isDirectory) { "无法创建内核目录" }
        val mapObj = JSONObject()
        targets.forEach { (k, v) ->
            val nk = k.lowercase(Locale.ROOT).trim()
            val nv = v.trim()
            if (nk.isNotEmpty() && nv.isNotEmpty()) mapObj.put(nk, nv)
        }
        writeAtomicJson(reminderStateFile(), JSONObject().put("dismissedHomeTargets", mapObj))
    }

    /**
     * Verifies a staged `.so` file (private path, non-symlink, 0444, optional ELF 16 KiB,
     * exact size and SHA-256), moves it into the inactive A/B slot, and records it as `pendingSlot`
     * with `pendingBootAttempts = 0`.
     */
    @Synchronized
    fun stageToInactiveSlot(
        kind: String,
        stagedSo: File,
        spec: CoreReleaseSpec,
        requireElf16k: Boolean = true,
    ): CoreSlotState {
        val normalized = kind.lowercase(Locale.ROOT)
        val current = readState(normalized)

        // Validate staged artifact completely BEFORE touching the inactive slot so a failed
        // install can never destroy an existing rollback binary in `previousSlot`.
        if (!stagedSo.isFile) throw SecurityException("暂存内核文件不存在")
        if (Files.isSymbolicLink(stagedSo.toPath())) throw SecurityException("暂存内核文件为非法符号链接")
        if (spec.soBytes > 0L && stagedSo.length() != spec.soBytes) {
            throw SecurityException("内核文件大小不匹配")
        }
        if (requireElf16k) {
            verifyElfArm6416k(stagedSo)?.let { throw SecurityException("内核 ELF 校验失败：$it") }
        }
        val actualSha = runCatching { sha256FileHex(stagedSo) }.getOrElse {
            throw SecurityException("SHA-256 计算失败")
        }
        if (!actualSha.equals(spec.soSha256, ignoreCase = true)) {
            throw SecurityException("内核 SHA-256 校验失败")
        }
        enforceReadOnly0444(stagedSo)

        val targetSlot = inactiveSlot(current.activeSlot)
        val slotDir = File(kindDir(normalized), targetSlot)
        if (!slotDir.exists()) check(slotDir.mkdirs() || slotDir.isDirectory) { "无法创建槽位目录 $targetSlot" }

        val dst = File(slotDir, spec.soName)
        moveAtomically(stagedSo, dst)
        enforceReadOnly0444(dst)
        // Clean any leftover files in the target slot with a different name after atomic replace.
        slotDir.listFiles()?.forEach { f ->
            if (f.name != dst.name) runCatching { f.delete() }
        }

        verifyInstalledSlotFile(dst, spec.soSha256, spec.soBytes, requireElf16k)?.let { err ->
            runCatching { dst.delete() }
            if (targetSlot == current.previousSlot) {
                writeState(
                    normalized,
                    current.copy(
                        previousSlot = null,
                        previousVersion = "",
                        previousSha256 = "",
                        previousSoName = "",
                        previousSoBytes = 0L,
                    ),
                )
            }
            throw SecurityException(err)
        }

        val overwrotePrevious = targetSlot == current.previousSlot
        val next = current.copy(
            previousSlot = if (overwrotePrevious) null else current.previousSlot,
            previousVersion = if (overwrotePrevious) "" else current.previousVersion,
            previousUpstreamVersion = if (overwrotePrevious) "" else current.previousUpstreamVersion,
            previousSha256 = if (overwrotePrevious) "" else current.previousSha256,
            previousSoName = if (overwrotePrevious) "" else current.previousSoName,
            previousSoBytes = if (overwrotePrevious) 0L else current.previousSoBytes,
            pendingSlot = targetSlot,
            pendingVersion = spec.coreVersion,
            pendingUpstreamVersion = spec.upstreamVersion.ifBlank { spec.coreVersion },
            pendingSha256 = spec.soSha256,
            pendingSoName = spec.soName,
            pendingSoBytes = spec.soBytes,
            pendingBootAttempts = 0,
            blockedVersions = current.blockedVersions - spec.coreVersion,
            lastRollbackReason = "",
        )
        writeState(normalized, next)
        return next
    }

    /**
     * Resolves which external `.so` should be loaded on process startup:
     * - If `pendingSlot != null`:
     *   - If `pendingBootAttempts >= 1`: previous boot attempt crashed before commit!
     *     Automatically blocklist `pendingVersion`, clear `pendingSlot`, record rollback reason,
     *     and fall through to `activeSlot` (or `null` for APK builtin fallback).
     *   - Otherwise: persist `pendingBootAttempts = pendingBootAttempts + 1` BEFORE returning the
     *     candidate, so a native crash during `System.load` / init can never loop!
     * - If `activeSlot != null`: verifies file integrity (`0444`, non-symlink, size, SHA-256, ELF)
     *   and returns it; if corrupt, clears `activeSlot` and falls back to `null` (builtin).
     */
    @Synchronized
    fun prepareLoadCandidate(
        kind: String,
        requireElf16k: Boolean = true,
    ): ResolvedCoreLoadCandidate? {
        val normalized = kind.lowercase(Locale.ROOT)
        var state = readState(normalized)

        val pendingSlot = state.pendingSlot
        if (pendingSlot != null) {
            if (state.pendingBootAttempts >= 1) {
                val badVer = state.pendingVersion
                state = state.copy(
                    pendingSlot = null,
                    pendingVersion = "",
                    pendingSha256 = "",
                    pendingSoName = "",
                    pendingSoBytes = 0L,
                    pendingBootAttempts = 0,
                    blockedVersions = if (badVer.isNotEmpty()) state.blockedVersions + badVer else state.blockedVersions,
                    lastRollbackReason = "新内核 $badVer 试运行崩溃，已自动回退",
                )
                writeState(normalized, state)
            } else {
                val pendingFile = slotFile(normalized, pendingSlot, state.pendingSoName)
                val err = verifyInstalledSlotFile(pendingFile, state.pendingSha256, state.pendingSoBytes, requireElf16k)
                if (err != null) {
                    val badVer = state.pendingVersion
                    state = state.copy(
                        pendingSlot = null,
                        pendingVersion = "",
                        pendingSha256 = "",
                        pendingSoName = "",
                        pendingSoBytes = 0L,
                        pendingBootAttempts = 0,
                        blockedVersions = if (badVer.isNotEmpty()) state.blockedVersions + badVer else state.blockedVersions,
                        lastRollbackReason = "新内核 $badVer 校验失败（$err），已自动回退",
                    )
                    writeState(normalized, state)
                } else {
                    // Persist attempt increment BEFORE System.load()!
                    state = state.copy(pendingBootAttempts = state.pendingBootAttempts + 1)
                    writeState(normalized, state)
                    return ResolvedCoreLoadCandidate(
                        file = pendingFile,
                        slot = pendingSlot,
                        version = state.pendingVersion,
                        sha256 = state.pendingSha256,
                        isPending = true,
                        expectedRuntimeVersion = state.pendingUpstreamVersion.ifBlank { state.pendingVersion },
                    )
                }
            }
        }

        val activeSlot = state.activeSlot ?: return null
        val activeFile = slotFile(normalized, activeSlot, state.activeSoName)
        val activeErr = verifyInstalledSlotFile(activeFile, state.activeSha256, state.activeSoBytes, requireElf16k)
        if (activeErr != null) {
            state = state.copy(
                activeSlot = null,
                activeVersion = "",
                activeUpstreamVersion = "",
                activeSha256 = "",
                activeSoName = "",
                activeSoBytes = 0L,
                lastRollbackReason = "外部内核校验失败（$activeErr），已回退内置保底核",
            )
            writeState(normalized, state)
            return null
        }
        return ResolvedCoreLoadCandidate(
            file = activeFile,
            slot = activeSlot,
            version = state.activeVersion,
            sha256 = state.activeSha256,
            isPending = false,
            expectedRuntimeVersion = state.activeUpstreamVersion.ifBlank { state.activeVersion },
        )
    }

    /** Promotes the current `pendingSlot` to `activeSlot` after ABI + health probe succeed. */
    @Synchronized
    fun commitPendingSlot(kind: String): CoreSlotState {
        val normalized = kind.lowercase(Locale.ROOT)
        val state = readState(normalized)
        val pendingSlot = state.pendingSlot ?: return state
        val next = state.copy(
            previousSlot = state.activeSlot,
            previousVersion = state.activeVersion,
            previousUpstreamVersion = state.activeUpstreamVersion,
            previousSha256 = state.activeSha256,
            previousSoName = state.activeSoName,
            previousSoBytes = state.activeSoBytes,
            activeSlot = pendingSlot,
            activeVersion = state.pendingVersion,
            activeUpstreamVersion = state.pendingUpstreamVersion.ifBlank { state.pendingVersion },
            activeSha256 = state.pendingSha256,
            activeSoName = state.pendingSoName,
            activeSoBytes = state.pendingSoBytes,
            pendingSlot = null,
            pendingVersion = "",
            pendingUpstreamVersion = "",
            pendingSha256 = "",
            pendingSoName = "",
            pendingSoBytes = 0L,
            pendingBootAttempts = 0,
            lastRollbackReason = "",
        )
        writeState(normalized, next)
        return next
    }

    /** Rejects `pendingSlot` (blocklisting its version) when ABI check or health probe fails. */
    @Synchronized
    fun rejectPendingSlot(kind: String, reason: String): CoreSlotState {
        val normalized = kind.lowercase(Locale.ROOT)
        val state = readState(normalized)
        val badVer = state.pendingVersion
        val next = state.copy(
            pendingSlot = null,
            pendingVersion = "",
            pendingUpstreamVersion = "",
            pendingSha256 = "",
            pendingSoName = "",
            pendingSoBytes = 0L,
            pendingBootAttempts = 0,
            blockedVersions = if (badVer.isNotEmpty()) state.blockedVersions + badVer else state.blockedVersions,
            lastRollbackReason = reason,
        )
        writeState(normalized, next)
        return next
    }

    /** Manually rolls back to `previousSlot` if available and intact, otherwise returns false. */
    @Synchronized
    fun rollbackToPreviousSlot(kind: String, requireElf16k: Boolean = true): Boolean {
        val normalized = kind.lowercase(Locale.ROOT)
        val state = readState(normalized)
        val prevSlot = state.previousSlot ?: return false
        val prevFile = slotFile(normalized, prevSlot, state.previousSoName)
        if (verifyInstalledSlotFile(prevFile, state.previousSha256, state.previousSoBytes, requireElf16k) != null) {
            writeState(
                normalized,
                state.copy(
                    previousSlot = null,
                    previousVersion = "",
                    previousUpstreamVersion = "",
                    previousSha256 = "",
                    previousSoName = "",
                    previousSoBytes = 0L,
                ),
            )
            return false
        }
        val next = state.copy(
            activeSlot = prevSlot,
            activeVersion = state.previousVersion,
            activeUpstreamVersion = state.previousUpstreamVersion.ifBlank { state.previousVersion },
            activeSha256 = state.previousSha256,
            activeSoName = state.previousSoName,
            activeSoBytes = state.previousSoBytes,
            previousSlot = null,
            previousVersion = "",
            previousUpstreamVersion = "",
            previousSha256 = "",
            previousSoName = "",
            previousSoBytes = 0L,
            pendingSlot = null,
            pendingVersion = "",
            pendingUpstreamVersion = "",
            pendingSha256 = "",
            pendingSoName = "",
            pendingSoBytes = 0L,
            pendingBootAttempts = 0,
            lastRollbackReason = "已手动回滚至上一版本 ${state.previousVersion}",
        )
        writeState(normalized, next)
        return true
    }

    /**
     * Returns the currently active (committed) A/B slot `.so` file if intact on disk.
     * Deliberately excludes unactivated `pendingSlot` candidates so unfinished or unactivated
     * installs are never treated as installed for update reminders.
     */
    @Synchronized
    fun activeSlotFile(kind: String, verifyHash: Boolean = false): File? {
        val normalized = kind.lowercase(Locale.ROOT)
        val state = readState(normalized)
        val slot = state.activeSlot ?: return null
        if (state.activeVersion.isBlank() || state.activeSoName.isBlank()) return null
        val file = slotFile(normalized, slot, state.activeSoName)
        if (!file.isFile || Files.isSymbolicLink(file.toPath()) || !ExtraCoreNative.isReadOnly0444(file)) {
            return null
        }
        if (state.activeSoBytes > 0L && file.length() != state.activeSoBytes) return null
        if (verifyHash && state.activeSha256.isNotEmpty()) {
            val actualSha = runCatching { sha256FileHex(file) }.getOrNull() ?: return null
            if (!actualSha.equals(state.activeSha256, ignoreCase = true)) return null
        }
        return file
    }

    /**
     * Returns an installed A/B slot `.so` file (preferring `pendingSlot` if valid, otherwise `activeSlot`)
     * so UI and kernel selectors recognize cores installed via the v2 in-app update pipeline.
     */
    @Synchronized
    fun installedSlotFile(kind: String, verifyHash: Boolean = false): File? {
        val normalized = kind.lowercase(Locale.ROOT)
        val state = readState(normalized)
        val candidates = listOfNotNull(
            state.pendingSlot?.takeIf { state.pendingSoName.isNotEmpty() }?.let {
                Triple(it, state.pendingSoName, state.pendingSha256 to state.pendingSoBytes)
            },
            state.activeSlot?.takeIf { state.activeSoName.isNotEmpty() }?.let {
                Triple(it, state.activeSoName, state.activeSha256 to state.activeSoBytes)
            },
        )
        for ((slot, soName, meta) in candidates) {
            val file = slotFile(normalized, slot, soName)
            if (!file.isFile || Files.isSymbolicLink(file.toPath()) || !ExtraCoreNative.isReadOnly0444(file)) continue
            if (meta.second > 0L && file.length() != meta.second) continue
            if (verifyHash && meta.first.isNotEmpty()) {
                val actualSha = runCatching { sha256FileHex(file) }.getOrNull() ?: continue
                if (!actualSha.equals(meta.first, ignoreCase = true)) continue
            }
            return file
        }
        return null
    }

    fun hasInstalledSlot(kind: String, verifyHash: Boolean = false): Boolean =
        installedSlotFile(kind, verifyHash) != null

    /** Clears external slots and reverts to APK built-in fallback kernel (or uninstalled for extra cores). */
    @Synchronized
    fun resetToBuiltin(kind: String): CoreSlotState {
        val normalized = kind.lowercase(Locale.ROOT)
        val current = readState(normalized)
        val next = CoreSlotState(
            blockedVersions = current.blockedVersions,
            lastRollbackReason = "已恢复内置保底内核",
        )
        writeState(normalized, next)
        listOf(SLOT_A, SLOT_B).forEach { slot ->
            File(kindDir(normalized), slot).deleteRecursively()
        }
        return next
    }

    fun verifyInstalledSlotFile(
        soFile: File,
        expectedSha256: String,
        expectedBytes: Long,
        requireElf16k: Boolean = true,
    ): String? {
        val canonicalRoot = runCatching { rootDir.canonicalFile }.getOrElse { return "内核目录不可读" }
        val canonicalFile = runCatching { soFile.canonicalFile }.getOrElse { return "内核路径不可解析" }
        if (!canonicalFile.path.startsWith(canonicalRoot.path + File.separator)) {
            return "内核文件路径越界"
        }
        if (!soFile.isFile) return "内核文件不存在"
        if (Files.isSymbolicLink(soFile.toPath())) return "内核文件为非法符号链接"
        if (!ExtraCoreNative.isReadOnly0444(soFile)) return "内核文件权限非只读 (0444)"
        if (expectedBytes > 0L && soFile.length() != expectedBytes) return "内核文件大小不匹配"
        if (requireElf16k) {
            verifyElfArm6416k(soFile)?.let { return it }
        }
        val actualSha = runCatching { sha256FileHex(soFile) }.getOrElse { return "SHA-256 计算失败" }
        if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
            return "内核 SHA-256 校验失败"
        }
        return null
    }

    private fun writeAtomicJson(target: File, json: JSONObject) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            tmp.outputStream().use { out ->
                out.write(json.toString(2).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            moveAtomically(tmp, target)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun moveAtomically(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

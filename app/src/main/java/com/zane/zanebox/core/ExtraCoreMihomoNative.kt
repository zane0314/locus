package com.zane.zanebox.core

import java.io.File

/**
 * Direct JNI bridge into on-demand `libextra_mihomo.so` (mihomo).
 * Package & symbol signatures are ABI-pinned to `Java_com_zane_zanebox_core_ExtraCoreMihomoNative_*`.
 */
object ExtraCoreMihomoNative {
    @Volatile
    private var loadedPath: String? = null

    @Synchronized
    internal fun loadFrom(soFile: File) {
        val path = soFile.absolutePath
        if (loadedPath == path) return
        System.load(path)
        loadedPath = path
    }

    internal val isLoaded: Boolean get() = loadedPath != null

    @JvmStatic
    private external fun nativeStart(kind: ByteArray, config: ByteArray, protector: ExtraCoreProtect?): ByteArray

    @JvmStatic
    private external fun nativeStop(): ByteArray

    @JvmStatic
    private external fun nativeValidate(kind: ByteArray, config: ByteArray): ByteArray

    @JvmStatic
    private external fun nativeVersion(kind: ByteArray): ByteArray

    internal fun start(kind: String, config: String, protector: ExtraCoreProtect?): String =
        nativeStart(kind.toByteArray(Charsets.UTF_8), config.toByteArray(Charsets.UTF_8), protector)
            .toString(Charsets.UTF_8)

    internal fun stop(): String = nativeStop().toString(Charsets.UTF_8)

    internal fun validate(kind: String, config: String): String =
        nativeValidate(kind.toByteArray(Charsets.UTF_8), config.toByteArray(Charsets.UTF_8))
            .toString(Charsets.UTF_8)

    internal fun version(kind: String): String =
        nativeVersion(kind.toByteArray(Charsets.UTF_8)).toString(Charsets.UTF_8)
}

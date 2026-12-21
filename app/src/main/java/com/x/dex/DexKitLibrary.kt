package com.x.dex

import android.content.Context
import com.x.core.XLog
import java.io.File

/** 模块内 libdexkit.so 加载。 */
object DexKitLibrary {
    @Volatile private var loaded = false
    private var loadedFrom = "未加载"

    @Synchronized
    fun ensureLoaded(host: Context, moduleApk: String?) {
        if (loaded) return
        try {
            var file = NativeLibLoader.extract(host, moduleApk, "dexkit", "dexkit")
            try {
                System.load(file.absolutePath)
            } catch (first: UnsatisfiedLinkError) {
                file = NativeLibLoader.reextract(host, moduleApk, "dexkit", "dexkit")
                try { System.load(file.absolutePath) } catch (retry: Throwable) {
                    retry.addSuppressed(first)
                    throw retry
                }
            }
            loadedFrom = file.absolutePath
            loaded = true
            XLog.i("X/Dex", "libdexkit.so 已加载：" + File(loadedFrom).name)
        } catch (t: Throwable) {
            throw IllegalStateException("无法加载 libdexkit.so", t)
        }
    }

    fun source(): String = if (loaded) loadedFrom else "未加载"
}

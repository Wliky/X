package com.x.compat

import java.lang.reflect.Modifier

/** 朋友圈原图下载场景字段与下载等待规则。 */
internal object SnsForwardDownload {
    fun timelineScene(type: Class<*>): Any? {
        val fields = generateSequence(type) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }.filterNot { it.isSynthetic }.toList()
        val names = fields.filter { !Modifier.isStatic(it.modifiers) && it.type == String::class.java }
        return fields.asSequence()
            .filter { Modifier.isStatic(it.modifiers) && type.isAssignableFrom(it.type) }
            .mapNotNull { field -> runCatching { field.isAccessible = true; field.get(null) }.getOrNull() }
            .firstOrNull { scene -> names.any { field ->
                runCatching { field.isAccessible = true; field.get(scene) == "timeline" }.getOrDefault(false)
            } }
    }

    fun awaitFile(
        label: String,
        timeoutMs: Long,
        local: () -> String?,
        trigger: () -> Boolean,
        canceled: () -> Boolean,
        now: () -> Long,
        pause: () -> Unit
    ): String {
        fun checkCanceled() { if (canceled()) throw InterruptedException("已取消") }
        fun readyFile(): String? {
            checkCanceled()
            val path = local()
            checkCanceled()
            return path
        }
        readyFile()?.let { return it }
        val accepted = trigger()
        checkCanceled()
        check(accepted) { "${label}下载请求被拒绝或接口不可用" }
        val deadline = now() + timeoutMs
        while (true) {
            readyFile()?.let { return it }
            check(now() < deadline) { "${label}下载超时，请稍后重试" }
            pause()
        }
    }
}

package com.yuanyuan.movie

import com.yuanyuan.movie.ui.PlayerActivity
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException

/**
 * 播放器单测反射桥接：PlayerActivity 拆分为状态容器与职责控制器后，
 * 保持既有测试断言语句与验证语义完全不变。
 */
internal object PlayerTestReflect {
    class FieldHandle(private val owner: Any, private val field: Field) {
        fun get(@Suppress("UNUSED_PARAMETER") receiver: Any? = null): Any? = field.get(owner)
        fun set(@Suppress("UNUSED_PARAMETER") receiver: Any?, value: Any?) = field.set(owner, value)
        fun getBoolean(@Suppress("UNUSED_PARAMETER") receiver: Any? = null): Boolean = field.getBoolean(owner)
        fun setBoolean(@Suppress("UNUSED_PARAMETER") receiver: Any?, value: Boolean) = field.setBoolean(owner, value)
        fun getInt(@Suppress("UNUSED_PARAMETER") receiver: Any? = null): Int = field.getInt(owner)
        fun setInt(@Suppress("UNUSED_PARAMETER") receiver: Any?, value: Int) = field.setInt(owner, value)
        fun getLong(@Suppress("UNUSED_PARAMETER") receiver: Any? = null): Long = field.getLong(owner)
        fun setLong(@Suppress("UNUSED_PARAMETER") receiver: Any?, value: Long) = field.setLong(owner, value)
    }

    private val componentFields = listOf(
        "state",
        "chromeController",
        "lockController",
        "qualityController",
        "sourceMenuController",
        "fallbackController",
        "settingsController",
        "castController",
        "gestureController",
        "pipController",
        "progressMemory",
        "scrubThumbController"
    )

    private val nestedSubFields = mapOf(
        "chromeController" to listOf("topBar", "bottomBar", "statusOverlay", "remoteKeyHandler"),
        "qualityController" to listOf("probeCoordinator", "downgradeController", "selector")
    )

    private fun owners(activity: PlayerActivity): List<Any> {
        val list = ArrayList<Any>(componentFields.size + 8)
        list.add(activity)
        val clazz = PlayerActivity::class.java
        for (name in componentFields) {
            val f = runCatching { clazz.getDeclaredField(name).apply { isAccessible = true } }.getOrNull() ?: continue
            val value = runCatching { f.get(activity) }.getOrNull() ?: continue
            list.add(value)
            nestedSubFields[name]?.forEach { subName ->
                val subF = runCatching { value.javaClass.getDeclaredField(subName).apply { isAccessible = true } }.getOrNull()
                val subVal = subF?.let { runCatching { it.get(value) }.getOrNull() }
                if (subVal != null) list.add(subVal)
            }
        }
        return list
    }

    fun field(activity: PlayerActivity, name: String): FieldHandle {
        for (owner in owners(activity)) {
            val f = runCatching { owner.javaClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            if (f != null) return FieldHandle(owner, f)
        }
        throw NoSuchFieldException("PlayerActivity and its controllers have no field '$name'")
    }

    fun call(activity: PlayerActivity, name: String, vararg args: Any?): Any? {
        for (owner in owners(activity)) {
            if (owner is com.yuanyuan.movie.ui.PlayerState) continue
            val method = owner.javaClass.declaredMethods.firstOrNull {
                it.name == name && !it.isSynthetic && it.parameterCount == args.size
            }
            if (method != null) {
                method.isAccessible = true
                return try {
                    method.invoke(owner, *args)
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        }
        throw NoSuchMethodException("PlayerActivity and its controllers have no method '$name' with ${args.size} args")
    }
}

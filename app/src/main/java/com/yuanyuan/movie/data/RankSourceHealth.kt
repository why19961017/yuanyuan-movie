package com.yuanyuan.movie.data

import java.util.concurrent.ConcurrentHashMap

/**
 * B 站补搜的轻量源健康熔断：
 * 连续两次拿不到 JSON（超时/断连/被限流）就冷却 5 分钟，期间优先跳过该源，
 * 避免每次补搜都先在一个已经挂掉的源上等 3 秒。恢复后成功一次即清零。
 * 只影响榜单补搜，不影响详情页/搜索页的完整源列表。
 */
object RankSourceHealth {
    private const val FAIL_THRESHOLD = 2
    private const val COOLDOWN_MS = 5 * 60 * 1000L

    private data class State(var failures: Int = 0, var blockedUntil: Long = 0L)

    private val states = ConcurrentHashMap<String, State>()

    fun available(key: String, now: Long = System.currentTimeMillis()): Boolean {
        val state = states[key] ?: return true
        return now >= state.blockedUntil
    }

    fun fail(key: String, now: Long = System.currentTimeMillis()) {
        val state = states.getOrPut(key) { State() }
        synchronized(state) {
            state.failures += 1
            if (state.failures >= FAIL_THRESHOLD) {
                state.blockedUntil = now + COOLDOWN_MS
            }
        }
    }

    fun success(key: String) {
        states.remove(key)
    }

    fun reset() = states.clear()
}

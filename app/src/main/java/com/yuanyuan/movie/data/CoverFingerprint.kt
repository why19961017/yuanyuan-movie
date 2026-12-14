package com.yuanyuan.movie.data

import kotlin.math.abs

data class CoverFingerprint(
    val aspect: Int = 0,
    val edges: Long = 0L,
    val colors: List<Int> = emptyList()
) {
    internal fun matches(other: CoverFingerprint): Boolean {
        if (aspect <= 0 || other.aspect <= 0 || colors.size != 9 || other.colors.size != 9) return false
        if (abs(aspect - other.aspect) * 20 > maxOf(aspect, other.aspect)) return false
        if (java.lang.Long.bitCount(edges xor other.edges) > 4) return false
        return colors.indices.all { index ->
            val first = colors[index]
            val second = other.colors[index]
            abs((first shr 16 and 255) - (second shr 16 and 255)) +
                abs((first shr 8 and 255) - (second shr 8 and 255)) +
                abs((first and 255) - (second and 255)) <= 39
        }
    }
}

package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class ResourceSmokeTest {

    @Test
    fun allDrawablesInflate() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val failures = mutableListOf<String>()
        R.drawable::class.java.fields.forEach { field ->
            val name = field.name
            runCatching {
                ctx.getDrawable(field.getInt(null))
                    ?: throw IllegalStateException("null drawable")
            }.onFailure { failures.add("$name: ${it.message}") }
        }
        println("DRAWABLE_COUNT=" + R.drawable::class.java.fields.size + " FAIL=" + failures.size)
        failures.forEach { println("FAILED $it") }
        assert(failures.isEmpty()) { failures.joinToString("\n") }
    }
}

package com.yuanyuan.movie

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class LayoutInflateTest {

    @Test
    fun allLayoutsInflate() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val ctx = ContextThemeWrapper(base, R.style.Theme_Yuanyuan)
        val inflater = LayoutInflater.from(ctx)
        val failures = mutableListOf<String>()
        R.layout::class.java.fields.forEach { field ->
            val name = field.name
            runCatching {
                val root = FrameLayout(ctx)
                inflater.inflate(field.getInt(null), root, false)
            }.onFailure { failures.add("$name: ${it.message}") }
        }
        println("LAYOUT_COUNT=" + R.layout::class.java.fields.size + " FAIL=" + failures.size)
        failures.forEach { println("FAILED $it") }
        assert(failures.isEmpty()) { failures.joinToString("\n") }
    }
}

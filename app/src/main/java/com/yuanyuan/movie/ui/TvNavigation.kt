package com.yuanyuan.movie.ui

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.View
import androidx.core.graphics.Insets
import com.yuanyuan.movie.R

internal fun Context.isTelevision(): Boolean {
    val config = resources.configuration
    return config.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION ||
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
        (config.navigation == Configuration.NAVIGATION_DPAD && config.touchscreen == Configuration.TOUCHSCREEN_NOTOUCH)
}

internal fun Context.televisionInsets(): Insets {
    if (!isTelevision()) return Insets.NONE
    val config = resources.configuration
    val horizontal = dp(config.screenWidthDp / 20)
    val vertical = dp(config.screenHeightDp / 20)
    return Insets.of(horizontal, vertical, horizontal, vertical)
}

internal fun View.tvFocus() {
    if (!context.isTelevision()) return
    isFocusable = true
    if (foreground == null) foreground = context.getDrawable(R.drawable.bg_tv_focus)
}

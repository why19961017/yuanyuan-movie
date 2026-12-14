package com.yuanyuan.movie.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.util.TypedValue
import androidx.activity.SystemBarStyle
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.StyleRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.Prefs

internal object AppTheme {
    fun currentMode(): Prefs.AppThemeMode = Prefs.themeMode

    @StyleRes
    fun themeRes(mode: Prefs.AppThemeMode = currentMode()): Int = when (mode) {
        Prefs.AppThemeMode.LIQUID_GLASS -> R.style.Theme_Yuanyuan_LiquidGlass
        Prefs.AppThemeMode.CREAM -> R.style.Theme_Yuanyuan_Cream
        Prefs.AppThemeMode.OBSIDIAN -> R.style.Theme_Yuanyuan_Obsidian
    }

    fun apply() {
        val nightMode = if (currentMode() == Prefs.AppThemeMode.OBSIDIAN) {
            AppCompatDelegate.MODE_NIGHT_YES
        } else {
            AppCompatDelegate.MODE_NIGHT_NO
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }

    fun applyTo(activity: Activity) {
        activity.setTheme(themeRes())
    }
}

internal fun Context.isNightUiMode(): Boolean =
    resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

internal fun Context.isLiquidGlassTheme(): Boolean =
    !isNightUiMode() && Prefs.themeMode == Prefs.AppThemeMode.LIQUID_GLASS

internal fun Context.isCreamTheme(): Boolean =
    !isNightUiMode() && Prefs.themeMode == Prefs.AppThemeMode.CREAM

internal fun Context.isLightTheme(): Boolean = !isNightUiMode()

internal fun Context.appBarStyle(): SystemBarStyle = if (isLightTheme()) {
    SystemBarStyle.light(Color.TRANSPARENT, themeColor(R.attr.yyBg))
} else {
    SystemBarStyle.dark(Color.TRANSPARENT)
}

@ColorInt
internal fun Context.themeColor(@AttrRes attr: Int): Int {
    val tv = TypedValue()
    if (theme.resolveAttribute(attr, tv, true)) {
        return if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
    }
    return ContextCompat.getColor(this, R.color.ink_bg)
}

@DrawableRes
internal fun Context.themeDrawableRes(@AttrRes attr: Int): Int {
    val tv = TypedValue()
    return if (theme.resolveAttribute(attr, tv, true)) tv.resourceId else 0
}

internal fun Context.themeDrawable(@AttrRes attr: Int): Drawable? {
    val resId = themeDrawableRes(attr)
    return if (resId != 0) ContextCompat.getDrawable(this, resId) else null
}

package com.yuanyuan.movie.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.annotation.AttrRes
import androidx.annotation.ColorRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.isVisible

fun View.setVisible(value: Boolean) {
    isVisible = value
}

fun ImageView.tintColor(@ColorRes color: Int) {
    imageTintList = AppCompatResources.getColorStateList(context, color)
}

fun ImageView.tintAttr(@AttrRes attr: Int) {
    imageTintList = ColorStateList.valueOf(context.themeColor(attr))
}

fun View.setThemeBackground(@AttrRes attr: Int) {
    val resId = context.themeDrawableRes(attr)
    if (resId != 0) setBackgroundResource(resId)
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun Context.toast(text: String) {
    Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}

/** 苹果触感点按缩放 + 弹簧回弹反馈，让海报卡片和按钮更具实体感 */
fun View.pressEffect() {
    applePress(pressedScale = 0.95f, haptic = true)
}

fun androidx.fragment.app.Fragment.dp(value: Int): Int = requireContext().dp(value)

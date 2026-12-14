package com.yuanyuan.movie.ui

import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.text.inSpans
import androidx.core.text.scale
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OpenFilms
import com.yuanyuan.movie.data.directDetail
import kotlin.math.roundToInt

/** Local, opt-in shelf. Only the selected movie is sent to the native player. */
internal fun SourceActivity.showOpenFilms() {
    val rows = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(6))
    }
    val sheet = MaterialAlertDialogBuilder(this)
        .setTitle("高清开放电影")
        .setView(ScrollView(this).apply { addView(rows) })
        .setNeutralButton("署名与许可", null)
        .setNegativeButton("关闭", null)
        .create()

    rows.addView(TextView(this).apply {
        text = "Blender 官方短片 · 1080p\n点选即在线播放，消耗流量，不记观看历史。"
        textSize = 13f
        setTextColor(themeColor(R.attr.yyTextSecondary))
        setPadding(dp(4), 0, dp(4), dp(6))
    })
    var opening = false
    for (film in OpenFilms.films) {
        val size = (film.bytes / 1_000_000.0).roundToInt()
        val row = TextView(this).apply {
            tag = film.id
            gravity = Gravity.CENTER_VERTICAL
            text = buildSpannedString {
                bold { append(film.title) }
                append('\n')
                color(themeColor(R.attr.yyTextSecondary)) {
                    scale(0.82f) { append("${film.duration}  ·  ${film.fps} 帧/秒  ·  约 $size MB") }
                }
            }
            textSize = 16f
            setTextColor(themeColor(R.attr.yyTextPrimary))
            setThemeBackground(R.attr.yyBgCard)
            val icon = context.getDrawable(R.drawable.ic_play)?.mutate()
            icon?.setTint(themeColor(R.attr.yyAccentText))
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = dp(8)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(56)
            isFocusable = true
            contentDescription = "播放 $text"
            setOnClickListener {
                if (opening || !sheet.isShowing || isFinishing || isDestroyed) return@setOnClickListener
                val movie = film.movie()
                val detail = movie.directDetail() ?: return@setOnClickListener
                opening = true
                sheet.dismiss()
                Nav.openPlayer(this@showOpenFilms, detail, MovieGroup(movie, listOf(movie)), 0, 0)
            }
            applePress(pressedScale = 0.98f)
        }
        rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    sheet.applyGlassWindow(this)
    sheet.show()
    sheet.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { showFilmCredits() }
}

private fun SourceActivity.showFilmCredits() {
    fun SpannableStringBuilder.link(label: String, address: String) {
        inSpans(object : ClickableSpan() {
            override fun onClick(widget: View) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
                } catch (_: ActivityNotFoundException) {
                    toast("设备上没有可打开链接的浏览器")
                } catch (_: SecurityException) {
                    toast("设备不允许打开此链接")
                }
            }
        }) { append(label) }
    }
    val credits = buildSpannedString {
        append("原片未剪辑，保留完整片尾。")
        for (film in OpenFilms.films) {
            append("\n\n")
            bold { append(film.title) }
            append("\n导演：${film.director}\n${film.attribution}\n")
            link("官方原片", film.watchUrl)
            append("    ")
            link("授权说明", film.rightsUrl)
            append("    ")
            link(film.license, film.licenseUrl)
        }
    }
    val info = MaterialAlertDialogBuilder(this)
        .setTitle("署名与许可")
        .setMessage(credits)
        .setPositiveButton("返回片单", null)
        .create()
    info.applyGlassWindow(this)
    info.show()
    info.findViewById<TextView>(android.R.id.message)?.apply {
        setLinkTextColor(themeColor(R.attr.yyAccentText))
        movementMethod = LinkMovementMethod.getInstance()
    }
}

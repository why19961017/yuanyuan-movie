package com.yuanyuan.movie.ui.profile

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.databinding.FragmentProfileBinding
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.library.LibraryFragment
import com.yuanyuan.movie.ui.AppTheme
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.ui.Posters
import com.yuanyuan.movie.ui.SourceActivity
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.applyAppleOpenTransition
import com.yuanyuan.movie.ui.applyGlassWindow
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.themeColor
import com.yuanyuan.movie.ui.tvFocus
import com.yuanyuan.movie.ui.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class ProfileFragment : Fragment(R.layout.fragment_profile) {

    private var _binding: FragmentProfileBinding? = null
    private val binding get() = checkNotNull(_binding)
    private var resonanceIndex = 0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = FragmentProfileBinding.bind(view).also { _binding = it }
        applySkin(b)

        val version = runCatching {
            requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).versionName
        }.getOrDefault("1.0.0")
        b.tvVersion.text = "v$version · ${getString(R.string.slogan)}"

        b.rowSources.apply {
            applePress(pressedScale = 0.98f)
            setOnClickListener { openSources() }
        }
        b.statSource.apply {
            applePress(pressedScale = 0.92f)
            setOnClickListener { openSources() }
        }
        b.statFavorite.apply {
            applePress(pressedScale = 0.92f)
            setOnClickListener { (activity as? MainActivity)?.openLibrary(LibraryFragment.Section.FAVORITES) }
        }
        b.statHistory.apply {
            applePress(pressedScale = 0.92f)
            setOnClickListener { (activity as? MainActivity)?.openLibrary(LibraryFragment.Section.HISTORY) }
        }

        b.switchAutoNext.isChecked = Prefs.autoNext
        b.switchAutoNext.setOnCheckedChangeListener { _, checked -> Prefs.autoNext = checked }

        b.tvThemeValue.setText(themeLabelRes(Prefs.themeMode))
        b.rowTheme.apply {
            applePress(pressedScale = 0.98f)
            setOnClickListener { showThemePicker() }
        }

        b.rowClear.apply {
            applePress(pressedScale = 0.98f)
            setOnClickListener { confirmClear() }
        }
        b.rowFeedback.apply {
            applePress(pressedScale = 0.98f)
            setOnClickListener { contactAuthor() }
        }
        b.rowAbout.apply {
            applePress(pressedScale = 0.98f)
            setOnClickListener { showAbout() }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun applySkin(b: FragmentProfileBinding) {
        b.ivBrandCrest.apply {
            onResonanceTriggered = {
                val current = _binding
                val his = current?.tvHisCount?.text?.toString()?.toIntOrNull() ?: 0
                val fav = current?.tvFavCount?.text?.toString()?.toIntOrNull() ?: 0
                val messages = listOf(
                    if (his > 0) "✨ 星芒共振 · 已累计观影 $his 部，牛马办公室今日能量已满"
                    else "✨ 星芒共振 · 牛马办公室今日摸鱼观影能量已满",
                    if (fav > 0) "✨ 隐藏星芒已点亮 · 收藏夹里有 $fav 部心头好，今晚挑一部？"
                    else "✨ 旋涡已充能 · 祝你今晚找到宝藏好片",
                    "✨ 液态玻璃 120Hz 全速运转中 · 长按首页右上角旋涡可一键换肤",
                    "✨ 底部液态玻璃导航栏也支持按住左右拖动哦"
                )
                context?.toast(messages[resonanceIndex % messages.size])
                resonanceIndex++
            }
        }
    }

    private fun refresh() {
        val appContext = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val (counts, cacheBytes) = withContext(Dispatchers.IO) {
                Triple(Db.favorites().size, Db.history().size, Prefs.sources().count { it.enabled }) to
                    computeCacheBytes(appContext)
            }
            val current = _binding ?: return@launch
            current.tvFavCount.text = counts.first.toString()
            current.tvHisCount.text = counts.second.toString()
            current.tvSrcCount.text = counts.third.toString()
            current.tvSourcesValue.text = "${Prefs.sources().size} 个"
            current.tvCacheSize.text = formatCacheSize(cacheBytes)
            current.tvSourceSummary.text =
                "${Prefs.sources().size} 个片源 · ${counts.third} 个已启用"
        }
    }

    private fun computeCacheBytes(context: Context): Long {
        var total = 0L
        val postersDir = File(context.cacheDir, "posters")
        if (postersDir.isDirectory) {
            postersDir.walkTopDown().forEach { file ->
                if (file.isFile) total += file.length()
            }
        }
        total += Prefs.homeCacheBytes()
        return total
    }

    private fun formatCacheSize(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    private fun openSources() {
        startActivity(Intent(requireContext(), SourceActivity::class.java))
        activity?.applyAppleOpenTransition()
    }

    private fun contactAuthor() {
        val url = getString(R.string.feedback_url)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            requireContext().toast(getString(R.string.feedback_browser_unavailable, url))
        } catch (_: SecurityException) {
            requireContext().toast(getString(R.string.feedback_browser_unavailable, url))
        }
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("清理缓存")
            .setMessage("将清空封面图、首页快照与搜索历史，收藏和观看记录会保留。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清理") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    Posters.clear()
                    withContext(Dispatchers.IO) {
                        HomeCacheStore.clear()
                        Prefs.clearSearchHistory()
                    }
                    refresh()
                    context?.toast("缓存已清理")
                }
            }
            .create()
            .also {
                it.applyGlassWindow(requireContext())
                it.show()
            }
    }

    private fun themeLabelRes(mode: Prefs.AppThemeMode): Int = when (mode) {
        Prefs.AppThemeMode.LIQUID_GLASS -> R.string.theme_liquid_glass
        Prefs.AppThemeMode.CREAM -> R.string.theme_cream
        Prefs.AppThemeMode.OBSIDIAN -> R.string.theme_obsidian
    }

    private fun showThemePicker() {
        val modes = arrayOf(
            Prefs.AppThemeMode.LIQUID_GLASS,
            Prefs.AppThemeMode.CREAM,
            Prefs.AppThemeMode.OBSIDIAN
        )
        val choices = modes.map { getString(themeLabelRes(it)) }.toTypedArray()
        val currentIndex = modes.indexOf(Prefs.themeMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.theme_title)
            .setSingleChoiceItems(choices, currentIndex) { dialog, index ->
                dialog.dismiss()
                val chosen = modes.getOrNull(index) ?: return@setSingleChoiceItems
                val previous = Prefs.themeMode
                if (chosen != previous) {
                    val nightChanged = (chosen == Prefs.AppThemeMode.OBSIDIAN) !=
                        (previous == Prefs.AppThemeMode.OBSIDIAN)
                    Prefs.themeMode = chosen
                    AppTheme.apply()
                    if (!nightChanged) {
                        activity?.recreate()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .create()
            .also {
                it.applyGlassWindow(requireContext())
                it.show()
            }
    }

    private fun showAbout() {
        val ctx = requireContext()
        val appName = getString(R.string.app_name)
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dp(24), ctx.dp(22), ctx.dp(24), ctx.dp(8))
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_brand_swirl)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(ctx.dp(76), ctx.dp(76))
            })
            addView(TextView(ctx).apply {
                text = "关于 $appName"
                textSize = 18f
                setTextColor(ctx.themeColor(R.attr.yyTextPrimary))
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = ctx.dp(10) }
            })
        }
        MaterialAlertDialogBuilder(ctx)
            .setCustomTitle(header)
            .setMessage(
                "${appName}是一款基于 LibreTV 数据协议的本地影视聚合工具。\n\n" +
                    "· 所有影片数据均来自用户自行配置的第三方 Apple CMS 采集接口\n" +
                    "· 本应用不存储、不制作、不分发任何影视文件，仅提供搜索与播放能力\n" +
                    "· 收藏、观看记录和搜索词只保存在本机；不读取通讯录、短信、位置等敏感权限\n" +
                    "· 网络请求只用于访问你启用的第三方片源接口，不向本应用服务器上传个人数据\n" +
                    "· 请确保你使用的片源拥有合法授权，并遵守当地法律法规\n\n" +
                    "v${runCatching { requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).versionName }.getOrDefault("2.1.0")} · Kotlin + ExoPlayer"
            )
            .setPositiveButton("知道了", null)
            .create()
            .also {
                it.applyGlassWindow(requireContext())
                it.show()
            }
    }
}

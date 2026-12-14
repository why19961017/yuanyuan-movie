package com.yuanyuan.movie.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup

object Nav {
    fun openDetail(context: Context, group: MovieGroup, resumePlayback: Boolean = false) {
        val intent = Intent(context, DetailActivity::class.java)
        intent.putExtra(DetailActivity.EXTRA_GROUP, Json.gson.toJson(group))
        if (resumePlayback) intent.putExtra(DetailActivity.EXTRA_RESUME, true)
        context.startActivity(intent)
        (context as? Activity)?.applyAppleOpenTransition()
    }

    fun openPlayer(context: Context, detail: MovieDetail, group: MovieGroup, lineIndex: Int, episodeIndex: Int,
                   offlineId: String? = null) {
        val intent = Intent(context, PlayerActivity::class.java)
        intent.putExtra(PlayerActivity.EXTRA_DETAIL, Json.gson.toJson(detail))
        intent.putExtra(PlayerActivity.EXTRA_GROUP, Json.gson.toJson(group))
        intent.putExtra(PlayerActivity.EXTRA_LINE, lineIndex)
        intent.putExtra(PlayerActivity.EXTRA_EPISODE, episodeIndex)
        if (offlineId != null) intent.putExtra(PlayerActivity.EXTRA_OFFLINE_ID, offlineId)
        context.startActivity(intent)
        (context as? Activity)?.applyAppleOpenTransition()
    }

    fun openCategory(context: Context, title: String, itemsJson: String, category: String? = null) {
        val intent = Intent(context, CategoryActivity::class.java)
        intent.putExtra(CategoryActivity.EXTRA_TITLE, title)
        intent.putExtra(CategoryActivity.EXTRA_CATEGORY, category)
        intent.putExtra(CategoryActivity.EXTRA_ITEMS, itemsJson)
        context.startActivity(intent)
        (context as? Activity)?.applyAppleOpenTransition()
    }
}

package com.yuanyuan.movie

import android.app.Application
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.AppTheme
import com.yuanyuan.movie.ui.Posters

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        AppTheme.apply()
        Db.init(this)
        Posters.init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Posters.trimMemory(level)
    }
}

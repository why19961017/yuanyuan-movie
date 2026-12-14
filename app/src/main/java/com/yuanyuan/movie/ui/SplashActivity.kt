package com.yuanyuan.movie.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.applyTo(this)
        super.onCreate(savedInstanceState)

        // 从桌面再次进入时，如果主界面还在任务栈里，直接回到原来的界面，不再重走启动页/重建主页。
        if (MainActivity.isAlive()) {
            finish()
            return
        }

        startActivity(Intent(this, MainActivity::class.java))
        overridePendingTransition(0, 0)
        finish()
    }
}

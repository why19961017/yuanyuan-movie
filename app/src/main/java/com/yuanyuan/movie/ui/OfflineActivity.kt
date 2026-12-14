package com.yuanyuan.movie.ui

import android.os.Bundle
import android.view.View
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityOfflineBinding
import com.yuanyuan.movie.ui.library.LibraryFragment

class OfflineActivity : AppCompatActivity() {
    override fun finish() {
        if (isFinishing || isDestroyed) return
        super.finish()
        configureBackTransition(afterFinish = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.applyTo(this)
        super.onCreate(savedInstanceState)
        configureBackTransition()
        enableEdgeToEdge(statusBarStyle = appBarStyle(), navigationBarStyle = appBarStyle())
        val binding = ActivityOfflineBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val safe = televisionInsets()
            view.setPadding(bars.left + safe.left, bars.top + safe.top, bars.right + safe.right, bars.bottom + safe.bottom)
            insets
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.downloadContainer, LibraryFragment.downloadsOnly()).commit()
        }
        onBackPressedDispatcher.addCallback(this) {
            val library = supportFragmentManager.findFragmentById(R.id.downloadContainer) as? LibraryFragment
            if (library?.closeDownloadWork() != true) finish()
        }
    }
}

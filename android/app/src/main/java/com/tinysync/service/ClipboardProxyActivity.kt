package com.tinysync.service

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Translucent zero-animation proxy Activity to read Android 10+ system clipboard
 * legally when triggered from the persistent notification action or Quick Settings Tile.
 */
class ClipboardProxyActivity : Activity() {
    companion object {
        private const val FOCUS_TIMEOUT_MS = 1_500L
    }

    private var handled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeoutRunnable = Runnable {
        if (!handled && !isFinishing) {
            handled = true
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        mainHandler.postDelayed(timeoutRunnable, FOCUS_TIMEOUT_MS)
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            mainHandler.removeCallbacks(timeoutRunnable)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            val text = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0)?.coerceToText(this)?.toString()
            } else {
                null
            }

            when {
                text.isNullOrBlank() -> {
                    Toast.makeText(this, "当前剪贴板为空", Toast.LENGTH_SHORT).show()
                }
                TinySyncService.sendClipboardText(this, text) -> {
                    Toast.makeText(this, "已发送剪贴板至电脑", Toast.LENGTH_SHORT).show()
                }
                else -> {
                    Toast.makeText(this, "未连接到电脑，请先在 TinySync 中建立会话", Toast.LENGTH_SHORT).show()
                }
            }

            finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(timeoutRunnable)
        super.onDestroy()
    }
}

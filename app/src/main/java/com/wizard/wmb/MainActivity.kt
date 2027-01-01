package com.wizard.wmb

import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.ui.AppRoot
import com.wizard.wmb.ui.theme.WizardTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var appleLabRequest by mutableStateOf(0)

    private fun handleLabIntent(intent: Intent?) {
        handleAppleLabIntent(intent)
    }

    private fun handleAppleLabIntent(intent: Intent?): Boolean {
        if (intent?.action != ACTION_OPEN_APPLE_LAB) return false
        appleLabRequest += 1
        intent.action = null
        return true
    }

    companion object {
        const val ACTION_OPEN_APPLE_LAB = "com.wizard.wmb.action.OPEN_APPLE_LAB"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 内容铺到状态栏与导航栏之下，由各页顶栏、底栏自己让出空间，
        // 这样顶栏位置只有一个决定处，不会有的页多让一层、有的压到状态栏
        enableEdgeToEdge()
        val repository = (application as WizardApp).container.repository
        handleLabIntent(intent)
        handleIncomingShare(intent, repository)
        setContent {
            WizardTheme {
                AppRoot(
                    repo = repository,
                    appleLabRequest = appleLabRequest,
                    onAppleLabHandled = { appleLabRequest = 0 },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLabIntent(intent)
        handleIncomingShare(intent, (application as WizardApp).container.repository)
    }

    /** 接收系统分享进来的文件，复制进当前会话私有收件箱；不直接落工作区 */
    private fun handleIncomingShare(intent: Intent?, repository: com.wizard.wmb.data.Repository) {
        val uri = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
            else -> null
        } ?: return
        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) { queryDisplayName(uri) }
            val record = repository.attachInboundAttachment(uri, name)
            if (record == null) {
                WizardLogger.w("MainActivity", "附件接收失败：无法打开分享文件 $uri")
            } else {
                WizardLogger.i(
                    "MainActivity",
                    "附件已进入会话 ${record.conversationId} 收件箱：${record.originalName}（${record.mainType}）",
                )
            }
        }
    }

    private fun queryDisplayName(uri: android.net.Uri): String {
        return runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        }.getOrNull() ?: "分享文件"
    }
}

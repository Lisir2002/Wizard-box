package com.wizard.wmb.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.system.PermissionAction
import com.wizard.wmb.system.PermissionId
import com.wizard.wmb.system.PermissionItem

/** 统一的权限申请器：按 [PermissionItem.action] 自动选择运行期权限或系统页面。 */
internal interface PermissionRequester {
    fun request(item: PermissionItem)
}

@Composable
internal fun rememberPermissionRequester(onFinished: (PermissionId?) -> Unit): PermissionRequester {
    val pending = remember { mutableStateOf<PermissionId?>(null) }
    val latestOnFinished by rememberUpdatedState(onFinished)

    val runtimeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val id = pending.value
        pending.value = null
        latestOnFinished(id)
    }
    val activityLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        val id = pending.value
        pending.value = null
        latestOnFinished(id)
    }

    return remember(runtimeLauncher, activityLauncher) {
        object : PermissionRequester {
            override fun request(item: PermissionItem) {
                when (val action = item.action) {
                    is PermissionAction.Runtime -> {
                        pending.value = item.id
                        runCatching { runtimeLauncher.launch(action.permissions.toTypedArray()) }
                            .onFailure {
                                WizardLogger.e("Permission", "发起运行期权限申请失败", it)
                                pending.value = null
                                latestOnFinished(item.id)
                            }
                    }
                    is PermissionAction.Activity -> {
                        pending.value = item.id
                        runCatching { activityLauncher.launch(action.intent) }
                            .onFailure {
                                WizardLogger.e("Permission", "打开系统权限页面失败", it)
                                pending.value = null
                                latestOnFinished(item.id)
                            }
                    }
                    null -> latestOnFinished(item.id)
                }
            }
        }
    }
}
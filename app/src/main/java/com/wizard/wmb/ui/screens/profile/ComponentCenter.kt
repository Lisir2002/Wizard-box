package com.wizard.wmb.ui.screens.profile

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.vm.ProfileViewModel

/**
 * 组件中心的统一语义。
 *
 * 设计约定：
 * 1. 组件是独立于应用版本的资源包，生命周期统一为「发现 → 下载/暂停/继续 → 校验 → 安装 → 更新/移除」。
 * 2. 页面只认识 [ComponentEntry]，不认识具体组件；新增组件只需实现 [ComponentProvider] 并注册。
 * 3. 运行依赖（内核、Linux 环境）只做安装、更新与修复，不提供直接卸载；可选资源（字体、后续模型包）可声明移除。
 * 4. 更新提示与安装状态由各 provider 归一化，页面统一展示可更新数量、已下载体积与唯一主行动。
 */
internal enum class ComponentCategory(val label: String) {
    Runtime("运行组件"),
    Font("字体资源"),
    Model("模型与数据"),
    Extension("扩展能力"),
}

internal enum class ComponentPhase {
    Available,
    Installed,
    UpdateAvailable,
    Downloading,
    Paused,
    Working,
    NeedsRestart,
    Failed,
}

internal val ComponentPhase.isInstalled: Boolean
    get() = this == ComponentPhase.Installed ||
        this == ComponentPhase.UpdateAvailable ||
        this == ComponentPhase.NeedsRestart

internal data class ComponentAction(
    val label: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    /** 需要二次确认的破坏性行动，例如移除已下载字体包 */
    val destructive: Boolean = false,
)

internal data class ComponentEntry(
    val id: String,
    val category: ComponentCategory,
    val title: String,
    val summary: String,
    val icon: ImageVector? = null,
    /** 当前（或目标）版本号 */
    val version: String? = null,
    /** 可更新到的目标版本号，展示为「当前 → 目标」 */
    val targetVersion: String? = null,
    /** 内容构成补充说明，例如核心库/Geo 规则份数 */
    val contentSummary: String? = null,
    /** 安装包/已安装占用 */
    val sizeBytes: Long? = null,
    /** 有更新时新安装包的体积 */
    val updateSizeBytes: Long? = null,
    val installedSizeBytes: Long? = null,
    val phase: ComponentPhase,
    val statusLabel: String,
    /** 0f..1f，仅在下载中或安装中展示 */
    val progress: Float? = null,
    val progressText: String? = null,
    /** 补充说明或失败原因 */
    val detail: String? = null,
    val primaryAction: ComponentAction? = null,
    val secondaryAction: ComponentAction? = null,
    val onOpenDetails: (() -> Unit)? = null,
)

/** 组件管理内部可进入的详情页 */
internal enum class ComponentDetail { Kernel, LinuxEnv, Terminal }

/** 组件 provider 可用的宿主能力，后续组件只依赖这一层 */
internal class ComponentHost(
    val context: Context,
    val repo: Repository,
    val vm: ProfileViewModel,
    val openDetails: (ComponentDetail) -> Unit,
)

internal interface ComponentProvider {
    val id: String

    @Composable
    fun entries(host: ComponentHost): List<ComponentEntry>
}

/**
 * 组件注册表：新组件在这里登记 provider 后，
 * 分类筛选、已下载统计、检查更新与卡片渲染会自动生效。
 */
internal object ComponentRegistry {
    val providers: List<ComponentProvider> = listOf(
        KernelComponentProvider,
        LinuxEnvComponentProvider,
        FontComponentProvider,
    )
}

@Composable
internal fun rememberComponentEntries(host: ComponentHost): List<ComponentEntry> {
    val result = ArrayList<ComponentEntry>()
    for (provider in ComponentRegistry.providers) {
        result += provider.entries(host)
    }
    return result
}
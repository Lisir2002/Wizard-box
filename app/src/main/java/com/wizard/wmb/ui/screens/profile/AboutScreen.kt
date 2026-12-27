package com.wizard.wmb.ui.screens.profile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wizard.wmb.BuildConfig
import com.wizard.wmb.R
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.Momo3D
import com.wizard.wmb.ui.components.MomoReaction
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardInfoRow
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.vm.ProfileViewModel
import kotlinx.coroutines.delay

/**
 * 关于页：品牌身份、吉祥物「盒灵 · 墨墨」、运行档案、组件致谢与合规说明。
 *
 * 结构按主流关于页约定组织：顶部身份 + 版本 + 更新入口（对应华为关于页的图标/名称/版本号），
 * 中段品牌故事与吉祥物人设，底段放可核对的事实、开源许可与反馈入口。
 * 所有版本与运行状态都取自构建产物和运行时，不写死文案。
 */
@Composable
internal fun AboutScreen(
    repo: Repository,
    onBack: () -> Unit,
    onOpenUpdate: () -> Unit,
) {
    val t = LocalTokens.current
    val uriHandler = LocalUriHandler.current
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val kernelStatus = state.kernelStatus
    val lineName = state.lineName
    val nodes = state.nodes
    val appName = stringResource(R.string.app_name)

    ProfileSubPage(title = ProfilePage.About.title, onBack = onBack) {
        Spacer(modifier = Modifier.height(WizardSpace.sm))
        BrandHeroCard(
            appName = appName,
            onOpenUpdate = onOpenUpdate,
        )

        // 萌宠 IP：盒灵墨墨的人设与品牌故事
        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "认识魔盒里的墨墨")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                Text(
                    text = "盒灵 · 墨墨",
                    style = WizardType.bodyStrong,
                    color = t.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "住在魔盒里的小盒灵。盒盖翘角是它的耳朵，四芒星是它的天线；现在它真的站在你面前了，拖动转个身，点一点它会有回应。",
                    style = WizardType.captionLarge,
                    color = t.textSecondary,
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TraitChip("好奇")
                    TraitChip("靠谱")
                    TraitChip("爱收纳")
                }

                Spacer(modifier = Modifier.height(12.dp))
                WizardDivider()
                Spacer(modifier = Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(width = 3.dp, height = 30.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0xFF9B87F5), Color(0xFF72C7FF)),
                                ),
                            ),
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "“别急，让我翻翻盒子。”",
                            style = WizardType.footnote,
                            color = t.textPrimary,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "一盒万象 · 随取随用 —— 打开它，工具、连接与灵感都在里面。",
                            style = WizardType.caption,
                            color = t.textSecondary,
                        )
                    }
                }
            }
        }

        // 运行档案：能核对的事实
        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "这只魔盒")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 14.dp)) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    StatCell(
                        label = "版本号",
                        value = BuildConfig.VERSION_NAME,
                        modifier = Modifier.weight(1f),
                    )
                    StatCell(
                        label = "构建版本",
                        value = BuildConfig.VERSION_CODE.toString(),
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                WizardDivider()
                Spacer(modifier = Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    StatCell(
                        label = "内核组件",
                        value = kernelStatusText(kernelStatus),
                        modifier = Modifier.weight(1f),
                    )
                    StatCell(
                        label = "节点数量",
                        value = "${nodes.size} 个",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                WizardDivider()
                WizardInfoRow(label = "门户线路", value = lineName)
                WizardDivider()
                WizardInfoRow(label = "构建时间", value = BuildConfig.BUILD_STAMP)
            }
        }

        // 组成与致谢
        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "魔盒里的家当")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 6.dp)) {
                CreditLine(title = "mihomo", note = "代理内核，负责协议解析与隧道转发")
                WizardDivider()
                CreditLine(title = "haze", note = "底部胶囊的玻璃材质与折射")
                WizardDivider()
                CreditLine(title = "Jetpack Compose · OkHttp", note = "界面与网络请求")
                WizardDivider()
                CreditLine(
                    title = "开源字体",
                    note = "思源宋体、霞鹜文楷、得意黑、霞鹜漫黑，均按 SIL OFL 分发，按需下载",
                )
            }
        }

        // 隐私与合规：拆成可扫读的事实点
        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "隐私与合规")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                PrivacyLine("不收集使用数据，不含广告与第三方统计")
                PrivacyLine("订阅、节点与套餐由你登录的服务方提供，应用只按其接口读写")
                PrivacyLine("启动及更新时访问 GitHub 发布页检查版本，内核与字体资源同样从发布页下载")
                PrivacyLine("运行日志与崩溃记录仅保存在应用私有目录，可自行导出排查")
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "请遵守所在地法律法规与所接入服务的条款使用本应用。",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
        }

        // 开源与反馈
        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "开源与反馈")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                WizardNavRow(
                    title = "更新日志",
                    subtitle = "看看魔盒里又装进了什么",
                    icon = WizardIcons.refresh,
                    onClick = onOpenUpdate,
                )
                WizardDivider()
                WizardNavRow(
                    title = "项目主页",
                    subtitle = "github.com/Lisir2002/Wizard-box",
                    icon = WizardIcons.globe,
                    onClick = {
                        runCatching { uriHandler.openUri("https://github.com/Lisir2002/Wizard-box") }
                    },
                )
                WizardDivider()
                WizardNavRow(
                    title = "问题反馈",
                    subtitle = "遇到问题或想许愿新工具，来提 Issue",
                    icon = WizardIcons.chat,
                    onClick = {
                        runCatching { uriHandler.openUri("https://github.com/Lisir2002/Wizard-box/issues") }
                    },
                )
                WizardDivider()
                WizardNavRow(
                    title = "开源许可",
                    subtitle = "第三方组件与字体授权说明",
                    icon = WizardIcons.bulb,
                    onClick = {
                        runCatching {
                            uriHandler.openUri("https://github.com/Lisir2002/Wizard-box/blob/main/THIRD_PARTY_NOTICES.md")
                        }
                    },
                )
            }
        }

        // 页脚签名
        Spacer(modifier = Modifier.height(WizardSpace.lg))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF9B87F5)),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "一盒万象 · 随取随用",
                    style = WizardType.footnote,
                    color = t.textTertiary,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "© 2026 $appName · 构建 ${BuildConfig.BUILD_STAMP} · 签名 CN=Wizard MagicBox",
                style = WizardType.footnote,
                color = t.textTertiary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 顶部品牌主视觉：可交互的 3D 墨墨 + 名称 + 版本 + 定位 + 检查更新 */
@Composable
private fun BrandHeroCard(
    appName: String,
    onOpenUpdate: () -> Unit,
) {
    val t = LocalTokens.current
    val shape = RoundedCornerShape(28.dp)
    val violet = Color(0xFF9B87F5)
    val azure = Color(0xFF72C7FF)
    val phrases = remember {
        mapOf(
            MomoReaction.HeadPat to listOf(
                "嘿嘿，好舒服～",
                "耳朵会自己动哦",
                "再摸一下也不是不行",
                "墨墨今天也元气满满",
            ),
            MomoReaction.BellyPoke to listOf(
                "想要什么？我翻翻盒子！",
                "星徽亮了一下，灵感来了",
                "交给我吧，马上找到",
            ),
            MomoReaction.Wave to listOf(
                "你好呀，我是墨墨！",
                "嗨，今天也一起打开魔盒吧",
                "有事尽管叫我～",
            ),
            MomoReaction.BoxOpen to listOf(
                "魔盒打开啦，看看里面有什么",
                "星芒升起来了，灵感正在冒泡",
                "别急，我先帮你把工具排好队",
            ),
        )
    }
    var bubbleText by remember { mutableStateOf("") }
    var bubbleVisible by remember { mutableStateOf(false) }
    var bubbleCount by remember { mutableIntStateOf(0) }
    var reactionIndex by remember { mutableIntStateOf(0) }
    LaunchedEffect(bubbleCount) {
        if (bubbleCount == 0) return@LaunchedEffect
        delay(2100)
        bubbleVisible = false
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        violet.copy(alpha = if (t.isDark) 0.26f else 0.18f),
                        azure.copy(alpha = if (t.isDark) 0.12f else 0.12f),
                        t.bgSurface,
                        t.bgSurface,
                    ),
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(264.dp),
                contentAlignment = Alignment.Center,
            ) {
                // 舞台内再叠一层柔和光晕，让 3D 墨墨与卡片底色自然衔接
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(250.dp)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(
                                    violet.copy(alpha = if (t.isDark) 0.20f else 0.14f),
                                    azure.copy(alpha = 0.06f),
                                    Color.Transparent,
                                ),
                            ),
                        ),
                )
                Momo3D(
                    modifier = Modifier.fillMaxWidth().height(260.dp),
                    initialClip = "Idle",
                    initialLoop = true,
                    cameraDistance = 3.35f,
                    cameraHeight = 1.40f,
                    lookAtY = 1.10f,
                    interactive = true,
                    onReaction = { reaction ->
                        val pool = phrases[reaction].orEmpty()
                        if (pool.isNotEmpty()) {
                            bubbleText = pool[reactionIndex % pool.size]
                            reactionIndex++
                            bubbleVisible = true
                            bubbleCount++
                        }
                    },
                )
                androidx.compose.animation.AnimatedVisibility(
                    visible = bubbleVisible,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 4.dp, end = 2.dp),
                    enter = fadeIn(tween(140)) + scaleIn(
                        initialScale = 0.80f,
                        transformOrigin = TransformOrigin(0.15f, 1f),
                        animationSpec = tween(190),
                    ),
                    exit = fadeOut(tween(180)) + scaleOut(
                        targetScale = 0.90f,
                        transformOrigin = TransformOrigin(0.15f, 1f),
                        animationSpec = tween(180),
                    ),
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = 156.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(t.bgRaised)
                            .border(1.dp, t.border, RoundedCornerShape(16.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = bubbleText,
                            style = WizardType.captionLarge,
                            color = t.textPrimary,
                        )
                    }
                }
            }
            Text(
                text = appName,
                style = WizardType.title,
                color = t.textPrimary,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                VersionPill("v${BuildConfig.VERSION_NAME}")
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "一盒万象 · 随取随用",
                    style = WizardType.captionLarge,
                    color = t.textSecondary,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "把连接、终端、对话与灵感，都收进同一只魔盒。",
                style = WizardType.body,
                color = t.textSecondary,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(violet),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "拖动转个身 · 摸摸头 / 戳肚皮 / 碰盒子",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                WizardButton(
                    text = "检查更新",
                    onClick = onOpenUpdate,
                    modifier = Modifier.weight(1f),
                    style = WizardButtonStyle.Primary,
                )
            }
        }
    }
}

@Composable
private fun VersionPill(text: String) {
    val t = LocalTokens.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(t.bgFill)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(text = text, style = WizardType.caption, color = t.textSecondary)
    }
}

@Composable
private fun TraitChip(text: String) {
    val t = LocalTokens.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(t.bgFill)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text = text, style = WizardType.caption, color = t.textSecondary)
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    Column(modifier = modifier) {
        Text(text = label, style = WizardType.caption, color = t.textTertiary)
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = WizardType.bodyStrong,
            color = t.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PrivacyLine(text: String) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier.padding(vertical = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 7.dp)
                .size(5.dp)
                .clip(CircleShape)
                .background(if (t.isDark) Color(0xFF72C7FF) else Color(0xFF9B87F5)),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = text,
            style = WizardType.captionLarge,
            color = t.textSecondary,
        )
    }
}

/** 组成清单一行：名称加一句它在应用里做什么 */
@Composable
private fun CreditLine(title: String, note: String) {
    val t = LocalTokens.current
    Column(modifier = Modifier.padding(vertical = 10.dp)) {
        Text(text = title, style = WizardType.bodyStrong, color = t.textPrimary)
        Spacer(modifier = Modifier.height(2.dp))
        Text(text = note, style = WizardType.captionLarge, color = t.textSecondary)
    }
}
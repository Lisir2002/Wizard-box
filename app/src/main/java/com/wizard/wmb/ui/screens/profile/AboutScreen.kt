package com.wizard.wmb.ui.screens.profile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.rotate
import com.wizard.wmb.BuildConfig
import com.wizard.wmb.R
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.ColorTokens
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardMotion
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.successColor

/**
 * 关于页：只讲品牌与构建本身。
 *
 * 结构：应用图标主视觉 Hero（名称、slogan、版本胶囊、更新入口）→ 构建信息（长按复制）→
 * 品牌故事 / 功能理念（可折叠）→ 组件致谢（可折叠）→ 隐私合规 → 开源链接 → 页脚。
 * 页面只展示静态品牌与构建信息，不收集账号或运行状态，也不依赖外部 ViewModel。
 */
@Composable
internal fun AboutScreen(
    onBack: () -> Unit,
    onOpenUpdate: () -> Unit,
) {
    val t = LocalTokens.current
    val appName = stringResource(R.string.app_name)
    val clipboard = LocalContext.current.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val haptic = LocalHapticFeedback.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1800)
            copied = false
        }
    }

    ProfileSubPage(title = ProfilePage.About.title, onBack = onBack) {
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        BrandHero(
            appName = appName,
            onOpenUpdate = onOpenUpdate,
        )

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "构建信息")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        BuildInfoCard(
            copied = copied,
            onLongPress = {
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "版本信息",
                        AboutContent.copyText(
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE,
                            BuildConfig.BUILD_STAMP,
                        ),
                    ),
                )
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                copied = true
            },
        )

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "关于魔盒")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        ExpandableCard(
            title = "品牌故事与理念",
            subtitle = "这只魔盒从哪里来，想做成什么样",
            icon = WizardIcons.spark,
        ) {
            Column {
                AboutContent.storyParagraphs.forEachIndexed { index, paragraph ->
                    if (index > 0) Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Text(
                        text = paragraph,
                        style = WizardType.body,
                        color = t.textSecondary,
                    )
                }
                Spacer(modifier = Modifier.height(WizardSpace.md))
                WizardDivider()
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                AboutContent.principles.forEach { principle ->
                    Row(
                        modifier = Modifier.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 7.dp)
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(accentColor(t)),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = principle.title,
                                style = WizardType.bodyStrong,
                                color = t.textPrimary,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = principle.note,
                                style = WizardType.captionLarge,
                                color = t.textSecondary,
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "组件致谢")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        ExpandableCard(
            title = "魔盒里的家当",
            subtitle = "mihomo、haze、Compose、开源字体等",
            icon = WizardIcons.bulb,
        ) {
            Column {
                AboutContent.credits.forEachIndexed { index, credit ->
                    if (index > 0) {
                        WizardDivider()
                    }
                    CreditLine(title = credit.title, note = credit.note)
                }
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "隐私与合规")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                AboutContent.privacyPoints.forEach { PrivacyLine(it) }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = AboutContent.LEGAL_NOTE,
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
        }

        Spacer(modifier = Modifier.height(WizardSpace.lg))
        SectionTitle(text = "开源与反馈")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                AboutContent.links.forEachIndexed { index, link ->
                    if (index > 0) WizardDivider()
                    AboutLinkRow(
                        title = link.title,
                        subtitle = link.subtitle,
                        url = link.url,
                        icon = when (index) {
                            0 -> WizardIcons.globe
                            1 -> WizardIcons.chat
                            else -> WizardIcons.bulb
                        },
                    )
                }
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
                        .background(accentColor(t)),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = AboutContent.SLOGAN,
                    style = WizardType.footnote,
                    color = t.textTertiary,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = AboutContent.footerSignature,
                style = WizardType.footnote,
                color = t.textTertiary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun accentColor(t: ColorTokens): Color =
    if (t.isDark) Color(0xFF72C7FF) else Color(0xFF9B87F5)

/**
 * Hero：应用图标唯一主视觉 + 名称 + slogan + 版本胶囊 + 检查更新。
 * 进入时轻微上浮淡入，按压卡片有回弹缩放；配色按明暗主题调整紫色与天蓝色光晕强度。
 */
@Composable
private fun BrandHero(
    appName: String,
    onOpenUpdate: () -> Unit,
) {
    val t = LocalTokens.current
    val shape = RoundedCornerShape(30.dp)
    val violet = Color(0xFF9B87F5)
    val azure = Color(0xFF72C7FF)
    var appeared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { appeared = true }
    val enter by animateFloatAsState(
        targetValue = if (appeared) 1f else 0f,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutHeroEnter",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutHeroPress",
    )
    val baseAlpha = if (t.isDark) 1f else 0.85f

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = enter
                translationY = (1f - enter) * 24f
                scaleX = press
                scaleY = press
            }
            .clip(shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onOpenUpdate,
            )
            .background(t.bgSurface)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        violet.copy(alpha = 0.26f * baseAlpha),
                        azure.copy(alpha = 0.12f * baseAlpha),
                        t.bgSurface,
                    ),
                ),
            )
            .border(1.dp, t.border.copy(alpha = 0.7f), shape),
    ) {
        // 顶部柔光：只做一层低透明度径向渐变，避免装饰堆砌
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            azure.copy(alpha = if (t.isDark) 0.18f else 0.12f),
                            Color.Transparent,
                        ),
                        radius = 420f,
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_momo_avatar),
                contentDescription = "$appName 应用图标",
                modifier = Modifier
                    .size(104.dp)
                    .shadow(
                        elevation = 18.dp,
                        shape = RoundedCornerShape(24.dp),
                        ambientColor = violet.copy(alpha = 0.38f),
                        spotColor = azure.copy(alpha = 0.30f),
                    )
                    .clip(RoundedCornerShape(24.dp))
                    .border(
                        width = 1.dp,
                        color = Color.White.copy(alpha = if (t.isDark) 0.18f else 0.55f),
                        shape = RoundedCornerShape(24.dp),
                    ),
            )
            Spacer(modifier = Modifier.height(18.dp))
            Text(
                text = appName,
                style = WizardType.title,
                color = t.textPrimary,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = AboutContent.SLOGAN,
                style = WizardType.captionLarge,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(10.dp))
            VersionPill("v${BuildConfig.VERSION_NAME}")
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = AboutContent.INTRO,
                style = WizardType.body,
                color = t.textSecondary,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(22.dp))
            WizardButton(
                text = "检查更新",
                onClick = onOpenUpdate,
                modifier = Modifier.fillMaxWidth(),
                style = WizardButtonStyle.Primary,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "有新版魔盒时会在这里提醒你",
                    style = WizardType.caption,
                    color = t.textTertiary,
                    textAlign = TextAlign.Center,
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
            .border(1.dp, t.border.copy(alpha = 0.6f), RoundedCornerShape(50))
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(text = text, style = WizardType.caption, color = t.textSecondary)
    }
}

/** 版本/构建号/构建时间；整张卡片长按复制并给轻触反馈 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BuildInfoCard(
    copied: Boolean,
    onLongPress: () -> Unit,
) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutBuildPress",
    )
    val hintColor by animateColorAsState(
        targetValue = if (copied) t.successColor else t.textTertiary,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutCopyHint",
    )
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleX = press
                    scaleY = press
                }
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = {},
                    onLongClick = onLongPress,
                )
                .padding(horizontal = WizardSpace.md, vertical = 14.dp),
        ) {
            BuildRow(label = "版本号", value = BuildConfig.VERSION_NAME)
            Spacer(modifier = Modifier.height(10.dp))
            WizardDivider()
            Spacer(modifier = Modifier.height(10.dp))
            BuildRow(label = "构建号", value = BuildConfig.VERSION_CODE.toString())
            Spacer(modifier = Modifier.height(10.dp))
            WizardDivider()
            Spacer(modifier = Modifier.height(10.dp))
            BuildRow(label = "构建时间", value = BuildConfig.BUILD_STAMP)
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = if (copied) "已复制版本信息" else "长按卡片复制版本信息",
                style = WizardType.caption,
                color = hintColor,
            )
        }
    }
}

@Composable
private fun BuildRow(label: String, value: String) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = WizardType.captionLarge, color = t.textTertiary)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = WizardType.bodyStrong,
            color = t.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 可展开卡片：整行可点、48dp 点击区，展开时高度平滑过渡并旋转箭头 */
@Composable
private fun ExpandableCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    content: @Composable () -> Unit,
) {
    val t = LocalTokens.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val arrow by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutExpandArrow",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(
        targetValue = if (pressed) 0.99f else 1f,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutExpandPress",
    )
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize()
                .graphicsLayer {
                    scaleX = press
                    scaleY = press
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = { expanded = !expanded },
                    )
                    .padding(horizontal = WizardSpace.md, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = t.textSecondary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = title, style = WizardType.bodyStrong, color = t.textPrimary)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = WizardType.caption,
                        color = t.textTertiary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = WizardIcons.chevronDown,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = t.textTertiary,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(arrow),
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(
                    modifier = Modifier.padding(
                        start = WizardSpace.md,
                        end = WizardSpace.md,
                        bottom = WizardSpace.md,
                    ),
                ) {
                    WizardDivider()
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    content()
                }
            }
        }
    }
}

/** 链接行：按压时有轻微底色与箭头位移反馈，整行 56dp 以上点击区域 */
@Composable
private fun AboutLinkRow(
    title: String,
    subtitle: String,
    url: String,
    icon: ImageVector,
) {
    val t = LocalTokens.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val bg by animateColorAsState(
        targetValue = if (pressed) t.bgFill else Color.Transparent,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutLinkBg",
    )
    val arrowTint by animateColorAsState(
        targetValue = if (pressed) t.textPrimary else t.textTertiary,
        animationSpec = WizardMotion.springSpec(),
        label = "aboutLinkArrow",
    )
    val uriHandler = LocalUriHandler.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = { runCatching { uriHandler.openUri(url) } },
            )
            .padding(horizontal = WizardSpace.md, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = t.textSecondary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = WizardType.caption,
                color = t.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = WizardIcons.chevronRight,
            contentDescription = "打开链接",
            tint = arrowTint,
            modifier = Modifier.size(20.dp),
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
                .background(accentColor(t)),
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

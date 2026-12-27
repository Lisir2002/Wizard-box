package com.wizard.wmb.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.sceneview.ModelLoadState
import io.github.sceneview.SceneView
import io.github.sceneview.SurfaceType
import io.github.sceneview.math.Position
import io.github.sceneview.math.Rotation
import io.github.sceneview.node.ModelNode as SceneModelNode
import io.github.sceneview.rememberCameraNode
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberEnvironment
import io.github.sceneview.rememberEnvironmentLoader
import io.github.sceneview.rememberMainLightNode
import io.github.sceneview.rememberModelLoadState
import io.github.sceneview.rememberModelLoader
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** 3D 墨墨可触发的骨骼动画段；时长与 momo.glb 中的 clip 一致。 */
enum class MomoReaction(
    val clip: String,
    val durationMillis: Int,
) {
    HeadPat("HeadPat", 1400),
    BellyPoke("BellyPoke", 1400),
    Wave("Wave", 1800),
    BoxOpen("BoxOpen", 1900),
}

/**
 * 3D 品牌形象「墨墨」的 Compose + Filament 宿主。
 *
 * - 只渲染真实 GLB（`assets/models/momo.glb`），不提供 2D 降级；
 * - 加载中保持透明，失败时给出重试入口；
 * - 交互模式下左右拖动可转动身体，点按头部 / 肚皮 / 盒侧 / 手侧触发骨骼动画。
 */
@Composable
fun Momo3D(
    modifier: Modifier = Modifier,
    initialClip: String = "Idle",
    initialLoop: Boolean = true,
    cameraDistance: Float = 3.6f,
    cameraHeight: Float = 1.32f,
    lookAtY: Float = 1.10f,
    interactive: Boolean = false,
    onFirstFrame: (() -> Unit)? = null,
    onReady: (() -> Unit)? = null,
    onReaction: ((MomoReaction) -> Unit)? = null,
    onSkip: (() -> Unit)? = null,
) {
    var retryToken by remember { mutableIntStateOf(0) }
    key(retryToken) {
        Momo3DContent(
            modifier = modifier,
            initialClip = initialClip,
            initialLoop = initialLoop,
            cameraDistance = cameraDistance,
            cameraHeight = cameraHeight,
            lookAtY = lookAtY,
            interactive = interactive,
            onFirstFrame = onFirstFrame,
            onReady = onReady,
            onReaction = onReaction,
            onSkip = onSkip,
            onRetry = { retryToken++ },
        )
    }
}

@Composable
private fun Momo3DContent(
    modifier: Modifier,
    initialClip: String,
    initialLoop: Boolean,
    cameraDistance: Float,
    cameraHeight: Float,
    lookAtY: Float,
    interactive: Boolean,
    onFirstFrame: (() -> Unit)?,
    onReady: (() -> Unit)?,
    onReaction: ((MomoReaction) -> Unit)?,
    onSkip: (() -> Unit)?,
    onRetry: () -> Unit,
) {
    val engine = rememberEngine()
    val modelLoader = rememberModelLoader(engine)
    val environmentLoader = rememberEnvironmentLoader(engine)
    val environment = rememberEnvironment(environmentLoader, isOpaque = false)
    val modelState = rememberModelLoadState(modelLoader, MODEL_ASSET)
    val cameraNode = rememberCameraNode(engine) {
        // 新模型含右侧魔盒的水平包围盒 [-0.70, 1.18]，镜头右移 0.14 使猫身与魔盒整体居中
        position = Position(CAMERA_X, cameraHeight, cameraDistance)
        lookAt(Position(CAMERA_X, lookAtY, 0f))
    }
    val mainLight = rememberMainLightNode(engine) {
        intensity = 14_000f
        color = io.github.sceneview.math.Color(1f, 0.96f, 0.98f, 1f)
    }
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val nodeRef = remember { AtomicReference<SceneModelNode?>(null) }
    val reactionJob = remember { AtomicReference<Job?>(null) }
    val firstFrameSeen = remember { AtomicBoolean(false) }
    var yaw by remember { mutableFloatStateOf(-10f) }

    LaunchedEffect(modelState) {
        if (modelState is ModelLoadState.Ready) onReady?.invoke()
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when (modelState) {
            is ModelLoadState.Loading -> MomoLoadingPlaceholder()
            is ModelLoadState.Failed -> MomoLoadFailed(
                error = modelState.error,
                onRetry = onRetry,
                onSkip = onSkip,
            )
            is ModelLoadState.Ready -> {
                SceneView(
                    modifier = Modifier.fillMaxSize(),
                    surfaceType = SurfaceType.TextureSurface,
                    engine = engine,
                    modelLoader = modelLoader,
                    environmentLoader = environmentLoader,
                    isOpaque = false,
                    environment = environment,
                    mainLightNode = mainLight,
                    cameraNode = cameraNode,
                    cameraManipulator = null,
                    autoCenterContent = false,
                    autoFitContent = false,
                    onFrame = {
                        if (firstFrameSeen.compareAndSet(false, true)) onFirstFrame?.invoke()
                    },
                ) {
                    ModelNode(
                        modelInstance = modelState.instance,
                        autoAnimate = false,
                        animationName = null,
                        centerOrigin = null,
                        position = Position(0f, 0f, 0f),
                        rotation = Rotation(y = yaw),
                        isEditable = false,
                        apply = {
                            nodeRef.set(this)
                            isTouchable = false
                        },
                    )
                    LaunchedEffect(modelState, initialClip) {
                        val node = nodeRef.get() ?: return@LaunchedEffect
                        node.playingAnimations.clear()
                        node.playAnimation(initialClip, speed = 1f, loop = initialLoop)
                    }
                }

                if (interactive) {
                    val trigger: (MomoReaction) -> Unit = { reaction ->
                        val node = nodeRef.get()
                        if (node != null) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onReaction?.invoke(reaction)
                            reactionJob.get()?.cancel()
                            reactionJob.set(
                                scope.launch {
                                    node.playingAnimations.clear()
                                    node.playAnimation(reaction.clip, speed = 1f, loop = false)
                                    delay(reaction.durationMillis.toLong())
                                    node.playingAnimations.clear()
                                    node.playAnimation("Idle", speed = 1f, loop = true)
                                },
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val slop = viewConfiguration.touchSlop
                                    var dragged = false
                                    var totalX = 0f
                                    var totalY = 0f
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) {
                                            if (!dragged) {
                                                val fy = (change.position.y / size.height).coerceIn(0f, 1f)
                                                val fx = (change.position.x / size.width).coerceIn(0f, 1f)
                                                trigger(reactionForTap(fx, fy))
                                            }
                                            break
                                        }
                                        val dx = change.position.x - change.previousPosition.x
                                        val dy = change.position.y - change.previousPosition.y
                                        totalX += dx
                                        totalY += dy
                                        if (!dragged && (abs(totalX) > slop || abs(totalY) > slop)) {
                                            if (abs(totalX) > abs(totalY) * 1.08f) {
                                                dragged = true
                                            } else {
                                                // 纵向滑动交给页面滚动，不抢事件
                                                break
                                            }
                                        }
                                        if (dragged) {
                                            yaw = (yaw + dx * 0.34f).coerceIn(-52f, 52f)
                                            change.consume()
                                        }
                                    }
                                }
                            },
                    )
                }
            }
        }
    }
}

private fun reactionForTap(fractionX: Float, fractionY: Float): MomoReaction = when {
    fractionY < 0.36f -> MomoReaction.HeadPat
    fractionY < 0.67f -> MomoReaction.BellyPoke
    fractionX > 0.56f -> MomoReaction.BoxOpen
    else -> MomoReaction.Wave
}

@Composable
private fun MomoLoadingPlaceholder() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize(0.62f)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        listOf(
                            Color(0xFF9B87F5).copy(alpha = 0.20f),
                            Color(0xFF72C7FF).copy(alpha = 0.07f),
                            Color.Transparent,
                        ),
                    ),
                ),
        )
    }
}

@Composable
private fun MomoLoadFailed(
    error: Throwable,
    onRetry: () -> Unit,
    onSkip: (() -> Unit)?,
) {
    val t = LocalTokens.current
    Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "3D 墨墨暂时没有醒来",
            style = WizardType.bodyStrong,
            color = t.textPrimary,
            textAlign = TextAlign.Center,
        )
        Text(
            text = error.message?.take(90).orEmpty().ifBlank { "设备未能完成 3D 模型加载" },
            style = WizardType.caption,
            color = t.textTertiary,
            textAlign = TextAlign.Center,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(t.bgRaised)
                    .border(1.dp, t.border, RoundedCornerShape(50))
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 18.dp, vertical = 9.dp),
            ) {
                Text(text = "重试", style = WizardType.captionLarge, color = t.textPrimary)
            }
            if (onSkip != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .border(1.dp, t.border.copy(alpha = 0.7f), RoundedCornerShape(50))
                        .clickable(onClick = onSkip)
                        .padding(horizontal = 18.dp, vertical = 9.dp),
                ) {
                    Text(text = "跳过", style = WizardType.captionLarge, color = t.textSecondary)
                }
            }
        }
    }
}

private const val MODEL_ASSET = "models/momo.glb"

/** 模型包围盒中心略偏右（魔盒在 +X 侧），相机 X 轴随之对齐。 */
private const val CAMERA_X = 0.14f
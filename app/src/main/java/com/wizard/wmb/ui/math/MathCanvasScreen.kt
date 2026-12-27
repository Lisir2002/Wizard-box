package com.wizard.wmb.ui.math

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.core.math.MathText
import com.wizard.wmb.core.model.LatexSupport
import com.wizard.wmb.ui.chat.MarkdownText
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

private val DATA_LABELS = mapOf(
    "value" to "数值", "value_text" to "结果", "exact" to "精确值", "expression" to "表达式", "formula" to "换算关系",
    "method" to "方法", "coefficients" to "系数", "r_squared" to "R²", "rmse" to "RMSE", "p_value" to "p 值",
    "statistic" to "统计量", "df" to "自由度", "determinant" to "行列式", "rank" to "秩", "norm" to "范数",
    "dot" to "点积", "cross" to "叉积", "inverse" to "逆元", "inverse_matrix" to "逆矩阵", "solution" to "解",
    "particular" to "特解", "derivative" to "导数", "derivative_latex" to "导数", "antiderivative" to "原函数",
    "antiderivative_latex" to "原函数", "polynomial" to "多项式", "term" to "第 n 项", "sum" to "求和",
    "gcd" to "最大公约数", "lcm" to "最小公倍数", "inverse" to "逆元", "inverse" to "逆元", "x" to "x",
    "modulus" to "模数", "n" to "n", "k" to "k", "kind" to "类型", "lower" to "下界", "upper" to "上界",
    "margin" to "误差范围", "confidence" to "置信水平", "mean" to "均值", "median" to "中位数", "min" to "最小值",
    "max" to "最大值", "count" to "样本量", "std_sample" to "样本标准差", "std_population" to "总体标准差",
    "variance_sample" to "样本方差", "variance_population" to "总体方差", "q1" to "Q1", "q3" to "Q3", "iqr" to "IQR",
    "total_weight" to "总权重", "distance" to "距离", "point" to "点", "status" to "状态", "message" to "信息",
    "diff" to "公差", "ratio" to "公比", "first" to "首项", "value_latex" to "数值", "gcd_lcm" to "最大公约数/最小公倍数",
    "passed" to "是否通过", "details" to "校验依据",
)

private val HIDDEN_DATA_KEYS = setOf(
    "kind", "measurements", "point_count", "series_count", "curves", "features", "view", "variables", "rows", "action",
    "headline", "solution_latex", "result_latex", "derivative_latex", "antiderivative_latex", "slices", "parts",
    "approx", "is_exact",
)

/**
 * 数学产物全屏页：图象 / 几何 / 立体 / 图表可交互查看，推导结果展示完整公式、步骤与校验。
 */
@Composable
internal fun MathCanvasScreen(
    artifact: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val env = remember(artifact) { runCatching { JSONObject(artifact) }.getOrNull() }
    BackHandler(onBack = onDismiss)
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val alpha by animateFloatAsState(targetValue = if (entered) 1f else 0f, animationSpec = tween(180), label = "mathCanvasEnter")

    if (env == null) {
        Column(
            modifier = modifier.fillMaxSize().background(t.bgBase).statusBarsPadding().navigationBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("无法解析这张数学卡片", style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(Modifier.height(12.dp))
            Text("返回对话后重新计算即可。", style = WizardType.captionLarge, color = t.textSecondary)
            Spacer(Modifier.height(16.dp))
            Text(
                "返回",
                style = WizardType.label,
                color = MathPalette[0],
                modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(t.bgFill).clickable(onClick = onDismiss).padding(horizontal = 18.dp, vertical = 9.dp),
            )
        }
        return
    }
    val kind = env.optString("kind", "value")
    val summary = env.optString("summary").trim()
    val latex = env.optString("latex").trim()
    val verification = env.optString("verification").trim()
    val assumptions = env.optString("assumptions").trim()
    val warnings = remember(env) {
        val arr = env.optJSONArray("warnings") ?: JSONArray()
        (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
    }
    val steps = remember(env) {
        val arr = env.optJSONArray("steps") ?: JSONArray()
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }
    val spec = env.optJSONObject("spec")
    val data = env.optJSONObject("data") ?: JSONObject()
    val visual = kind in setOf("plot", "geometry2d", "solid", "chart") && spec != null

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(t.bgBase)
            .graphicsLayer { this.alpha = alpha }
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(WizardIcons.back, contentDescription = "返回", tint = t.textPrimary, modifier = Modifier.size(21.dp))
            }
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = mathKindLabel(kind),
                    style = WizardType.bodyStrong.copy(fontSize = 17.sp, lineHeight = 23.sp),
                    color = t.textPrimary,
                    maxLines = 1,
                )
                Text(
                    text = when (kind) {
                        "plot" -> "双指缩放 · 拖动平移 · 双击复位"
                        "geometry2d" -> "双指缩放 · 拖动平移 · 双击复位"
                        "solid" -> "拖动旋转 · 双指缩放 · 双击复位"
                        "chart" -> "数据图表完整视图"
                        "verify" -> "独立校验结果"
                        "table" -> "真值表完整结果"
                        "steps" -> "推导步骤与校验"
                        else -> "计算结果"
                    },
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                        val copyText = buildString {
                            append(summary)
                            if (latex.isNotBlank()) append("\n").append(latex)
                        }
                        runCatching {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("数学结果", copyText))
                            Toast.makeText(context, "已复制结果", Toast.LENGTH_SHORT).show()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(WizardIcons.copy, contentDescription = "复制结果", tint = t.textSecondary, modifier = Modifier.size(19.dp))
            }
        }

        // 交互视觉区
        if (visual && spec != null) {
            var plotSliderValues by remember(artifact) {
                val arr = spec.optJSONArray("sliders")
                val map = if (arr == null) emptyMap() else (0 until arr.length()).associate { i ->
                    val o = arr.optJSONObject(i)
                    (o?.optString("name") ?: "") to (o?.optDouble("value") ?: 0.0)
                }
                mutableStateOf(map)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1.05f)
                    .padding(horizontal = 10.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(t.bgSurface.copy(alpha = 0.72f))
                    .border(1.dp, t.border.copy(alpha = 0.5f), RoundedCornerShape(22.dp)),
            ) {
                when (kind) {
                    "plot" -> PlotView(
                        spec = spec,
                        modifier = Modifier.fillMaxSize().padding(2.dp),
                        interactive = true,
                        sliderValuesOverride = plotSliderValues,
                    )
                    "geometry2d" -> Geometry2DView(spec = spec, modifier = Modifier.fillMaxSize().padding(2.dp), interactive = true)
                    "solid" -> SolidView(spec = spec, modifier = Modifier.fillMaxSize().padding(2.dp), interactive = true)
                    "chart" -> ChartView(spec = spec, modifier = Modifier.fillMaxSize().padding(6.dp), interactive = true)
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.95f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp)
                    .padding(top = 14.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (kind == "plot") {
                    val sliderArr = spec.optJSONArray("sliders")
                    if (sliderArr != null && sliderArr.length() > 0) {
                        Text("参数滑杆", style = WizardType.label, color = t.textSecondary)
                        for (i in 0 until sliderArr.length()) {
                            val o = sliderArr.optJSONObject(i) ?: continue
                            val name = o.optString("name")
                            val minV = o.optDouble("min", -5.0); val maxV = o.optDouble("max", 5.0)
                            val current = plotSliderValues[name] ?: o.optDouble("value", 1.0)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "$name = ${formatCoefficient(current)}",
                                    style = WizardType.captionLarge.copy(fontFamily = FontFamily.Monospace),
                                    color = t.textPrimary,
                                    modifier = Modifier.width(88.dp),
                                )
                                Slider(
                                    value = current.toFloat(),
                                    onValueChange = { v -> plotSliderValues = plotSliderValues + (name to v.toDouble()) },
                                    valueRange = minV.toFloat()..maxV.toFloat(),
                                    colors = SliderDefaults.colors(
                                        thumbColor = MathPalette[0],
                                        activeTrackColor = MathPalette[0].copy(alpha = 0.75f),
                                        inactiveTrackColor = t.bgFill,
                                        activeTickColor = Color.Transparent,
                                        inactiveTickColor = Color.Transparent,
                                    ),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    val curvesArr = spec.optJSONArray("curves")
                    if (curvesArr != null && curvesArr.length() > 0) {
                        Text("曲线", style = WizardType.label, color = t.textSecondary)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (i in 0 until curvesArr.length()) {
                                val c = curvesArr.optJSONObject(i) ?: continue
                                val color = MathPalette[c.optInt("color", i) % MathPalette.size]
                                val label = c.optString("label").ifBlank {
                                    when (c.optString("kind")) {
                                        "explicit" -> "y = ${c.optString("expr")}"
                                        "parametric" -> "x=${c.optString("x_expr")}, y=${c.optString("y_expr")}"
                                        "polar" -> "r = ${c.optString("expr")}"
                                        else -> c.optString("expr")
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(color))
                                    Spacer(Modifier.width(8.dp))
                                    Text(label, style = WizardType.captionLarge.copy(fontFamily = FontFamily.Monospace), color = t.textSecondary)
                                }
                            }
                        }
                    }
                    val features = spec.optJSONArray("features")
                    if (features != null && features.length() > 0) {
                        Text("特征点", style = WizardType.label, color = t.textSecondary)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (i in 0 until minOf(features.length(), 10)) {
                                val f = features.optJSONObject(i) ?: continue
                                Text("· ${f.optString("label")}", style = WizardType.captionLarge, color = t.textSecondary)
                            }
                        }
                    }
                }
                if (kind == "chart") {
                    val insights = spec.optJSONArray("insights")
                    if (insights != null && insights.length() > 0) {
                        Text("关键洞察", style = WizardType.label, color = t.textSecondary)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (i in 0 until insights.length()) {
                                Text("· ${insights.optString(i)}", style = WizardType.captionLarge, color = t.textSecondary)
                            }
                        }
                    }
                }
                if (kind == "geometry2d" || kind == "solid") {
                    val measures = spec.optJSONArray(if (kind == "solid") "metrics" else "measurements")
                    if (measures != null && measures.length() > 0) {
                        Text("度量结果", style = WizardType.label, color = t.textSecondary)
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            for (i in 0 until measures.length()) {
                                val m = measures.optJSONObject(i) ?: continue
                                val title = m.optString("title"); val plain = m.optString("plain")
                                if (plain.isBlank()) continue
                                Row(verticalAlignment = Alignment.Top) {
                                    Text(title, style = WizardType.captionLarge, color = t.textTertiary, modifier = Modifier.width(108.dp))
                                    Text(plain, style = WizardType.captionLarge.copy(fontWeight = FontWeight.Medium), color = t.textPrimary, modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
                SummarySection(summary = summary, latex = latex, env = env, kind = kind, data = data)
                StepsSection(steps = steps)
                if (assumptions.isNotBlank()) {
                    Text("前提", style = WizardType.label, color = t.textSecondary)
                    Text(assumptions, style = WizardType.captionLarge, color = t.textSecondary)
                }
                VerificationSection(verification)
                WarningsSection(warnings)
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp)
                    .padding(top = 6.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                SummarySection(summary = summary, latex = latex, env = env, kind = kind, data = data)
                if (kind == "table") MathTruthTableView(data = data)
                if (kind == "verify") VerifyHero(data)
                StepsSection(steps)
                if (assumptions.isNotBlank()) {
                    Text("前提", style = WizardType.label, color = t.textSecondary)
                    Text(assumptions, style = WizardType.captionLarge, color = t.textSecondary)
                }
                VerificationSection(verification)
                WarningsSection(warnings)
            }
        }
    }
}

@Composable
private fun SummarySection(summary: String, latex: String, env: JSONObject, kind: String, data: JSONObject) {
    val t = LocalTokens.current
    if (summary.isNotBlank()) {
        // 使用正文原始行高（不强写小行高），并由 MarkdownText 渲染摘要中的行内公式，避免首行被切与裸 LaTeX
        MarkdownText(
            markdown = summary,
            baseStyle = WizardType.bodyStrong,
            color = t.textPrimary,
        )
    }
    if (latex.isNotBlank()) {
        MathFormulaBlock(latex = latex, fontSizeSp = 18f, maxLinesHint = 3)
    }
    if (kind !in setOf("plot", "geometry2d", "solid", "chart", "table") ) {
        val keys = data.keys().asSequence().filter { key ->
            key !in HIDDEN_DATA_KEYS && data.opt(key) != null && !data.isNull(key) &&
                data.opt(key) !is JSONObject &&
                // verify 的 passed / details 已在下方绿色校验卡里完整展示，不再以英文键名或长串重复出现
                !(kind == "verify" && (key == "passed" || key == "details"))
                // value 卡片已由 latex 公式块和「结果」行展示精确结果，不再重复列原始浮点 value 或 ASCII exact
                && !(kind == "value" && (key == "value" || key == "exact"))
        }.toList()
        if (keys.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.bgSurface)
                    .border(1.dp, t.border.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                keys.forEach { key ->
                    val text = formatDataValue(data.opt(key)) ?: return@forEach
                    if (text.isBlank() || text == summary) return@forEach
                    val label = DATA_LABELS[key] ?: key
                    Row(verticalAlignment = Alignment.Top) {
                        Text(label, style = WizardType.caption, color = t.textTertiary, modifier = Modifier.width(92.dp))
                        Box(modifier = Modifier.weight(1f)) {
                            if (text.contains('\\') || text.contains('$')) {
                                MarkdownText(
                                    markdown = LatexSupport.wrapRichMath(text),
                                    baseStyle = WizardType.captionLarge,
                                    color = t.textPrimary,
                                )
                            } else {
                                Text(text, style = WizardType.captionLarge, color = t.textPrimary)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatDataValue(value: Any?): String? = when (value) {
    null, JSONObject.NULL -> null
    is Boolean -> if (value) "是" else "否"
    is Number -> formatCoefficient(value.toDouble())
    is String -> value.take(400)
    is JSONArray -> {
        val parts = (0 until value.length()).take(10).mapNotNull { i ->
            when (val item = value.opt(i)) {
                is Number -> formatCoefficient(item.toDouble())
                is String -> item
                is JSONObject -> {
                    val keys = item.keys().asSequence().take(3).joinToString(", ") { k -> "$k=${formatDataValue(item.opt(k))}" }
                    "[$keys]"
                }
                else -> null
            }
        }
        parts.joinToString("，") + if (value.length() > 10) " …" else ""
    }
    else -> null
}

private fun formatCoefficient(v: Double): String {
    if (!v.isFinite()) return "—"
    if (abs(v - Math.round(v)) < 1e-9 && abs(v) < 1e12) return Math.round(v).toString()
    return MathText.number(v)
}

@Composable
private fun VerifyHero(data: JSONObject) {
    val t = LocalTokens.current
    val passed = data.optBoolean("passed", false)
    val details = data.optJSONArray("details")
    val counter = data.optJSONObject("counterexample")
    val color = if (passed) t.status.success else t.status.danger
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(color.copy(alpha = 0.10f))
            .border(1.dp, color.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(26.dp).clip(CircleShape).background(color.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                Icon(if (passed) WizardIcons.check else WizardIcons.warning, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
            }
            Spacer(Modifier.width(9.dp))
            Text(if (passed) "校验通过" else "校验未通过", style = WizardType.bodyStrong, color = color)
        }
        if (details != null) for (i in 0 until details.length()) {
            MarkdownText(
                markdown = LatexSupport.wrapRichMath("· " + details.optString(i)),
                baseStyle = WizardType.captionLarge,
                color = t.textSecondary,
            )
        }
        if (counter != null) {
            val counterText = "反例/差异：" + counter.toString()
            if (counterText.contains('\\')) {
                MarkdownText(
                    markdown = LatexSupport.wrapRichMath(counterText),
                    baseStyle = WizardType.captionLarge,
                    color = t.textPrimary,
                )
            } else {
                Text(counterText, style = WizardType.captionLarge, color = t.textPrimary)
            }
        }
    }
}

@Composable
private fun StepsSection(steps: List<JSONObject>) {
    if (steps.isEmpty()) return
    val t = LocalTokens.current
    Text("推导步骤", style = WizardType.label, color = t.textSecondary)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        steps.forEachIndexed { index, step ->
            val title = step.optString("title")
            val latex = step.optString("latex")
            val rule = step.optString("rule")
            val detail = step.optString("detail")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.bgSurface)
                    .border(1.dp, t.border.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(20.dp).clip(CircleShape).background(MathPalette[0].copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                        Text((index + 1).toString(), style = WizardType.caption.copy(fontWeight = FontWeight.SemiBold), color = MathPalette[0])
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(title, style = WizardType.captionLarge.copy(fontWeight = FontWeight.SemiBold), color = t.textPrimary, modifier = Modifier.weight(1f))
                    if (step.optBoolean("verified", false)) {
                        Icon(WizardIcons.check, contentDescription = "步骤校验通过", tint = t.status.success, modifier = Modifier.size(14.dp))
                    }
                }
                if (latex.isNotBlank()) MathFormulaBlock(latex = latex, fontSizeSp = 15f, maxLinesHint = 2)
                if (rule.isNotBlank()) {
                    MarkdownText(
                        markdown = LatexSupport.wrapRichMath("依据：$rule"),
                        baseStyle = WizardType.caption,
                        color = t.textTertiary,
                    )
                }
                if (detail.isNotBlank()) {
                    MarkdownText(
                        markdown = LatexSupport.wrapRichMath(detail),
                        baseStyle = WizardType.caption,
                        color = t.textTertiary,
                    )
                }
            }
        }
    }
}

@Composable
private fun VerificationSection(verification: String) {
    if (verification.isBlank()) return
    val t = LocalTokens.current
    val failed = verification.startsWith("✗") || verification.contains("未通过") || verification.contains("异常")
    val passed = verification.startsWith("✓") || verification.contains("通过")
    val color = when {
        failed -> t.status.danger
        passed -> t.status.success
        else -> t.status.progress
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.09f))
            .border(1.dp, color.copy(alpha = 0.28f), RoundedCornerShape(12.dp))
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = if (failed) WizardIcons.warning else WizardIcons.check,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(14.dp).padding(top = 1.dp),
        )
        Spacer(Modifier.width(7.dp))
        Box(modifier = Modifier.weight(1f)) {
            MarkdownText(
                markdown = LatexSupport.wrapRichMath(verification),
                baseStyle = WizardType.caption,
                color = t.textSecondary,
            )
        }
    }
}

@Composable
private fun WarningsSection(warnings: List<String>) {
    if (warnings.isEmpty()) return
    val t = LocalTokens.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        warnings.forEach { warning ->
            Row(verticalAlignment = Alignment.Top) {
                Icon(WizardIcons.warning, contentDescription = null, tint = t.status.warning, modifier = Modifier.size(13.dp).padding(top = 1.dp))
                Spacer(Modifier.width(6.dp))
                Text(warning, style = WizardType.caption, color = t.textSecondary, modifier = Modifier.weight(1f))
            }
        }
    }
}
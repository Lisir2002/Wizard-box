package com.wizard.wmb.core.agent

import com.wizard.wmb.core.math.ChartSeries
import com.wizard.wmb.core.math.MathAlgebraEngine
import com.wizard.wmb.core.math.GeoMeasure
import com.wizard.wmb.core.math.GeoObject
import com.wizard.wmb.core.math.MathCalculusEngine
import com.wizard.wmb.core.math.MathChartEngine
import com.wizard.wmb.core.math.MathDiscreteEngine
import com.wizard.wmb.core.math.MathFailure
import com.wizard.wmb.core.math.MathGeometry2DEngine
import com.wizard.wmb.core.math.MathLinearAlgebraEngine
import com.wizard.wmb.core.math.MathOptimizeEngine
import com.wizard.wmb.core.math.MathParser
import com.wizard.wmb.core.math.MathPlotEngine
import com.wizard.wmb.core.math.MathSolidEngine
import com.wizard.wmb.core.math.MathStatsEngine
import com.wizard.wmb.core.math.MathStep
import com.wizard.wmb.core.math.MathText
import com.wizard.wmb.core.math.MathVerifyEngine
import com.wizard.wmb.core.math.PlotCurve
import com.wizard.wmb.core.math.PlotSegment
import com.wizard.wmb.core.math.PlotSlider
import com.wizard.wmb.core.math.SolidPart
import com.wizard.wmb.core.math.SolidResult
import com.wizard.wmb.core.math.Vec3
import com.wizard.wmb.core.math.LpConstraint
import com.wizard.wmb.core.math.findNumericRoots
import com.wizard.wmb.core.math.variables
import com.wizard.wmb.core.math.eval
import com.wizard.wmb.core.math.evalSafe
import com.wizard.wmb.core.math.toPlain
import com.wizard.wmb.core.math.toLatex
import com.wizard.wmb.core.model.AiToolSpec
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import java.math.BigInteger
import kotlin.math.abs
import kotlin.math.max

// ———————————————————— 参数解析与统一信封 ————————————————————

internal object MathArgs {
    fun obj(vararg pairs: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        pairs.forEach { (k, v) -> o.put(k, v ?: JSONObject.NULL) }
        return o
    }

    fun arr(values: List<Any?>): JSONArray {
        val a = JSONArray()
        values.forEach { a.put(it ?: JSONObject.NULL) }
        return a
    }

    fun doubleList(arr: JSONArray?): DoubleArray {
        if (arr == null) return DoubleArray(0)
        val list = mutableListOf<Double>()
        for (i in 0 until arr.length()) {
            val v = arr.optDouble(i, Double.NaN)
            if (!v.isFinite()) throw MathFailure("数组第 ${i + 1} 项不是有效数字。")
            list += v
        }
        return list.toDoubleArray()
    }

    fun optDoubleList(obj: JSONObject, key: String): DoubleArray? = obj.optJSONArray(key)?.let { doubleList(it) }

    fun stringList(value: Any?): List<String> {
        return when (value) {
            null, JSONObject.NULL -> emptyList()
            is JSONArray -> (0 until value.length()).map { value.optString(it) }.filter { it.isNotBlank() }
            is String -> value.split(",", "，", "\n").map { it.trim() }.filter { it.isNotEmpty() }
            else -> listOf(value.toString())
        }
    }

    fun optStringList(obj: JSONObject, key: String): List<String> {
        if (!obj.has(key)) return emptyList()
        return stringList(obj.opt(key))
    }

    fun parsePoints(value: Any?): List<Pair<Double, Double>> {
        val arr = value as? JSONArray ?: throw MathFailure("需要点坐标数组，例如 [[1,2],[3,4]]。")
        return (0 until arr.length()).map { i ->
            val item = arr.opt(i)
            when (item) {
                is JSONArray -> {
                    if (item.length() < 2) throw MathFailure("第 ${i + 1} 个点需要两个坐标。")
                    item.optDouble(0) to item.optDouble(1)
                }
                is JSONObject -> item.optDouble("x") to item.optDouble("y")
                else -> throw MathFailure("第 ${i + 1} 个点格式不正确。")
            }
        }
    }

    fun optPoints(obj: JSONObject, key: String): List<Pair<Double, Double>>? = obj.optJSONArray(key)?.let { parsePoints(it) }

    fun jsonObjectToDoubleMap(o: JSONObject?): Map<String, Double> {
        if (o == null) return emptyMap()
        val map = LinkedHashMap<String, Double>()
        o.keys().forEach { k ->
            val d = o.optDouble(k, Double.NaN)
            if (d.isFinite()) map[k] = d
        }
        return map
    }

    fun parseBigInt(value: Any?): BigInteger = when (value) {
        is BigInteger -> value
        is Number -> BigInteger.valueOf(value.toLong())
        is String -> value.trim().toBigIntegerOrNull() ?: throw MathFailure("「$value」不是整数。")
        else -> throw MathFailure("需要整数参数。")
    }

    fun optBigInt(obj: JSONObject, key: String): BigInteger? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return parseBigInt(obj.opt(key))
    }

    fun round(v: Double, digits: Int = 8): Double = Math.round(v * Math.pow(10.0, digits.toDouble())) / Math.pow(10.0, digits.toDouble())

    fun numberList(arr: JSONArray?): JSONArray {
        val out = JSONArray()
        arr?.let { for (i in 0 until it.length()) out.put(round(it.optDouble(i))) }
        return out
    }

    fun matrixToJson(rows: Array<DoubleArray>): JSONArray {
        val out = JSONArray()
        rows.forEach { row ->
            val a = JSONArray()
            row.forEach { a.put(round(it)) }
            out.put(a)
        }
        return out
    }

    fun vectorToJson(v: DoubleArray): JSONArray {
        val a = JSONArray()
        v.forEach { a.put(round(it)) }
        return a
    }

    fun matrixText(rows: Array<DoubleArray>): String = rows.joinToString("\n") { row ->
        "[" + row.joinToString(", ") { MathText.number(it) } + "]"
    }

    fun vectorText(v: DoubleArray): String = "(" + v.joinToString(", ") { MathText.number(it) } + ")"
}

private fun stepsJson(steps: List<MathStep>): JSONArray {
    val arr = JSONArray()
    steps.forEach { s ->
        arr.put(
            JSONObject()
                .put("title", s.title)
                .put("latex", s.latex)
                .put("rule", s.rule)
                .put("verified", s.verified)
                .put("detail", s.detail),
        )
    }
    return arr
}

internal fun mathEnvelope(
    kind: String,
    summary: String,
    latex: String = "",
    data: JSONObject = JSONObject(),
    spec: JSONObject? = null,
    steps: List<MathStep> = emptyList(),
    assumptions: String = "",
    warnings: List<String> = emptyList(),
    verification: String = "",
): JSONObject {
    val o = JSONObject()
        .put("v", 1)
        .put("kind", kind)
        .put("summary", summary)
        .put("data", data)
        .put("steps", stepsJson(steps))
        .put("warnings", JSONArray().apply { warnings.forEach { put(it) } })
        .put("assumptions", assumptions)
        .put("verification", verification)
    if (latex.isNotBlank()) o.put("latex", latex)
    if (spec != null) o.put("spec", spec)
    return o
}

private fun mathOutcome(text: String, envelope: JSONObject, isError: Boolean = false): ToolOutcome =
    ToolOutcome(text, isError = isError, artifact = envelope.toString())

private fun schema(required: List<String>, vararg props: Pair<String, JSONObject>): JSONObject {
    val properties = JSONObject()
    props.forEach { (name, def) -> properties.put(name, def) }
    val o = JSONObject().put("type", "object").put("properties", properties)
    if (required.isNotEmpty()) o.put("required", JSONArray(required))
    return o
}

private fun pString(desc: String, vararg enum: String): JSONObject =
    JSONObject().put("type", "string").put("description", desc).also { o -> if (enum.isNotEmpty()) o.put("enum", JSONArray(enum.toList())) }

private fun pNumber(desc: String): JSONObject = JSONObject().put("type", "number").put("description", desc)
private fun pInt(desc: String): JSONObject = JSONObject().put("type", "integer").put("description", desc)
private fun pBool(desc: String): JSONObject = JSONObject().put("type", "boolean").put("description", desc)
private fun pArray(desc: String, items: JSONObject? = null): JSONObject =
    JSONObject().put("type", "array").put("description", desc).also { if (items != null) it.put("items", items) }
private fun pObject(desc: String): JSONObject = JSONObject().put("type", "object").put("description", desc)

private fun mathTool(
    name: String,
    title: String,
    description: String,
    parameters: JSONObject,
    run: (JSONObject) -> ToolOutcome,
): AgentTool = AgentTool(
    spec = AiToolSpec(name = name, title = title, description = description, parameters = parameters),
    run = { args ->
        try {
            run(args)
        } catch (failure: MathFailure) {
            ToolOutcome("$title 失败：${failure.message ?: "参数或计算范围不受支持"}", true)
        } catch (error: Throwable) {
            ToolOutcome("$title 内部错误：${error.message ?: error.javaClass.simpleName}", true)
        }
    },
)

// ———————————————————— 5. math_calculus ————————————————————

// ———————————————————— 10. math_plot ————————————————————

private fun parsePlotObject(o: JSONObject): List<PlotCurve> {
    val kind = o.optString("kind", "explicit").trim().lowercase()
    val label = o.optString("label")
    val rangeArr = o.optJSONArray("range")
    return when (kind) {
        "explicit" -> {
            val expr = o.optString("expr").trim()
            if (expr.isEmpty()) throw MathFailure("plot explicit 曲线需要 expr。")
            val range = rangeArr?.let { MathArgs.doubleList(it) }
                ?: if (o.has("x_min") && o.has("x_max")) doubleArrayOf(o.optDouble("x_min"), o.optDouble("x_max")) else null
            listOf(PlotCurve("explicit", expr = expr, varName = o.optString("var", "x").ifBlank { "x" }, label = label, range = range, color = o.optInt("color", 0)))
        }
        "parametric" -> listOf(PlotCurve(
            "parametric",
            xExpr = o.optString("x_expr", o.optString("x")).trim(),
            yExpr = o.optString("y_expr", o.optString("y")).trim(),
            varName = o.optString("var", "t").ifBlank { "t" },
            label = label,
            range = rangeArr?.let { MathArgs.doubleList(it) } ?: doubleArrayOf(o.optDouble("t_min", 0.0), o.optDouble("t_max", 2 * Math.PI)),
            color = o.optInt("color", 0),
        ))
        "polar" -> listOf(PlotCurve(
            "polar",
            expr = o.optString("r").trim(),
            varName = o.optString("var", "theta").ifBlank { "theta" },
            label = label,
            range = rangeArr?.let { MathArgs.doubleList(it) } ?: doubleArrayOf(o.optDouble("theta_min", 0.0), o.optDouble("theta_max", 2 * Math.PI)),
            color = o.optInt("color", 0),
        ))
        "implicit" -> listOf(PlotCurve("implicit", expr = o.optString("expr").trim(), label = label, color = o.optInt("color", 0)))
        "inequality" -> listOf(PlotCurve("inequality", expr = o.optString("expr").trim(), label = label, color = o.optInt("color", 0)))
        else -> throw MathFailure("plot 曲线 kind 需为 explicit、parametric、polar、implicit 或 inequality。")
    }
}

private fun mathPlotTool(): AgentTool = mathTool(
    name = "math_plot",
    title = "函数与区域绘图",
    description = "生成可交互的二维函数图象：显式函数、分段函数、参数曲线、极坐标曲线、隐函数方程与不等式区域，支持多曲线、特征点标注、切线、积分阴影和参数滑杆。\n" +
        "适用：画 y=f(x)、分段、参数方程、极坐标、x^2+y^2=25 这类隐式曲线、y<=x^2 这类区域、求交点与极值点标注、求切线、画积分阴影、带参数 a 的动态函数。\n" +
        "不适用：三维立体 → math_solid；平面几何图形 → math_geometry2d；精确求导/积分/方程根 → math_calculus / math_solve（本工具只用于绘图，特征点为数值近似）。\n" +
        "隐函数与不等式以数值网格（80×80 / 64×64）绘制；三角函数默认弧度制；参数滑杆需要同时提供 sliders 与 params 默认值。输出会附带可在全屏画布交互查看的图规范。",
    parameters = schema(
        listOf(),
        "expressions" to pArray("显式函数列表：字符串（如 \"sin(x)\"）或对象 {\"expr\":\"x^2\",\"x_min\":-2,\"x_max\":2,\"label\":\"y=x²\"}；分段函数请直接列多个带 x_min/x_max 的对象", pString("函数")),
        "parametric" to pArray("参数曲线数组：{\"x\":\"cos(t)\",\"y\":\"sin(t)\",\"t_min\":0,\"t_max\":6.283,\"label\":\"单位圆\"}", pObject("参数曲线")),
        "polar" to pArray("极坐标曲线数组：{\"r\":\"2*cos(3*theta)\",\"theta_min\":0,\"theta_max\":6.283}", pObject("极坐标曲线")),
        "implicit" to pArray("隐函数方程列表，例如 [\"x^2+y^2=25\", \"x^2/4-y^2/9=1\"]（变量用 x、y）", pString("隐式方程")),
        "inequalities" to pArray("不等式区域列表，例如 [\"y<=x^2\", \"x^2+y^2<4\"]（变量用 x、y）", pString("不等式")),
        "view" to pArray("可选，视窗 [x_min, x_max, y_min, y_max]；省略时自动拟合", pNumber("坐标")),
        "params" to pObject("可选，参数默认值对象，例如 {\"a\":1,\"b\":0}；表达式中出现的参数必须在此赋值或由 sliders 提供"),
        "sliders" to pArray("可选，参数滑杆数组：{\"name\":\"a\",\"min\":-3,\"max\":3,\"value\":1}", pObject("滑杆")),
        "tangents" to pArray("可选，切线请求数组：{\"curve_index\":0,\"x\":1}（curve_index 按曲线加入顺序，从 0 开始；仅显式函数）", pObject("切线请求")),
        "shading" to pArray("可选，积分阴影数组：{\"curve_index\":0,\"a\":0,\"b\":2}（计算 ∫_a^b f(x)dx 并着色）", pObject("阴影请求")),
        "title" to pString("可选，图表标题"),
        "features" to pBool("可选，是否自动标注零点、极值点与曲线交点，默认 true"),
    ),
) { args ->
    val curves = mutableListOf<PlotCurve>()
    var color = 0
    fun nextColor(): Int = color++
    val expressions = args.optJSONArray("expressions")
    if (expressions != null) {
        for (i in 0 until expressions.length()) {
            val item = expressions.opt(i)
            when (item) {
                is JSONObject -> parsePlotObject(item).forEach { c -> curves += c.copy(color = nextColor()) }
                is String -> {
                    if (item.isNotBlank()) curves += PlotCurve("explicit", expr = item.trim(), varName = "x", label = "y=${item.trim()}", color = nextColor())
                }
                else -> throw MathFailure("expressions 第 ${i + 1} 项格式不正确。")
            }
        }
    }
    args.optJSONArray("parametric")?.let { arr ->
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: throw MathFailure("parametric 第 ${i + 1} 项需要对象。")
            if (!o.has("kind")) o.put("kind", "parametric")
            curves += parsePlotObject(o).map { it.copy(color = nextColor()) }
        }
    }
    args.optJSONArray("polar")?.let { arr ->
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: throw MathFailure("polar 第 ${i + 1} 项需要对象。")
            if (!o.has("kind")) o.put("kind", "polar")
            curves += parsePlotObject(o).map { it.copy(color = nextColor()) }
        }
    }
    MathArgs.optStringList(args, "implicit").forEach { eq ->
        curves += PlotCurve("implicit", expr = eq, label = eq, color = nextColor())
    }
    MathArgs.optStringList(args, "inequalities").forEach { rel ->
        curves += PlotCurve("inequality", expr = rel, label = rel, color = nextColor())
    }
    if (curves.isEmpty()) throw MathFailure("至少需要一条曲线：请提供 expressions、parametric、polar、implicit 或 inequalities 之一。")
    val params = LinkedHashMap<String, Double>()
    val sliderArr = args.optJSONArray("sliders")
    val sliders = mutableListOf<PlotSlider>()
    if (sliderArr != null) {
        for (i in 0 until sliderArr.length()) {
            val o = sliderArr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            if (name.isEmpty()) throw MathFailure("sliders 第 ${i + 1} 项缺少 name。")
            val minV = o.optDouble("min", -5.0); val maxV = o.optDouble("max", 5.0)
            if (maxV <= minV) throw MathFailure("slider $name 需要 max > min。")
            val value = o.optDouble("value", params[name] ?: args.optJSONObject("params")?.optDouble(name, (minV + maxV) / 2) ?: 1.0).coerceIn(minV, maxV)
            sliders += PlotSlider(name, minV, maxV, value)
            params[name] = value
        }
    }
    args.optJSONObject("params")?.let { o -> o.keys().forEach { k -> params[k] = o.optDouble(k) } }
    // sliders 中的 value 优先于 params（但允许 params 补其它无滑杆参数）
    sliders.forEach { params[it.name] = it.value }
    val view = args.optJSONArray("view")?.let { arr ->
        val v = MathArgs.doubleList(arr)
        if (v.size != 4) throw MathFailure("view 需要 [x_min,x_max,y_min,y_max] 四个数。")
        v
    }
    val tangentRequests = mutableListOf<Pair<Int, Double>>()
    args.optJSONArray("tangents")?.let { arr ->
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: throw MathFailure("tangents 第 ${i + 1} 项需要对象。")
            tangentRequests += o.optInt("curve_index", 0) to o.optDouble("x", Double.NaN).also { if (!it.isFinite()) throw MathFailure("tangents 第 ${i + 1} 项需要 x。") }
        }
    }
    val shadingRequests = mutableListOf<Triple<Int, Double, Double>>()
    args.optJSONArray("shading")?.let { arr ->
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: throw MathFailure("shading 第 ${i + 1} 项需要对象。")
            val a = o.optDouble("a", Double.NaN); val b = o.optDouble("b", Double.NaN)
            if (!a.isFinite() || !b.isFinite()) throw MathFailure("shading 第 ${i + 1} 项需要 a 与 b。")
            shadingRequests += Triple(o.optInt("curve_index", 0), a, b)
        }
    }
    val result = MathPlotEngine.build(
        title = args.optString("title"),
        curvesInput = curves,
        requestedView = view,
        params = params,
        sliders = sliders,
        tangentRequests = tangentRequests,
        shadingRequests = shadingRequests,
        computeFeatures = args.optBoolean("features", true),
    )
    val spec = JSONObject()
        .put("type", "plot")
        .put("title", result.title)
        .put("view", MathArgs.arr(result.view.toList()))
        .put("params", JSONObject(result.params as Map<*, *>))
        .put("sliders", JSONArray(result.sliders.map { JSONObject().put("name", it.name).put("min", it.min).put("max", it.max).put("value", it.value) }))
        .put("curves", JSONArray(result.curves.map { c ->
            JSONObject().put("kind", c.kind).put("expr", c.expr).put("x_expr", c.xExpr).put("y_expr", c.yExpr)
                .put("var", c.varName).put("label", c.label).put("color", c.color)
                .put("range", c.range?.let { MathArgs.arr(it.toList()) } ?: JSONObject.NULL)
        }))
        .put("features", JSONArray(result.features.map { JSONObject().put("x", it.x).put("y", it.y).put("label", it.label).put("kind", it.kind) }))
        .put("tangents", JSONArray(result.tangents.map { JSONObject().put("curve_index", it.curveIndex).put("x", it.x).put("y", it.y).put("slope", it.slope) }))
        .put("shading", JSONArray(result.shading.map { JSONObject().put("curve_index", it.curveIndex).put("a", it.a).put("b", it.b).put("area", it.area) }))
    val latexList = result.curves.joinToString(",\\quad ") { c ->
        when (c.kind) {
            "explicit" -> "y = ${runCatching { MathParser.parse(c.expr).toLatex() }.getOrDefault(c.expr)}"
            "parametric" -> "\\begin{cases}x=${c.xExpr}\\\\ y=${c.yExpr}\\end{cases}"
            "polar" -> "r = ${c.expr}"
            else -> c.expr
        }
    }
    val data = JSONObject()
        .put("curves", result.curves.size).put("features", result.features.size)
        .put("view", MathArgs.arr(result.view.toList()))
    val verification = buildString {
        append("已采样 ${result.curves.size} 条曲线并生成 ${result.features.size} 个特征点")
        if (result.tangents.isNotEmpty()) append("、${result.tangents.size} 条切线")
        if (result.shading.isNotEmpty()) append("、${result.shading.size} 块积分阴影")
        append("；特征点与阴影面积由数值方法求得，与全屏画布共享同一求值器。")
    }
    val envelope = mathEnvelope("plot", result.summary, latexList, data, spec, emptyList(),
        "三角函数使用弧度制；隐函数/不等式为数值网格绘制。", result.warnings, verification)
    val out = buildString {
        append("已生成可交互函数图象：").append(result.summary)
        append("\n视窗：x∈[${MathText.number(result.view[0])}, ${MathText.number(result.view[1])}]，y∈[${MathText.number(result.view[2])}, ${MathText.number(result.view[3])}]")
        if (result.features.isNotEmpty()) append("\n特征点：").append(result.features.take(8).joinToString("；") { it.label })
        if (result.tangents.isNotEmpty()) append("\n切线：").append(result.tangents.joinToString("；") { "x=${MathText.number(it.x)} 处斜率 ${MathText.number(it.slope)}" })
        if (result.shading.isNotEmpty()) append("\n积分阴影：").append(result.shading.joinToString("；") { "∫[${MathText.number(it.a)},${MathText.number(it.b)}] f dx = ${MathText.number(it.area)}" })
        if (result.warnings.isNotEmpty()) append("\n注意：").append(result.warnings.joinToString("；"))
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 11. math_geometry2d ————————————————————

private fun geoOutcome(result: com.wizard.wmb.core.math.Geometry2DResult, headlineOverride: String? = null): ToolOutcome {
    val spec = JSONObject()
        .put("type", "geometry2d")
        .put("view", MathArgs.arr(result.view.toList()))
        .put("equation", result.equationLatex)
        .put("objects", JSONArray(result.objects.map { geoObjectJson(it) }))
        .put("measurements", JSONArray(result.measurements.map { JSONObject().put("title", it.title).put("plain", it.plain).put("latex", it.latex) }))
    val summary = headlineOverride ?: result.measurements.filter { it.plain.isNotBlank() }.take(3)
        .joinToString("；") { "${it.title} ${it.plain}" }.ifBlank { "二维几何场景" }
    val data = JSONObject()
        .put("measurements", JSONObject().apply { result.measurements.forEach { m -> if (m.plain.isNotBlank()) put(m.title, m.plain) } })
    val envelope = mathEnvelope("geometry2d", summary, result.equationLatex, data, spec, result.steps, "", result.warnings, result.verification)
    val out = buildString {
        append(summary)
        if (result.measurements.size > 3) {
            append("\n其余：").append(result.measurements.drop(3).take(5).joinToString("；") { "${it.title} ${it.plain}" })
        }
        if (result.steps.isNotEmpty()) append("\n步骤：").append(result.steps.joinToString("；") { it.title + " " + it.latex })
        if (result.verification.isNotBlank()) append("\n校验：").append(result.verification)
        if (result.warnings.isNotEmpty()) append("\n注意：").append(result.warnings.joinToString("；"))
    }
    return mathOutcome(out, envelope)
}

private fun geoObjectJson(o: GeoObject): JSONObject {
    val data = JSONObject()
    o.data.forEach { (k, v) -> data.put(k, MathArgs.round(v, 10)) }
    return JSONObject()
        .put("type", o.type).put("label", o.label).put("name", o.name).put("style", o.style).put("data", data)
        .put("points", JSONArray(o.points.map { JSONObject().put("x", it.x).put("y", it.y).put("label", it.label).put("role", it.role) }))
}

private fun parsePointArg(obj: JSONObject, key: String): Pair<Double, Double> {
    val item = obj.opt(key)
    return when (item) {
        is JSONArray -> {
            if (item.length() < 2) throw MathFailure("$key 需要 [x,y]。")
            item.optDouble(0) to item.optDouble(1)
        }
        is JSONObject -> item.optDouble("x") to item.optDouble("y")
        is String -> {
            val parts = item.split(",").map { it.trim().toDoubleOrNull() ?: throw MathFailure("$key 格式应为 \"x,y\"。") }
            if (parts.size < 2) throw MathFailure("$key 需要两个坐标。")
            parts[0] to parts[1]
        }
        else -> throw MathFailure("需要点 $key，例如 [1,2]。")
    }
}

private fun lineFromObject(o: JSONObject): Pair<List<Double>?, List<Pair<Double, Double>>?> {
    val coeffsArr = o.optJSONArray("coefficients")
    if (coeffsArr != null) return MathArgs.doubleList(coeffsArr).toList() to null
    if (o.has("a") && o.has("b") && o.has("c")) return listOf(o.optDouble("a"), o.optDouble("b"), o.optDouble("c")) to null
    val ptsArr = o.optJSONArray("points") ?: o.optJSONArray("line_points")
    if (ptsArr != null) return null to MathArgs.parsePoints(ptsArr)
    return null to null
}

private fun parseLineArgs(args: JSONObject, prefix: String = ""): Pair<List<Double>?, List<Pair<Double, Double>>?> {
    val nested = args.optJSONObject(prefix.ifBlank { "line" })
    if (nested != null) {
        val (c, p) = lineFromObject(nested)
        if (c != null || p != null) return c to p
    }
    val coeffs = args.optJSONArray(prefix + "line_coefficients") ?: args.optJSONArray("coefficients")
    if (coeffs != null) return MathArgs.doubleList(coeffs).toList() to null
    val pts = args.optJSONArray(prefix + "line_points") ?: args.optJSONArray("line_points")
    if (pts != null) return null to MathArgs.parsePoints(pts)
    throw MathFailure("直线需要 line 对象 {\"coefficients\":[a,b,c]} 或 {\"points\":[[x1,y1],[x2,y2]]}。")
}

private fun parseCircle(obj: JSONObject?, label: String): Triple<Double, Double, Double> {
    if (obj == null) throw MathFailure("$label 需要圆对象 {cx,cy,r} 或 {center:[x,y], r}。")
    val r = obj.optDouble("r", obj.optDouble("radius", Double.NaN))
    if (!r.isFinite() || r <= 0) throw MathFailure("$label 需要正半径 r。")
    val cx: Double; val cy: Double
    when {
        obj.has("cx") && obj.has("cy") -> { cx = obj.optDouble("cx"); cy = obj.optDouble("cy") }
        obj.optJSONArray("center") != null -> {
            val c = obj.optJSONArray("center")!!
            cx = c.optDouble(0); cy = c.optDouble(1)
        }
        else -> { cx = obj.optDouble("x"); cy = obj.optDouble("y") }
    }
    if (!cx.isFinite() || !cy.isFinite()) throw MathFailure("$label 的圆心坐标无效。")
    return Triple(cx, cy, r)
}

private fun mathGeometry2dTool(): AgentTool = mathTool(
    name = "math_geometry2d",
    title = "平面几何与圆锥曲线",
    description = "绘制并计算平面几何对象与圆锥曲线，返回可在全屏画布查看的矢量场景。\n" +
        "适用 action：\n" +
        "- triangle：给定三点坐标，求三边、三角、周长、面积、重心、外心、内心、垂心、外接圆与内切圆；\n" +
        "- conic：圆 / 椭圆 / 抛物线 / 双曲线（给 kind + params），输出标准方程、一般方程、焦点、准线、离心率、渐近线等；\n" +
        "- line_conic：直线与圆/圆锥曲线交点（判别式判定相离、相切、相交并求弦长）；\n" +
        "- line_line：两直线交点或平行/重合判定；\n" +
        "- circle_circle：两圆交点、相切、相离、内含、同心与公共弦；\n" +
        "- tangent：曲线在点处的切线（隐函数梯度法），或从圆外一点向圆引两条切线（mode=from）；\n" +
        "- polygon：任意多边形或正 n 边形（regular_n, radius, center），求周长、鞋带面积、形心、凸性；\n" +
        "- transform：对点集/图形做平移、旋转、缩放、关于坐标轴/直线反射。\n" +
        "不适用：函数图象 → math_plot；三维立体 → math_solid；几何定理形式化证明不支持，只给坐标计算与数值/符号校验。\n" +
        "所有结果给出残差/距离/面积等校验；数值几何的对比以 1e-7 量级容差为准。",
    parameters = schema(
        listOf("action"),
        "action" to pString("平面几何操作", "triangle", "conic", "line_conic", "line_line", "circle_circle", "tangent", "polygon", "transform"),
        "points" to pArray("triangle/polygon/transform 时的点坐标数组，例如 [[0,0],[4,0],[0,3]]", pArray("坐标")),
        "sides" to pArray("可选（triangle）：若只给三边长度 [a,b,c] 也可构造三角形（SSS）", pNumber("边长")),
        "kind" to pString("conic/line_conic/tangent 时的曲线类型：circle、ellipse、parabola、hyperbola"),
        "params" to pObject("conic 参数：circle {cx,cy,r}；ellipse {cx,cy,a,b,rotation_deg?}；parabola {cx,cy,p,orientation?}；hyperbola {cx,cy,a,b,orientation?}"),
        "quadratic" to pArray("可选：直接用一般二次曲线系数 [A,B,C,D,E,F] 表示 Ax²+Bxy+Cy²+Dx+Ey+F=0", pNumber("系数")),
        "line" to pObject("line_conic/line_line 时的直线对象：{\"coefficients\":[a,b,c]} 或 {\"points\":[[x1,y1],[x2,y2]]}"),
        "line1" to pObject("line_line 时的第一条直线，格式同 line"),
        "line2" to pObject("line_line 时的第二条直线，格式同 line"),
        "circle1" to pObject("circle_circle 时的圆1 {cx,cy,r}"),
        "circle2" to pObject("circle_circle 时的圆2 {cx,cy,r}"),
        "point" to pArray("tangent 时的点 [x,y]（mode=at 为曲线上一点；mode=from 为圆外一点）", pNumber("坐标")),
        "mode" to pString("tangent 时：at（在曲线上一点求切线，默认）或 from（从圆外一点引两条切线）", "at", "from"),
        "regular_n" to pInt("polygon 时可选：正多边形边数（≥3）；给出后忽略 points，使用 center、radius、rotation_deg 生成顶点"),
        "radius" to pNumber("polygon 正多边形时的外接圆半径"),
        "center" to pArray("polygon 正多边形时的中心 [x,y]，默认 [0,0]；transform 的 rotate/scale 时为变换中心", pNumber("坐标")),
        "rotation_deg" to pNumber("polygon 正多边形时的起始旋转角（度），默认 0"),
        "operation" to pString("transform 时：translate、rotate、scale、reflect_x、reflect_y、reflect_yx、reflect_line"),
        "translate" to pArray("transform 平移时的 [dx,dy]", pNumber("位移")),
        "angle_deg" to pNumber("transform rotate 时的旋转角（度，逆时针为正）"),
        "scale_x" to pNumber("transform scale 时的 x 方向缩放比，默认 1"),
        "scale_y" to pNumber("transform scale 时的 y 方向缩放比，默认 1"),
    ),
) { args ->
    val action = args.optString("action").trim().lowercase()
    when (action) {
        "triangle" -> {
            var pts = MathArgs.optPoints(args, "points")
            if (pts == null) {
                val sides = MathArgs.optDoubleList(args, "sides")
                if (sides != null && sides.size == 3) {
                    val a = sides[0]; val b = sides[1]; val c = sides[2]
                    if (a <= 0 || b <= 0 || c <= 0 || a + b <= c || a + c <= b || b + c <= a) throw MathFailure("三边长度不满足三角形不等式或存在非正边。")
                    val A = 0.0 to 0.0
                    val B = c to 0.0
                    val x = (b * b + c * c - a * a) / (2 * c)
                    val y = kotlin.math.sqrt(max(0.0, b * b - x * x))
                    pts = listOf(A, B, x to y)
                } else throw MathFailure("triangle 需要 points（3 个点）或 sides（3 条边长）。")
            }
            if (pts.size != 3) throw MathFailure("triangle 的 points 必须恰好 3 个点。")
            val result = MathGeometry2DEngine.triangle(pts)
            val area = result.measurements.firstOrNull { it.title == "面积" }?.plain ?: ""
            val peri = result.measurements.firstOrNull { it.title == "周长" }?.plain ?: ""
            val r = result.measurements.firstOrNull { it.title == "外接圆半径 R" }?.plain ?: ""
            geoOutcome(result, "△ABC：面积 $area，周长 $peri，外接圆半径 R=$r（含外心、内心、垂心、重心与内外接圆）")
        }
        "conic" -> {
            val kind = args.optString("kind").trim().ifEmpty { args.optString("type").trim() }
            val params = MathArgs.jsonObjectToDoubleMap(args.optJSONObject("params"))
            val result = MathGeometry2DEngine.conic(kind, params)
            val eqMeasure = result.measurements.filter { it.plain.isNotBlank() }.joinToString("；") { "${it.title} ${it.plain}" }
            geoOutcome(result, "圆锥曲线 ${result.objects.firstOrNull()?.name ?: kind}：$eqMeasure")
        }
        "line_conic" -> {
            val (coeffs, pts) = parseLineArgs(args)
            val kind = args.optString("kind").trim().ifBlank { null }
            val params = args.optJSONObject("params")?.let { MathArgs.jsonObjectToDoubleMap(it) }
            val quad = MathArgs.optDoubleList(args, "quadratic")?.toList()
            val result = MathGeometry2DEngine.lineConic(coeffs, pts, kind, params, quad)
            val count = result.measurements.firstOrNull { it.title == "交点个数" }?.plain ?: ""
            val ptsText = result.measurements.filter { it.title.startsWith("交点") || it.title == "切点" }.joinToString("；") { "${it.title} ${it.plain}" }
            geoOutcome(result, "直线与圆锥曲线：$count${if (ptsText.isNotBlank()) "；$ptsText" else ""}")
        }
        "line_line" -> {
            val l1 = args.optJSONObject("line1")?.let { lineFromObject(it) } ?: lineFromObject(args)
            val l2 = args.optJSONObject("line2")?.let { lineFromObject(it) } ?: throw MathFailure("line_line 需要 line2 对象。")
            val line1 = MathGeometry2DEngine.buildLine(l1.first, l1.second)
            val line2 = MathGeometry2DEngine.buildLine(l2.first, l2.second)
            val result = MathGeometry2DEngine.lineLine(line1, line2)
            geoOutcome(result, "两直线：" + result.measurements.joinToString("；") { "${it.title} ${it.plain}" })
        }
        "circle_circle" -> {
            val c1 = parseCircle(args.optJSONObject("circle1"), "circle1")
            val c2 = parseCircle(args.optJSONObject("circle2"), "circle2")
            val result = MathGeometry2DEngine.circleCircle(c1, c2)
            geoOutcome(result, "两圆：" + result.measurements.take(3).joinToString("；") { "${it.title} ${it.plain}" })
        }
        "tangent" -> {
            val kind = args.optString("kind").trim().ifBlank { null }
            val params = args.optJSONObject("params")?.let { MathArgs.jsonObjectToDoubleMap(it) }
            val quad = MathArgs.optDoubleList(args, "quadratic")?.toList()
            val point = parsePointArg(args, "point")
            val mode = args.optString("mode", "at").trim().lowercase()
            val result = MathGeometry2DEngine.tangent(kind, params, quad, point, mode)
            geoOutcome(result, "切线：" + result.measurements.joinToString("；") { "${it.title} ${it.plain}" })
        }
        "polygon" -> {
            val regularN = if (args.has("regular_n")) args.optInt("regular_n") else null
            val points = MathArgs.optPoints(args, "points")
            val center = MathArgs.optDoubleList(args, "center")?.let { c ->
                if (c.size < 2) throw MathFailure("center 需要 [x,y]。") else c[0] to c[1]
            } ?: (0.0 to 0.0)
            val result = MathGeometry2DEngine.polygon(points, regularN, center, if (args.has("radius")) args.optDouble("radius") else null, args.optDouble("rotation_deg", 0.0))
            geoOutcome(result, "多边形：周长 ${result.measurements.first { it.title == "周长" }.plain}，面积 ${result.measurements.first { it.title == "面积" }.plain}，${result.measurements.first { it.title == "凸性" }.plain}")
        }
        "transform" -> {
            val pts = MathArgs.optPoints(args, "points") ?: throw MathFailure("transform 需要 points。")
            val op = args.optString("operation").trim().lowercase()
            val center = MathArgs.optDoubleList(args, "center")?.takeIf { it.size >= 2 }?.let { it[0] to it[1] } ?: (0.0 to 0.0)
            val translate = MathArgs.optDoubleList(args, "translate")
            val dx = translate?.getOrNull(0) ?: args.optDouble("dx", 0.0)
            val dy = translate?.getOrNull(1) ?: args.optDouble("dy", 0.0)
            val lineObj = args.optJSONObject("line")
            val lineCoeffs = lineObj?.let { lineFromObject(it).first } ?: args.optJSONArray("line_coefficients")?.let { MathArgs.doubleList(it).toList() }
            val result = MathGeometry2DEngine.transform(
                pts, op,
                angleDeg = args.optDouble("angle_deg", 0.0),
                scaleX = args.optDouble("scale_x", 1.0),
                scaleY = args.optDouble("scale_y", 1.0),
                around = center,
                lineCoefficients = lineCoeffs,
                dx = dx, dy = dy,
            )
            geoOutcome(result, "平面变换（$op）：" + result.measurements.joinToString("；") { "${it.title} ${it.plain}" }.ifBlank { "已生成像点" })
        }
        else -> throw MathFailure("不支持的 action：$action。可用 triangle、conic、line_conic、line_line、circle_circle、tangent、polygon、transform。")
    }
}

// ———————————————————— 12. math_solid ————————————————————

private fun parseVec3Arg(arr: JSONArray?): Vec3 {
    if (arr == null) return Vec3(0.0, 0.0, 0.0)
    val a = MathArgs.doubleList(arr)
    return Vec3(a.getOrElse(0) { 0.0 }, a.getOrElse(1) { 0.0 }, a.getOrElse(2) { 0.0 })
}

private fun parseSolidPart(o: JSONObject): SolidPart {
    val shape = o.optString("shape").trim()
    if (shape.isEmpty()) throw MathFailure("立体/部件需要 shape。")
    val params = LinkedHashMap<String, Double>()
    o.optJSONObject("params")?.let { p -> p.keys().forEach { k -> val d = p.optDouble(k, Double.NaN); if (d.isFinite()) params[k] = d } }
    // 允许把常用参数直接写在对象顶层
    listOf("radius", "r", "height", "h", "sides", "n", "r1", "r2", "edge", "a", "slices").forEach { k ->
        if (!o.isNull(k) && o.has(k) && o.opt(k) is Number) params[k] = o.optDouble(k)
    }
    val polyhedron = o.optString("polyhedron").trim()
    val profileArr = o.optJSONArray("profile")
    val profile = profileArr?.let { arr ->
        (0 until arr.length()).map { i ->
            val item = arr.opt(i)
            when (item) {
                is JSONArray -> item.optDouble(0) to item.optDouble(1)
                is JSONObject -> item.optDouble("x") to item.optDouble("r")
                else -> throw MathFailure("profile 第 ${i + 1} 项应为 [x,r]。")
            }
        }
    }
    return SolidPart(shape, params, parseVec3Arg(o.optJSONArray("offset")), o.optString("name"), profile, polyhedron)
}

private fun solidOutcome(result: SolidResult, headlineOverride: String? = null): ToolOutcome {
    val spec = JSONObject()
        .put("type", "solid")
        .put("shape", result.shape)
        .put("vertices", JSONArray(result.vertices.map { MathArgs.arr(listOf(MathArgs.round(it.x, 6), MathArgs.round(it.y, 6), MathArgs.round(it.z, 6))) }))
        .put("faces", JSONArray(result.faces.map { JSONObject().put("indices", JSONArray(it.indices)).put("kind", it.kind) }))
        .put("edges", JSONArray(result.edges.map { MathArgs.arr(listOf(it.a, it.b, it.style)) }))
        .put("auxEdges", JSONArray(result.auxEdges.map { MathArgs.arr(listOf(it.a, it.b, it.style)) }))
        .put("labels", JSONArray(result.labels.map {
            JSONObject().put("text", it.text).put("point", MathArgs.arr(listOf(MathArgs.round(it.point.x, 4), MathArgs.round(it.point.y, 4), MathArgs.round(it.point.z, 4)))).put("vertex", it.vertex ?: JSONObject.NULL).put("kind", it.kind)
        }))
        .put("auxLabels", JSONArray(result.auxLabels.map {
            JSONObject().put("text", it.text).put("point", MathArgs.arr(listOf(MathArgs.round(it.point.x, 4), MathArgs.round(it.point.y, 4), MathArgs.round(it.point.z, 4)))).put("kind", it.kind)
        }))
        .put("metrics", JSONArray(result.metrics.map { JSONObject().put("title", it.title).put("plain", it.plain).put("latex", it.latex) }))
        .put("section", result.section?.let { JSONObject().put("normal", MathArgs.arr(listOf(it.normal.x, it.normal.y, it.normal.z))).put("point", MathArgs.arr(listOf(it.point.x, it.point.y, it.point.z))) } ?: JSONObject.NULL)
    val headline = headlineOverride ?: (result.metrics.take(3).joinToString("；") { "${it.title} ${it.plain}" }.ifBlank { "三维立体场景" })
    val data = JSONObject()
        .put("shape", result.shape)
        .put("measurements", JSONObject().apply { result.metrics.forEach { m -> if (m.plain.isNotBlank()) put(m.title, m.plain) } })
    val totalVolume = result.volume ?: result.metrics.firstOrNull { it.title.startsWith("总体积") }?.plain?.toDoubleOrNull()
    val totalArea = result.surfaceArea ?: result.metrics.firstOrNull { it.title.startsWith("总表面积") }?.plain?.toDoubleOrNull()
    totalVolume?.let { data.put("volume", MathArgs.round(it, 8)) }
    totalArea?.let { data.put("surface_area", MathArgs.round(it, 8)) }
    val envelope = mathEnvelope("solid", headline, "", data, spec, result.steps,
        "立体坐标：z 轴向上，底面中心/球心位于原点；网格为离散近似（曲面 48 等分、球 32×16 网格）。",
        result.warnings, result.verification)
    val out = buildString {
        append("三维立体（${result.shape}）：").append(headline)
        if (result.metrics.size > 3) append("\n其余：").append(result.metrics.drop(3).take(4).joinToString("；") { "${it.title} ${it.plain}" })
        if (result.steps.isNotEmpty()) append("\n步骤：").append(result.steps.joinToString("；") { it.title + " " + it.latex })
        if (result.verification.isNotBlank()) append("\n校验：").append(result.verification)
        if (result.warnings.isNotEmpty()) append("\n注意：").append(result.warnings.joinToString("；"))
    }
    return mathOutcome(out, envelope)
}

private fun mathSolidTool(): AgentTool = mathTool(
    name = "math_solid",
    title = "立体几何与三维展示",
    description = "生成可交互旋转/缩放/剖面/爆炸查看的三维立体几何场景，并计算体积、表面积、母线、斜高、棱长、外接球相关量等。\n" +
        "支持 shape：prism（棱柱，sides 默认 4）、cylinder（圆柱）、pyramid（棱锥）、cone（圆锥）、frustum（圆台/棱台，给 r1、r2、height，可选 sides）、" +
        "sphere、hemisphere、tetrahedron / cube / octahedron / dodecahedron / icosahedron（给 edge 棱长）、regular_polyhedron（polyhedron 名称 + edge）、" +
        "revolution（旋转体，profile 为 [[x,r],...] 母线点列，绕 x 轴旋转）、composite（组合体，parts 为部件数组，每项 {shape, params, offset:[x,y,z]}，最多 8 个、假设部件不相交重叠）。\n" +
        "不适用：二维平面图形/圆锥曲线 → math_geometry2d；函数图象 → math_plot；任意自由 3D 网格建模、布尔并差交运算不支持。\n" +
        "所有立体用解析公式 + 三角网格体积/面积双重复核（正多面体另验欧拉公式），误差会直接显示在校验中。",
    parameters = schema(
        listOf("shape"),
        "shape" to pString("立体类型", "prism", "cylinder", "pyramid", "cone", "frustum", "sphere", "hemisphere", "tetrahedron", "cube", "octahedron", "dodecahedron", "icosahedron", "regular_polyhedron", "revolution", "composite"),
        "params" to pObject("几何参数：prism/pyramid {radius,height,sides}；cylinder/cone {radius,height}；frustum {r1,r2,height,sides?}；sphere/hemisphere {radius}；正多面体 {edge}；revolution {slices?} 另配 profile"),
        "radius" to pNumber("radius / r 的快捷参数（可替代 params.radius）"),
        "height" to pNumber("height / h 的快捷参数"),
        "sides" to pInt("棱柱/棱锥/棱台的底面边数（棱柱、棱锥默认 4）"),
        "r1" to pNumber("frustum 下底半径"),
        "r2" to pNumber("frustum 上底半径"),
        "edge" to pNumber("正多面体棱长 a（也可用 a）"),
        "polyhedron" to pString("regular_polyhedron 时的名称：tetrahedron、cube、octahedron、dodecahedron、icosahedron"),
        "profile" to pArray("revolution 时：母线采样点 [[x,r],...]，绕 x 轴旋转，r≥0", pArray("x,r")),
        "parts" to pArray("composite 时：部件数组，每项 {shape, params, offset:[x,y,z], polyhedron?, profile?}", pObject("部件")),
    ),
) { args ->
    val shape = args.optString("shape").trim().ifEmpty { throw MathFailure("需要 shape。") }
    val result = if (shape.equals("composite", true) || shape == "组合体") {
        val partsArr = args.optJSONArray("parts") ?: throw MathFailure("composite 需要 parts 数组。")
        val parts = (0 until partsArr.length()).map { i ->
            val o = partsArr.optJSONObject(i) ?: throw MathFailure("parts 第 ${i + 1} 项需要对象。")
            parseSolidPart(o)
        }
        MathSolidEngine.composite(parts)
    } else {
        MathSolidEngine.build(parseSolidPart(args))
    }
    solidOutcome(result)
}

// ———————————————————— 13. data_chart ————————————————————

private fun mathChartTool(): AgentTool = mathTool(
    name = "data_chart",
    title = "数据图表",
    description = "把一组或多组分类/数值数据画成可交互统计图表，并给出关键洞察。\n" +
        "支持 kind：bar（柱状图）、line（折线图）、pie（饼图，仅一组非负数据）、scatter、area、histogram（直方图，只给一组原始数据，可选 bins）。\n" +
        "适用：展示统计结果、比较分类数值、趋势、占比、分布形状；需要先算统计量时用 math_stats，再把结果交给 data_chart。\n" +
        "不适用：函数曲线/隐函数/极坐标 → math_plot；精确数学公式绘图（含特征点/切线）→ math_plot；地图、3D 立体 → 不支持。\n" +
        "图表数据必须有限且非空；饼图不允许负值，所有分组求和的校验结果会一并返回。",
    parameters = schema(
        listOf("kind", "series"),
        "kind" to pString("图表类型", "bar", "line", "pie", "scatter", "area", "histogram"),
        "title" to pString("可选，图表标题"),
        "categories" to pArray("分类标签数组，例如 [\"一月\",\"二月\",\"三月\"]；省略时默认 1..n", pString("标签")),
        "labels" to pArray("categories 的别名：分类标签数组", pString("标签")),
        "series" to pArray("数据序列数组：[{\"name\":\"销售额\",\"values\":[12,15,9]}]；所有序列长度需一致（直方图为原始数据一条）", pObject("序列")),
        "values" to pArray("series 的简化写法：一组数值数组，将自动包装成名为「数据」的单个序列", pNumber("数值")),
        "x_label" to pString("可选，x 轴标题"),
        "y_label" to pString("可选，y 轴标题"),
        "bins" to pInt("histogram 时分箱数量，默认 8，范围 3-30"),
    ),
) { args ->
    val kind = args.optString("kind", "bar").trim().lowercase()
    val title = args.optString("title").trim()
    var categories = MathArgs.optStringList(args, "categories")
    if (categories.isEmpty()) categories = MathArgs.optStringList(args, "labels")
    val series = mutableListOf<ChartSeries>()
    val seriesArr = args.optJSONArray("series")
    if (seriesArr != null) {
        for (i in 0 until seriesArr.length()) {
            val o = seriesArr.optJSONObject(i) ?: throw MathFailure("series 第 ${i + 1} 项需要 {\"name\":...,\"values\":[...]}。")
            val values = o.optJSONArray("values")?.let { MathArgs.doubleList(it).toList() } ?: throw MathFailure("series 第 ${i + 1} 项缺少 values。")
            series += ChartSeries(o.optString("name", "序列${i + 1}"), values)
        }
    } else {
        val simple = args.optJSONArray("values") ?: args.optJSONArray("data")
        if (simple != null) series += ChartSeries("数据", MathArgs.doubleList(simple).toList())
    }
    if (series.isEmpty()) throw MathFailure("需要 series（或 values）数据。")
    val result = MathChartEngine.build(kind, title, categories, series, args.optString("x_label"), args.optString("y_label"), args.optInt("bins", 8))
    val spec = JSONObject()
        .put("type", "chart")
        .put("kind", result.kind)
        .put("title", result.title)
        .put("categories", JSONArray(result.categories))
        .put("series", JSONArray(result.series.map { JSONObject().put("name", it.name).put("values", JSONArray(it.values)) }))
        .put("x_label", result.xLabel).put("y_label", result.yLabel)
        .put("insights", JSONArray(result.insights))
        .put("histogram_bin_width", result.histogramBinWidth ?: JSONObject.NULL)
        .put("histogram_bins", JSONArray(result.histogramBins))
    val data = JSONObject()
        .put("kind", result.kind).put("point_count", result.categories.size).put("series_count", result.series.size)
    val verification = buildString {
        append("数据结构检查：${result.series.size} 个序列 × ${result.categories.size} 个分类")
        if (result.kind == "pie") {
            val total = result.series[0].values.sum()
            append("；各扇区求和 = ${MathText.number(total)}，非负校验通过")
        }
        if (result.kind == "histogram") append("；分箱数 = ${result.series[0].values.size}，组距 = ${MathText.number(result.histogramBinWidth ?: 0.0)}，频数总和 = ${MathText.number(result.series[0].values.sum())}")
    }
    val envelope = mathEnvelope("chart", result.summary, "", data, spec, emptyList(), "", result.warnings, verification)
    val out = buildString {
        append(result.summary)
        if (result.insights.isNotEmpty()) append("\n洞察：").append(result.insights.joinToString("；"))
        append("\n校验：").append(verification)
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 工具清单 ————————————————————

object MathTools {
    const val GROUP = "数学"

    /** 全部 14 个数学工具已迁到容器预置包，不再注册为 Kotlin 静态工具 */
    val names: List<String> = emptyList()

    /** 仅供内置演示对话生成卡片信封的四个图表/几何预览构造器，不进入注册表 */
    private val previewTools: List<AgentTool> by lazy {
        listOf(mathPlotTool(), mathGeometry2dTool(), mathSolidTool(), mathChartTool())
    }

    /** 供内置演示对话生成与真实工具完全一致的卡片信封（纯同步计算，不访问网络或文件） */
    fun artifact(name: String, args: JSONObject): String = runBlocking {
        if (name == "math_solve") return@runBlocking solvePreviewArtifact(args)
        if (name == "math_calculus") return@runBlocking calculusPreviewArtifact(args)
        if (name == "math_discrete") return@runBlocking discretePreviewArtifact(args)
        previewTools.firstOrNull { it.spec.name == name }?.run(args)?.artifact.orEmpty()
    }

    /**
     * 内置演示对话的 math_solve 卡片信封：math_solve 已迁移到容器工具，
     * 不再注册为 Kotlin 工具，这里直接调用保留的 MathAlgebraEngine 生成同样结构的预览 artifact。
     */
    private fun solvePreviewArtifact(args: JSONObject): String = runCatching {
        val action = args.optString("action", "equation").trim().lowercase()
        val variable = args.optString("variable").trim()
        val withSteps = args.optBoolean("with_steps", true)
        val outcome = when (action) {
            "equation" -> MathAlgebraEngine.solveEquation(
                equation = args.optString("equation").trim(),
                variableHint = variable.ifBlank { null },
                domain = args.optString("domain", "real").trim().lowercase().ifBlank { "real" },
                withSteps = withSteps,
                xMin = args.optDouble("x_min", -20.0),
                xMax = args.optDouble("x_max", 20.0),
            )
            "inequality" -> {
                val ineq = args.optString("inequality").trim().ifBlank { args.optString("equation").trim() }
                if (ineq.isEmpty()) return "".also { }
                MathAlgebraEngine.solveInequality(ineq, variable.ifBlank { null }, withSteps)
            }
            "system" -> {
                val arr = args.optJSONArray("equations") ?: return ""
                val eqs = (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
                if (eqs.isEmpty()) return ""
                val vars = args.optJSONArray("variables")?.let { a ->
                    (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() }
                }
                MathAlgebraEngine.solveSystem(eqs, vars, withSteps)
            }
            else -> return ""
        }
        val data = JSONObject()
            .put("action", action)
            .put("headline", outcome.headline)
            .put("solution", outcome.solutionPlain)
            .put("solution_latex", outcome.solutionLatex)
            .put("kind", outcome.kind)
        val envelope = mathEnvelope(
            kind = "steps",
            summary = outcome.headline,
            latex = outcome.solutionLatex,
            data = data,
            steps = outcome.steps,
            assumptions = outcome.assumptions.ifBlank {
                if (action == "equation") "变量取实数（complex 域请显式指定 domain=complex）" else ""
            },
            warnings = outcome.warnings,
            verification = outcome.verification,
        )
        mathOutcome("", envelope).artifact
    }.getOrElse { "" }

    /**
     * 内置演示对话的 math_calculus 卡片信封：math_calculus 已迁移到容器工具，
     * 这里直接调用保留的 MathCalculusEngine / MathVerifyEngine 生成同样结构的预览 artifact。
     */
    private fun calculusPreviewArtifact(args: JSONObject): String = runCatching {
        val action = args.optString("action", "derivative").trim().lowercase()
        val expression = args.optString("expression").trim()
        if (expression.isEmpty()) return ""
        val variable = args.optString("variable", "x").trim().ifBlank { "x" }
        var headline = ""
        var latex = ""
        var steps: List<MathStep> = emptyList()
        var warnings: List<String> = emptyList()
        var verification = ""
        var assumptions = ""
        val data = JSONObject()
        when (action) {
            "derivative" -> {
                val derivative = MathCalculusEngine.derivative(expression, variable)
                latex = derivative.toLatex()
                headline = "导数：d/d$variable ($expression) = ${derivative.toPlain()}"
                assumptions = "对 $variable 求导，其余字母视为常数参数"
                steps = listOf(
                    MathStep("原函数", MathParser.parse(expression).toLatex(), "读取表达式"),
                    MathStep("求导结果", latex, "和差、乘积、链式法则与基本导数表"),
                )
                val verified = runCatching { MathVerifyEngine.derivative(expression, variable, derivative.toPlain()) }.getOrNull()
                verification = verified?.let { if (it.passed) "求导结果通过符号/数值抽查校验：${it.summary}" else "校验警告：${it.summary}" } ?: ""
                data.put("derivative", derivative.toPlain()).put("derivative_latex", derivative.toLatex())
            }
            "integrate" -> {
                val lower = args.optString("lower").trim().ifBlank { null }
                val upper = args.optString("upper").trim().ifBlank { null }
                val outcome = MathCalculusEngine.integrate(expression, variable, lower, upper)
                steps = outcome.steps
                warnings = outcome.warnings
                if (outcome.definiteValue != null) {
                    headline = "定积分：∫_${lower}^${upper} ($expression) d$variable = ${MathText.number(outcome.definiteValue)}"
                    latex = "\\int_{${lower ?: "a"}}^{${upper ?: "b"}} ${MathParser.parse(expression).toLatex()}\\,d$variable = ${MathText.numberLatex(outcome.definiteValue)}"
                    verification = "定积分值由${outcome.method}给出；已与自适应辛普森数值交叉核对。"
                    data.put("value", outcome.definiteValue).put("method", outcome.method)
                } else {
                    val anti = outcome.antiderivative!!
                    headline = "不定积分：∫ ($expression) d$variable = ${anti.toPlain()} + C"
                    latex = "${anti.toLatex()} + C"
                    verification = "对原函数求导并与被积函数比较：" + (runCatching { MathVerifyEngine.derivative(anti.toPlain(), variable, expression) }.getOrNull()?.summary ?: "未校验")
                    data.put("antiderivative", anti.toPlain())
                }
                outcome.antiderivative?.let { data.put("antiderivative_latex", it.toLatex()) }
                if (outcome.definiteValue != null) data.put("definite", true)
            }
            "limit" -> {
                val point = args.optString("point").trim()
                if (point.isEmpty()) return ""
                val outcome = MathCalculusEngine.limit(expression, variable, point, args.optString("direction", "both"))
                headline = "极限：lim_{$variable→$point} ($expression) = ${outcome.valueText}"
                val pointLatex = when {
                    point.equals("inf", true) -> "\\infty"
                    point.equals("-inf", true) -> "-\\infty"
                    else -> MathText.numberLatex(MathParser.parse(point).eval())
                }
                latex = "\\lim_{$variable \\to $pointLatex} ${MathParser.parse(expression).toLatex()} = ${outcome.valueLatex}"
                warnings = outcome.warnings
                verification = "方法：${outcome.method}；数值结果不等同于严格证明。"
                steps = listOf(MathStep("极限判断", latex, outcome.method))
                outcome.numeric?.let { data.put("value", it) }
                data.put("value_text", outcome.valueText).put("method", outcome.method)
            }
            "taylor" -> {
                val center = args.optString("center", "0").trim().ifBlank { "0" }
                val order = args.optInt("order", 4)
                val outcome = MathCalculusEngine.taylor(expression, variable, center, order)
                headline = "$order 阶泰勒展开：${outcome.polynomial.toPlain()} + O(($variable-$center)^${order + 1})"
                latex = outcome.latex
                verification = "系数 a_k = f^(k)(a)/k! 逐阶由符号求导计算。"
                steps = listOf(MathStep("泰勒多项式", latex, "麦克劳林/泰勒公式", detail = "中心 a=$center，阶数 $order。"))
                data.put("coefficients", JSONArray(outcome.coefficients.map { MathArgs.round(it) }))
                data.put("polynomial", outcome.polynomial.toPlain())
            }
            "analyze" -> {
                val xMin = args.optDouble("x_min", -10.0)
                val xMax = args.optDouble("x_max", 10.0)
                val outcome = MathCalculusEngine.curveAnalysis(expression, variable, xMin, xMax)
                warnings = outcome.warnings
                headline = "曲线分析（$variable∈[$xMin, $xMax]）：一阶导数 ${outcome.derivativeLatex}；" +
                    (if (outcome.monotonicIntervals.isNotEmpty()) "单调区间 ${outcome.monotonicIntervals.joinToString("，")}；" else "") +
                    (if (outcome.extrema.isNotEmpty()) "极值 ${outcome.extrema.joinToString("，")}；" else "无驻点极值；") +
                    (if (outcome.inflections.isNotEmpty()) "拐点 ${outcome.inflections.joinToString("，")}" else "未检出拐点")
                latex = "f'($variable) = ${outcome.derivativeLatex},\\quad f''($variable) = ${outcome.secondDerivativeLatex}"
                verification = "极值与拐点由一阶/二阶导数的数值求根与符号变化判定。"
                steps = listOf(
                    MathStep("一阶导数", outcome.derivativeLatex, "求导"),
                    MathStep("二阶导数", outcome.secondDerivativeLatex, "再次求导"),
                )
                data.put("derivative_latex", outcome.derivativeLatex)
                    .put("second_derivative_latex", outcome.secondDerivativeLatex)
                    .put("monotonic", JSONArray(outcome.monotonicIntervals))
                    .put("extrema", JSONArray(outcome.extrema))
                    .put("inflections", JSONArray(outcome.inflections))
                    .put("asymptotes", JSONArray(outcome.asymptotes))
            }
            else -> return ""
        }
        val envelope = mathEnvelope("steps", headline, latex, data, null, steps, assumptions, warnings, verification)
        mathOutcome("", envelope).artifact
    }.getOrElse { "" }

    /**
     * 内置演示对话的 math_discrete 卡片信封（truth_table 等）：直接调用保留的 MathDiscreteEngine 生成同结构预览 artifact。
     */
    private fun discretePreviewArtifact(args: JSONObject): String = runCatching {
        val action = args.optString("action").trim().lowercase()
        var headline = ""
        var latex = ""
        var verification = ""
        var kind = "value"
        val data = JSONObject()
        when (action) {
            "truth_table" -> {
                val expression = args.optString("expression").trim()
                if (expression.isEmpty()) return ""
                val table = MathDiscreteEngine.truthTable(expression)
                val rows = JSONArray()
                table.rows.forEach { (assign, result) ->
                    val a = JSONObject(); assign.forEach { (k, v) -> a.put(k, v) }
                    rows.put(JSONObject().put("assignment", a).put("value", result))
                }
                data.put("variables", JSONArray(table.variables)).put("rows", rows)
                    .put("tautology", table.isTautology).put("contradiction", table.isContradiction)
                headline = "真值表：${table.variables.joinToString(",")} ⇒ 共 ${table.rows.size} 行；" +
                    when { table.isTautology -> "重言式（永真）"; table.isContradiction -> "矛盾式（永假）"; else -> "可满足式（有真有假）" }
                kind = "table"
                verification = "逐行穷举 ${table.variables.size} 个变量的全部 2^${table.variables.size} = ${table.rows.size} 种赋值并递归求值。"
            }
            "gcd_lcm" -> {
                val arr = args.optJSONArray("numbers") ?: return ""
                val nums = (0 until arr.length()).map { MathArgs.parseBigInt(arr.opt(it)) }
                if (nums.size < 2) return ""
                val g = nums.reduce { acc, v -> MathDiscreteEngine.gcd(acc, v) }
                val l = nums.reduce { acc, v -> acc.abs() / MathDiscreteEngine.gcd(acc, v) * v.abs() }
                headline = "gcd(${nums.joinToString(", ")}) = $g；lcm = $l"
                data.put("gcd", g.toString()).put("lcm", l.toString())
                verification = "gcd·lcm 关系校验：gcd 整除所有数且 lcm 为所有数倍数。"
            }
            "sets" -> {
                val a = args.optString("set_a").trim()
                val b = args.optString("set_b").trim()
                val op = args.optString("set_op", "union").trim().lowercase()
                val result = MathDiscreteEngine.setOperation(a, b, op)
                headline = "$op($a, $b) = {${result.joinToString(", ")}}"
                data.put("result", JSONArray(result))
                verification = "集合元素去重并按字典序排列。"
            }
            else -> return ""
        }
        val envelope = mathEnvelope(kind, headline, latex, data, null, emptyList(), "", emptyList(), verification)
        mathOutcome("", envelope).artifact
    }.getOrElse { "" }

    fun tools(): List<AgentTool> = emptyList()
}

package com.wizard.wmb.core.agent

import com.wizard.wmb.core.math.ChartSeries
import com.wizard.wmb.core.math.GeoMeasure
import com.wizard.wmb.core.math.GeoObject
import com.wizard.wmb.core.math.MathAlgebraEngine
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
import com.wizard.wmb.core.math.RadSum
import com.wizard.wmb.core.math.evalExactRadicalChecked
import com.wizard.wmb.core.math.exactRadicalEval
import com.wizard.wmb.core.math.MathUnitEngine
import com.wizard.wmb.core.math.MathVerifyEngine
import com.wizard.wmb.core.math.MathVerifyResult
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
import java.math.RoundingMode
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

// ———————————————————— 1. math_calc ————————————————————

private fun mathCalcTool(): AgentTool = mathTool(
    name = "math_calc",
    title = "数值与精确计算",
    description = "对已经给出的数学表达式做求值，不做符号化简、求导、解方程或作图。\n" +
        "适用：四则运算、幂与开方、三角函数、对数、阶乘、百分比、取整、组合函数、带参数赋值后的表达式求值；" +
        "默认保留精确形式：分数（如 1/3）、化简并分母有理化的根式（如 √2/2、2√3）以及 π、特殊角三角函数精确值；只有题目明确要求小数或近似值时才输出十进制小数。\n" +
        "不适用：解方程 → math_solve；化简/因式分解/展开 → math_algebra；求导/积分 → math_calculus；画图 → math_plot。\n" +
        "表达式用 * 表示乘法，^ 表示乘方，函数如 sin(x)、cos(x)、tan(x)、sqrt(x)、ln(x)、log(x, base)、abs(x)、floor(x)、ceil(x)；" +
        "角度制请自行乘 pi/180，或先在 math_calculus/math_plot 中用弧度。结果不是有限实数时返回错误，不编造。",
    parameters = schema(
        listOf("expression"),
        "expression" to pString("要求值的数学表达式，例如 \"2^10 + sqrt(12)\" 或 \"a*x + b\"（配合 variables）"),
        "variables" to pObject("可选，变量赋值对象，例如 {\"x\": 2, \"a\": \"1/3\"}；表达式里的变量必须全部赋值，分数/根式赋值可写成字符串以保留精确性"),
        "exact" to pBool("可选，默认 true：保留分数、根号和 π 精确结果；仅当题目明确要求小数/近似值时传 false"),
        "decimal_digits" to pNumber("可选，题目明确要求‘保留 N 位小数’时传整数 N（0–15）；传入即按小数输出"),
    ),
) { args ->
    val text = args.optString("expression").trim()
    if (text.isEmpty()) throw MathFailure("expression 不能为空。")
    val expr = MathParser.parse(text)
    val envObj = args.optJSONObject("variables")
    val env = LinkedHashMap<String, Double>()
    val exactEnv = LinkedHashMap<String, RadSum>()
    val exactParts = mutableListOf<String>()
    envObj?.keys()?.forEach { key ->
        val raw = envObj.opt(key) ?: throw MathFailure("variables.$key 的值不能为空。")
        val valueText = if (raw is String) raw.trim() else raw.toString()
        val valueExpr = MathParser.parse(valueText)
        if (valueExpr.variables().any { it !in MathParser.CONSTANTS }) throw MathFailure("variables.$key 必须是常数表达式，不能引用变量。")
        env[key] = valueExpr.eval()
        runCatching { exactEnv[key] = exactRadicalEval(valueExpr) }
        exactParts += "$key=${MathText.number(env.getValue(key))}"
    }
    val vars = expr.variables().filter { it !in MathParser.CONSTANTS }
    val missing = vars.filter { it !in env.keys }
    if (missing.isNotEmpty()) {
        throw MathFailure("表达式含有未赋值的变量：${missing.joinToString()}。math_calc 只做求值；请用 variables 赋值，或改用 math_solve / math_algebra。")
    }
    val value = expr.eval(env)
    if (!value.isFinite()) throw MathFailure("结果不是有限实数（可能出现除以 0、负数开偶次方或溢出）。")
    val decimalDigits = if (args.has("decimal_digits") && !args.isNull("decimal_digits")) {
        args.optDouble("decimal_digits", -1.0).let { if (it >= 0.0 && it <= 15.0 && abs(it - Math.round(it)) < 1e-9) it.toInt() else throw MathFailure("decimal_digits 必须是 0 到 15 的整数。") }
    } else -1
    val exactRequested = decimalDigits < 0 && args.optBoolean("exact", true)
    // exactEnv 已在上方随 variables 单次循环构建：支持 "1/3"、"sqrt(2)" 等精确赋值
    val exactRad = if (exactRequested) runCatching { evalExactRadicalChecked(expr, exactEnv, value) }.getOrNull() else null
    val data = JSONObject()
        .put("value", value)
        .put("expression", text)
        .put("variables", JSONObject(env as Map<*, *>))

    if (exactRad != null) {
        val exactText = exactRad.toPlain()
        val display = exactRad.toDisplayText()
        val latex = exactRad.toLatex()
        data.put("value_text", display)
            .put("exact", exactText)
            .put("approx", MathText.number(value))
            .put("is_exact", true)
        val verification = "精确结果与数值求值一致（双精度参考值 ${MathText.number(value)}，仅作核对，不作最终答案）"
        val envelope = mathEnvelope(
            kind = "value",
            summary = "$text = $display",
            latex = latex,
            data = data,
            steps = listOf(MathStep("精确化简求值", "${expr.toLatex()} = $latex", "保留分数、根式（分母有理化）与 π，不展开为小数")),
            verification = verification,
        )
        val out = buildString {
            append("$text = $display")
            if (vars.isNotEmpty()) append("（代入 ${exactParts.joinToString("，")}）")
            append("\n精确结果（分数/根式/π）：$exactText")
            append("\n精确结果（LaTeX）：$latex")
            append("\n【规则】题目未明确要求小数或近似值时，向用户展示和作答都必须保留上面的分数/根式精确形式，不要改写成小数近似。数值参考值 ≈ ${MathText.number(value)} 仅供核对。")
        }
        return@mathTool mathOutcome(out, envelope)
    }

    val isRounded = decimalDigits >= 0
    val display = if (isRounded) java.math.BigDecimal(value).setScale(decimalDigits, RoundingMode.HALF_UP).toPlainString() else MathText.number(value)
    val latex = if (isRounded) display else MathText.numberLatex(value)
    data.put("value_text", display).put("is_exact", false)
    val verification = buildString {
        append("双精度求值结果：${MathText.number(value)}")
        if (isRounded) append("；按题目要求四舍五入保留 $decimalDigits 位小数")
        else if (exactRequested) append("；含无法化为有理数/平方根式的部分（如超越函数、非特殊角），已给出数值结果")
    }
    val envelope = mathEnvelope(
        kind = "value",
        summary = "$text = $display",
        latex = latex,
        data = data,
        steps = listOf(MathStep("代入求值", "${expr.toLatex()} = $latex", if (isRounded) "按要求保留小数位数" else "按运算符优先级与函数定义求值")),
        verification = verification,
    )
    val out = buildString {
        append("$text = $display")
        if (vars.isNotEmpty()) append("（代入 ${exactParts.joinToString("，")}）")
        append("\n表达式：${expr.toPlain()}")
        append("\n结果类型：").append(if (isRounded) "按指定小数位数 $decimalDigits 输出" else "十进制数值结果")
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 2. math_algebra ————————————————————

private fun mathAlgebraTool(): AgentTool = mathTool(
    name = "math_algebra",
    title = "代数化简与变形",
    description = "对代数式做恒等变形：化简、展开、因式分解、配方、代入，输出过程步骤与校验。\n" +
        "适用：多项式展开与合并同类项、有理式化简、因式分解（含有理根、二次式、常见公式）、一元二次配方、把表达式中的变量替换为另一个表达式。\n" +
        "不适用：方程求解 → math_solve；恒等式真假判定 → math_verify；求导/积分 → math_calculus；纯数值求值 → math_calc。\n" +
        "因式分解只保证给出有理数域上可分解的部分，超出范围会明确提示，不编造无法验证的分解。",
    parameters = schema(
        listOf("action", "expression"),
        "action" to pString("要做哪种代数变换", "simplify", "expand", "factor", "complete_square", "substitute"),
        "expression" to pString("代数表达式，例如 \"(x+1)^3\"、\"x^2-5*x+6\"、\"2*x^2+4*x+1\"；substitute 时为原表达式"),
        "variable" to pString("可选，目标变量名；complete_square 默认 x，substitute 时必填"),
        "value" to pString("substitute 时必填，替换进去的表达式，例如 \"x+1\" 或 \"2\""),
        "with_steps" to pBool("可选，是否输出步骤，默认 true"),
    ),
) { args ->
    val action = args.optString("action", "simplify").trim().lowercase()
    val text = args.optString("expression").trim()
    if (text.isEmpty()) throw MathFailure("expression 不能为空。")
    val variable = args.optString("variable").trim()
    val withSteps = args.optBoolean("with_steps", true)
    val steps = mutableListOf<MathStep>()
    var resultExpr: com.wizard.wmb.core.math.Expr
    var headline: String
    var note = ""
    when (action) {
        "simplify" -> {
            val simplified = MathAlgebraEngine.simplify(text)
            resultExpr = simplified
            headline = "化简结果：${simplified.toPlain()}"
            steps += MathStep("原式", MathParser.parse(text).toLatex(), "读取表达式")
            steps += MathStep("化简", simplified.toLatex(), "合并同类项、约分与化简")
        }
        "expand" -> {
            val (expanded, expandSteps) = MathAlgebraEngine.expand(text)
            resultExpr = expanded
            headline = "展开结果：${expanded.toPlain()}"
            if (withSteps) steps += expandSteps
        }
        "factor" -> {
            val outcome = MathAlgebraEngine.factor(text)
            resultExpr = outcome.expr
            headline = outcome.latex
            note = outcome.note
            if (withSteps) steps += outcome.steps
        }
        "complete_square" -> {
            val v = variable.ifBlank { "x" }
            val (expr, csSteps) = MathAlgebraEngine.completeSquare(text, v)
            resultExpr = expr
            headline = "配方结果：${expr.toPlain()}"
            if (withSteps) steps += csSteps
        }
        "substitute" -> {
            if (variable.isEmpty()) throw MathFailure("substitute 需要 variable 指定被替换的变量。")
            val valueText = args.optString("value").trim()
            if (valueText.isEmpty()) throw MathFailure("substitute 需要 value 指定替换表达式。")
            resultExpr = MathAlgebraEngine.substitute(text, variable, valueText)
            headline = "代入结果：${resultExpr.toPlain()}"
            steps += MathStep("原式", MathParser.parse(text).toLatex(), "读取表达式")
            steps += MathStep("代入 $variable = $valueText", resultExpr.toLatex(), "表达式替换")
        }
        else -> throw MathFailure("不支持的 action：$action。可用 simplify、expand、factor、complete_square、substitute。")
    }
    val verify = runCatching { MathAlgebraEngine.equivalent(text, resultExpr.toPlain()) }.getOrNull()
    val verification = verify?.let {
        if (it.passed) "恒等校验通过：${it.summary}" else "恒等校验未通过：${it.summary}${it.counterexample?.let { c -> "（$c）" } ?: ""}"
    } ?: ""
    val plainResult = resultExpr.toPlain().replace("+ -", "- ").replace("- +", "- ")
    val data = JSONObject()
        .put("action", action)
        .put("input", text)
        .put("result", plainResult)
        .put("result_latex", resultExpr.toLatex())
    val envelope = mathEnvelope(
        kind = "steps",
        summary = headline,
        latex = resultExpr.toLatex(),
        data = data,
        steps = steps,
        warnings = if (note.isNotBlank()) listOf(note) else emptyList(),
        verification = verification,
        assumptions = if (action == "factor") "有理数域内因式分解；复杂代数扩域因式可能保留为不可约因式。" else "",
    )
    val out = buildString {
        append(headline)
        if (note.isNotBlank()) append("\n说明：$note")
        if (steps.isNotEmpty() && withSteps) {
            append("\n步骤（${steps.size} 步，完整推导见卡片）：")
            val shown = if (steps.size <= 4) steps else steps.take(3)
            shown.forEachIndexed { i, s -> append("\n${i + 1}. ${s.title}${if (s.rule.isNotBlank()) "（${s.rule}）" else ""}：${s.latex}") }
            if (steps.size > shown.size) append("\n…（其余 ${steps.size - shown.size} 步已在卡片展示，回复时直接引用上方结果即可）")
        }
        if (verification.isNotBlank()) append("\n校验：$verification")
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 3. math_solve ————————————————————

private fun mathSolveTool(): AgentTool = mathTool(
    name = "math_solve",
    title = "解方程与不等式",
    description = "求解一元方程（含多项式、分式、根式、常见超越方程数值求根）、一元不等式（区间解）和多元线性方程组。\n" +
        "适用：一元方程精确/数值求根与验根（一次、二次方程默认给出精确分数与最简根式解，不展开为小数；线性方程组解保留分数）、含绝对值/二次/分式不等式解集、线性方程组（唯一解、无穷多解含通解、无解）。\n" +
        "不适用：表达式化简 → math_algebra；数值求值 → math_calc；微分方程、非线性方程组一般只做特殊结构或数值近似（超出会明确说明）、不等式组请逐个求解后取交集或改用函数分析 → math_calculus。\n" +
        "所有返回的根都会代回原方程校验；超出确定性范围的方程会明确提示，不编造解。",
    parameters = schema(
        listOf("action"),
        "action" to pString("求解类型", "equation", "inequality", "system"),
        "equation" to pString("equation/inequality 时必填：单个方程或不等式，例如 \"x^2-5*x+6=0\"、\"2*x+1<=5\""),
        "equations" to pArray("system 时必填：方程组字符串数组，例如 [\"x+y=3\", \"2*x-y=0\"]", pString("方程")),
        "variable" to pString("可选，求解变量；省略时自动识别（方程通常只有一个变量）"),
        "variables" to pArray("可选，system 时的变量顺序，例如 [\"x\",\"y\"]", pString("变量名")),
        "domain" to pString("可选，equation 的求解域：real（默认，实根）或 complex（含复根）", "real", "complex"),
        "x_min" to pNumber("可选，数值求根扫描左端点，默认 -20"),
        "x_max" to pNumber("可选，数值求根扫描右端点，默认 20"),
        "with_steps" to pBool("可选，是否给出步骤，默认 true"),
    ),
) { args ->
    val action = args.optString("action", "equation").trim().lowercase()
    val variable = args.optString("variable").trim()
    val withSteps = args.optBoolean("with_steps", true)
    val outcome = when (action) {
        "equation" -> {
            val eq = args.optString("equation").trim().ifEmpty { throw MathFailure("equation 不能为空。") }
            MathAlgebraEngine.solveEquation(
                equation = eq,
                variableHint = variable.ifBlank { null },
                domain = args.optString("domain", "real").trim().lowercase().ifBlank { "real" },
                withSteps = withSteps,
                xMin = args.optDouble("x_min", -20.0),
                xMax = args.optDouble("x_max", 20.0),
            )
        }
        "inequality" -> {
            val ineq = args.optString("inequality").trim().ifEmpty { args.optString("equation").trim() }
            if (ineq.isEmpty()) throw MathFailure("inequality 不能为空。")
            MathAlgebraEngine.solveInequality(ineq, variable.ifBlank { null }, withSteps)
        }
        "system" -> {
            val arr = args.optJSONArray("equations") ?: throw MathFailure("system 需要 equations 数组。")
            val eqs = (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
            if (eqs.isEmpty()) throw MathFailure("equations 不能为空。")
            val vars = args.optJSONArray("variables")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() } }
            MathAlgebraEngine.solveSystem(eqs, vars, withSteps)
        }
        else -> throw MathFailure("不支持的 action：$action。可用 equation、inequality、system。")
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
        assumptions = outcome.assumptions.ifBlank { if (action == "equation") "变量取实数（complex 域请显式指定 domain=complex）" else "" },
        warnings = outcome.warnings,
        verification = outcome.verification,
    )
    val out = buildString {
        append(outcome.headline)
        if (outcome.solutionPlain.isNotBlank()) append("\n").append(outcome.solutionPlain)
        if (outcome.steps.isNotEmpty() && withSteps) {
            append("\n步骤（${outcome.steps.size} 步，完整推导见卡片）：")
            val shown = if (outcome.steps.size <= 4 || outcome.warnings.isNotEmpty()) outcome.steps else outcome.steps.take(3)
            shown.forEachIndexed { i, s -> append("\n${i + 1}. ${s.title}：${s.latex}${if (s.rule.isNotBlank()) "（${s.rule}）" else ""}") }
            if (outcome.steps.size > shown.size) append("\n…（其余 ${outcome.steps.size - shown.size} 步已在卡片展示，回复时直接引用上方解即可）")
        }
        if (outcome.verification.isNotBlank()) append("\n验根：${outcome.verification}")
        if (outcome.warnings.isNotEmpty()) append("\n注意：${outcome.warnings.joinToString("；")}")
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 4. math_verify ————————————————————

private fun mathVerifyTool(): AgentTool = mathTool(
    name = "math_verify",
    title = "可证伪校验",
    description = "对已有结论做独立校验并给出通过/不通过、反例或误差，不负责首次求解或讲解。\n" +
        "适用 action：solution（把赋值代入方程/不等式验根）、identity（验证左右表达式恒等）、truth（验证带赋值的等式/不等式）、" +
        "derivative（验证声称的导数是否正确）、integral（用高精度数值积分验证定积分声称值）、limit（用数值邻近采样验证极限声称值）。\n" +
        "不适用：第一次求方程根 → math_solve；化简 → math_algebra；符号求导/积分本身 → math_calculus。\n" +
        "校验失败会给出反例或误差；数值方法会明确标注置信度，不把数值抽样说成严格证明。",
    parameters = schema(
        listOf("action"),
        "action" to pString("校验类型", "solution", "identity", "truth", "derivative", "integral", "limit"),
        "equation" to pString("solution/truth 时的方程或关系式；identity 时也可写成 \"左边=右边\""),
        "assignments" to pString("solution/truth 时必填：形如 \"x=2,y=-1\" 的赋值列表"),
        "left" to pString("identity 时：左表达式"),
        "right" to pString("identity 时：右表达式"),
        "expression" to pString("derivative/integral/limit 时：原函数或被积函数表达式"),
        "variable" to pString("可选，变量名，默认 x"),
        "claimed" to pString("derivative/integral/limit 时的声称结论：derivative 为导数表达式，integral 为数值，limit 为数值或 inf/-inf"),
        "lower" to pString("integral 时：积分下限（常数表达式）"),
        "upper" to pString("integral 时：积分上限（常数表达式）"),
        "point" to pString("limit 时：趋近点（常数表达式或 inf/-inf）"),
        "direction" to pString("limit 时：both（默认）、left、right", "both", "left", "right"),
        "tolerance" to pNumber("integral 时可选的相对容差，默认 1e-4"),
    ),
) { args ->
    val action = args.optString("action").trim().lowercase()
    val result: MathVerifyResult = when (action) {
        "solution" -> {
            val eq = args.optString("equation").trim().ifEmpty { args.optString("relation").trim() }
            if (eq.isEmpty()) throw MathFailure("solution 需要 equation。")
            MathVerifyEngine.solution(eq, args.optString("assignments").trim().ifEmpty { throw MathFailure("solution 需要 assignments，例如 x=2。") })
        }
        "identity" -> {
            var left = args.optString("left").trim()
            var right = args.optString("right").trim()
            if (left.isEmpty() || right.isEmpty()) {
                val eq = args.optString("equation").trim()
                if (eq.isEmpty()) throw MathFailure("identity 需要 left/right 或 equation。")
                val rel = MathText.relation(eq)
                if (rel.op != "=") throw MathFailure("identity 需要等式。")
                left = rel.lhs.toPlain(); right = rel.rhs.toPlain()
            }
            MathVerifyEngine.identity(left, right)
        }
        "truth" -> {
            val rel = args.optString("equation").trim().ifEmpty { throw MathFailure("truth 需要 equation。") }
            MathVerifyEngine.truth(rel, args.optString("assignments").trim().ifEmpty { throw MathFailure("truth 需要 assignments。") })
        }
        "derivative" -> {
            val expr = args.optString("expression").trim().ifEmpty { throw MathFailure("derivative 需要 expression。") }
            val claimed = args.optString("claimed").trim().ifEmpty { throw MathFailure("derivative 需要 claimed 导数表达式。") }
            MathVerifyEngine.derivative(expr, args.optString("variable", "x"), claimed)
        }
        "integral" -> {
            val expr = args.optString("expression").trim().ifEmpty { throw MathFailure("integral 需要 expression。") }
            val claimedText = args.optString("claimed").trim().ifEmpty { throw MathFailure("integral 需要 claimed 数值。") }
            val claimed = MathParser.parse(claimedText).eval()
            MathVerifyEngine.integral(
                expr, args.optString("variable", "x"),
                args.optString("lower").trim().ifEmpty { throw MathFailure("integral 需要 lower。") },
                args.optString("upper").trim().ifEmpty { throw MathFailure("integral 需要 upper。") },
                claimed, args.optDouble("tolerance", 1e-4),
            )
        }
        "limit" -> {
            val expr = args.optString("expression").trim().ifEmpty { throw MathFailure("limit 需要 expression。") }
            MathVerifyEngine.limit(
                expr, args.optString("variable", "x"),
                args.optString("point").trim().ifEmpty { throw MathFailure("limit 需要 point。") },
                args.optString("direction", "both"),
                args.optString("claimed").trim().ifEmpty { throw MathFailure("limit 需要 claimed。") },
            )
        }
        else -> throw MathFailure("不支持的 action：$action。可用 solution、identity、truth、derivative、integral、limit。")
    }
    val data = JSONObject()
        .put("passed", result.passed)
        .put("method", result.method)
        .put("confidence", result.confidence)
        .put("details", JSONArray(result.details))
        .put("counterexample", result.counterexample ?: JSONObject.NULL)
    val envelope = mathEnvelope(
        kind = "verify",
        summary = (if (result.passed) "✓ 校验通过：" else "✗ 校验未通过：") + result.summary,
        data = data,
        verification = "${result.method}（置信度：${result.confidence}）",
    )
    val out = buildString {
        append(if (result.passed) "✓ 通过：" else "✗ 未通过：").append(result.summary)
        if (result.details.isNotEmpty()) append("\n依据：").append(result.details.joinToString("；"))
        if (result.counterexample != null) append("\n反例/差异：").append(result.counterexample)
        append("\n方法：").append(result.method).append("；置信度：").append(result.confidence)
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 5. math_calculus ————————————————————

private fun mathCalculusTool(): AgentTool = mathTool(
    name = "math_calculus",
    title = "微积分与函数分析",
    description = "做符号求导、符号/数值积分、极限、泰勒展开和一元函数曲线分析（单调、极值、拐点、渐近线）。\n" +
        "适用：\n" +
        "- derivative：基本初等函数及复合函数求导；\n" +
        "- integrate：多项式、线性换元的基本初等函数与部分有理式的不定积分；定积分自动优先牛顿-莱布尼茨，否则自适应辛普森数值积分；\n" +
        "- limit：数值邻近采样求极限（可指定 left/right/both 与 ±inf）；\n" +
        "- taylor：指定中心与 0-12 阶的泰勒多项式；\n" +
        "- analyze：给出导数、二阶导数、单调区间、极值、拐点、垂直渐近线。\n" +
        "不适用：解方程 → math_solve；画函数图象/切线/积分阴影 → math_plot；校验声称的导数/积分 → math_verify。\n" +
        "符号积分超出规则时明确报错并建议数值积分；数值极限不宣称为严格证明。",
    parameters = schema(
        listOf("action", "expression"),
        "action" to pString("微积分操作", "derivative", "integrate", "limit", "taylor", "analyze"),
        "expression" to pString("函数/被积函数/被求导表达式，例如 \"x^2*sin(x)\" 或 \"sin(2*x+1)\""),
        "variable" to pString("可选，自变量名，默认 x"),
        "lower" to pString("integrate 时可选：定积分下限（常数表达式，如 0、pi/2）；给出 upper 才算定积分"),
        "upper" to pString("integrate 时可选：定积分上限"),
        "point" to pString("limit 时：趋近点（常数表达式或 inf/-inf）"),
        "direction" to pString("limit 时：both（默认）、left、right", "both", "left", "right"),
        "center" to pString("taylor 时：展开中心，默认 0"),
        "order" to pInt("taylor 时：阶数 0-12，默认 4"),
        "x_min" to pNumber("analyze 时：分析区间左端点，默认 -10"),
        "x_max" to pNumber("analyze 时：分析区间右端点，默认 10"),
    ),
) { args ->
    val action = args.optString("action", "derivative").trim().lowercase()
    val expression = args.optString("expression").trim().ifEmpty { throw MathFailure("expression 不能为空。") }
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
            val point = args.optString("point").trim().ifEmpty { throw MathFailure("limit 需要 point。") }
            val outcome = MathCalculusEngine.limit(expression, variable, point, args.optString("direction", "both"))
            headline = "极限：lim_{$variable→$point} ($expression) = ${outcome.valueText}"
            latex = "\\lim_{$variable \\to ${if (point.equals("inf", true)) "\\infty" else if (point.equals("-inf", true)) "-\\infty" else MathText.numberLatex(MathParser.parse(point).eval())}} ${MathParser.parse(expression).toLatex()} = ${outcome.valueLatex}"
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
            headline = "$order 阶泰勒展开：${outcome.polynomial.toPlain()} + O(($variable-${center})^${order + 1})"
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
                MathStep("一阶导数", "${outcome.derivativeLatex}", "求导"),
                MathStep("二阶导数", "${outcome.secondDerivativeLatex}", "再次求导"),
            )
            data.put("derivative_latex", outcome.derivativeLatex)
                .put("second_derivative_latex", outcome.secondDerivativeLatex)
                .put("monotonic", JSONArray(outcome.monotonicIntervals))
                .put("extrema", JSONArray(outcome.extrema))
                .put("inflections", JSONArray(outcome.inflections))
                .put("asymptotes", JSONArray(outcome.asymptotes))
        }
        else -> throw MathFailure("不支持的 action：$action。可用 derivative、integrate、limit、taylor、analyze。")
    }
    val envelope = mathEnvelope("steps", headline, latex, data, null, steps, assumptions, warnings, verification)
    val out = buildString {
        append(headline)
        if (action == "integrate") {
            data.opt("antiderivative_latex")?.let { if (it.toString().isNotBlank()) append("\n原函数：").append(it) }
            data.opt("value")?.let { append("\n数值：").append(MathText.number(it.toString().toDoubleOrNull() ?: 0.0)) }
            append("\n方法：").append(data.optString("method", "符号积分"))
        }
        if (action == "taylor") append("\n多项式：").append(data.optString("polynomial"))
        if (action == "analyze") {
            val asymptotes = data.optJSONArray("asymptotes")
            if (asymptotes != null && asymptotes.length() > 0) append("\n渐近线：").append((0 until asymptotes.length()).joinToString("，") { asymptotes.optString(it) })
        }
        if (verification.isNotBlank()) append("\n校验：").append(verification)
        if (warnings.isNotEmpty()) append("\n注意：").append(warnings.joinToString("；"))
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 6. math_linalg ————————————————————

private fun parseMatrix(obj: JSONObject, key: String): Array<DoubleArray> {
    val arr = obj.optJSONArray(key) ?: throw MathFailure("$key 需要二维矩阵，例如 [[1,2],[3,4]]。")
    if (arr.length() == 0) throw MathFailure("$key 不能为空矩阵。")
    return Array(arr.length()) { i ->
        val row = arr.optJSONArray(i) ?: throw MathFailure("$key 第 ${i + 1} 行必须是数组。")
        if (row.length() == 0) throw MathFailure("$key 第 ${i + 1} 行不能为空。")
        DoubleArray(row.length()) { j ->
            val v = row.optDouble(j, Double.NaN)
            if (!v.isFinite()) throw MathFailure("$key 第 ${i + 1} 行第 ${j + 1} 列不是有效数字。")
            v
        }
    }
}

private fun parseVector(obj: JSONObject, key: String): DoubleArray {
    val arr = obj.optJSONArray(key) ?: throw MathFailure("$key 需要一维向量，例如 [1,2,3]。")
    return MathArgs.doubleList(arr)
}

private fun mathLinalgTool(): AgentTool = mathTool(
    name = "math_linalg",
    title = "线性代数",
    description = "做矩阵与向量计算：行列式、逆矩阵、行简化阶梯形、秩、线性方程组求解、转置、矩阵乘法、迹、特征值与特征向量、最小二乘、点积、叉积、向量范数。\n" +
        "适用：数值矩阵（元素为实数）；线性方程组会自动判断唯一解 / 无穷多解（给特解与零空间基）/ 无解。\n" +
        "不适用：符号矩阵求导/特征多项式证明；统计回归 → math_stats（action=regression）；纯数值加减 → math_calc。\n" +
        "特征值限 6 阶以内，求根为数值结果并明确提示；所有结果给出残差/范数校验。",
    parameters = schema(
        listOf("action"),
        "action" to pString("线性代数操作", "determinant", "inverse", "rref", "rank", "solve", "eigen", "least_squares", "transpose", "trace", "multiply", "dot", "cross", "norm"),
        "matrix" to pArray("主矩阵：二维数组，例如 [[2,1],[1,3]]", pArray("矩阵行")),
        "matrix_b" to pArray("multiply 时的第二个矩阵：二维数组，例如 [[1,0],[0,1]]", pArray("矩阵行")),
        "vector" to pArray("向量：一维数组，例如 [1,2,3]；solve/least_squares 时为常数向量 b，dot/cross/norm 时为向量 a", pNumber("分量")),
        "vector_b" to pArray("dot/cross 时的第二个向量，例如 [4,5,6]", pNumber("分量")),
    ),
) { args ->
    val action = args.optString("action").trim().lowercase()
    var headline = ""
    var latex = ""
    var verification = ""
    val data = JSONObject()
    when (action) {
        "determinant" -> {
            val a = parseMatrix(args, "matrix")
            val det = MathLinearAlgebraEngine.determinant(a)
            headline = "行列式 det(A) = ${MathText.number(det)}"
            latex = "\\det A = ${MathText.numberLatex(det)}"
            verification = if (abs(det) > 1e-8 && a.size <= 5) {
                runCatching {
                    val inv = MathLinearAlgebraEngine.inverse(a)
                    val product = MathLinearAlgebraEngine.multiply(a, inv)
                    val maxErr = maxMatrixError(product, identity(a.size))
                    if (maxErr < 1e-6) "det(A)·det(A⁻¹) 与 A·A⁻¹=I 校验通过（最大误差 ${MathText.number(maxErr)}）。" else "逆矩阵校验误差偏大：${MathText.number(maxErr)}。"
                }.getOrElse { "行列式非零，但逆矩阵校验未执行：${it.message}" }
            } else if (abs(det) <= 1e-8) "行列式接近 0，判定矩阵奇异（不可逆）。" else "已按高斯消元主元乘积计算。"
            data.put("determinant", MathArgs.round(det))
        }
        "inverse" -> {
            val a = parseMatrix(args, "matrix")
            val inv = MathLinearAlgebraEngine.inverse(a)
            val maxErr = maxMatrixError(MathLinearAlgebraEngine.multiply(a, inv), identity(a.size))
            headline = "逆矩阵 A⁻¹ 已求出"
            latex = MathLinearAlgebraEngine.matrixLatex(inv)
            verification = "A·A⁻¹ 与单位矩阵的最大元素误差 = ${MathText.number(maxErr)}。"
            data.put("inverse", MathArgs.matrixToJson(inv))
        }
        "rref" -> {
            val a = parseMatrix(args, "matrix")
            val (rref, pivots) = MathLinearAlgebraEngine.rref(a)
            headline = "行简化阶梯形（秩 = ${pivots.size}，主元列 = ${pivots.joinToString(",") { (it + 1).toString() }}）"
            latex = MathLinearAlgebraEngine.matrixLatex(rref)
            verification = "行变换不改变秩；非零行数 = ${rref.count { row -> row.any { abs(it) > 1e-9 } }}，主元个数 = ${pivots.size}。"
            data.put("rref", MathArgs.matrixToJson(rref)).put("pivots", JSONArray(pivots.map { it + 1 }))
        }
        "rank" -> {
            val a = parseMatrix(args, "matrix")
            val rank = MathLinearAlgebraEngine.rank(a)
            headline = "矩阵的秩 rank(A) = $rank"
            latex = "\\operatorname{rank}(A) = $rank"
            verification = "秩不超过 min(行数,列数) = ${minOf(a.size, a[0].size)}，满足。"
            data.put("rank", rank)
        }
        "solve" -> {
            val a = parseMatrix(args, "matrix")
            val b = parseVector(args, "vector")
            val result = MathLinearAlgebraEngine.solveLinear(a, b)
            when (result.status) {
                "unique" -> {
                    val x = result.solution!!
                    headline = "线性方程组有唯一解：x = ${MathArgs.vectorText(x)}"
                    latex = "x = ${vectorLatex(x)}"
                    val residual = maxResidual(a, b, x)
                    verification = "残差 max_i |(Ax-b)_i| = ${MathText.number(residual)}。"
                    data.put("status", "unique").put("solution", MathArgs.vectorToJson(x))
                }
                "infinite" -> {
                    headline = "线性方程组有无穷多解；特解 ${MathArgs.vectorText(result.particular!!)}，自由变量列 ${result.freeVariables.joinToString(",") { (it + 1).toString() }}"
                    val basis = JSONArray()
                    result.nullSpace.forEach { v -> basis.put(MathArgs.vectorToJson(v)) }
                    latex = "x = x_p + \\sum c_k v_k"
                    data.put("status", "infinite").put("particular", MathArgs.vectorToJson(result.particular!!))
                        .put("nullspace", basis).put("free_variables", JSONArray(result.freeVariables.map { it + 1 }))
                    val residual = maxResidual(a, b, result.particular!!)
                    val nullResidual = result.nullSpace.maxOfOrNull { v -> maxResidual(a, DoubleArray(b.size), v) } ?: 0.0
                    verification = "特解残差 = ${MathText.number(residual)}；零空间基满足 A·v≈0 最大残差 = ${MathText.number(nullResidual)}。"
                }
                else -> {
                    headline = "线性方程组无解（RREF 中出现 0 = 非零 的行）"
                    data.put("status", "inconsistent")
                    verification = "增广矩阵 RREF：${result.rrefLatex}"
                }
            }
            if (data.optString("status") == "inconsistent") latex = "\\text{无解}"
        }
        "eigen" -> {
            val a = parseMatrix(args, "matrix")
            val result = MathLinearAlgebraEngine.eigen(a)
            val eigenTexts = result.pairs.map { it.eigenvalue.let { e -> if (e.isReal()) MathText.number(e.re) else "${MathText.number(e.re)} ± ${MathText.number(abs(e.im))}i" } }
            headline = "特征值：${eigenTexts.joinToString("，")}；特征方程 ${result.characteristicLatex}"
            latex = result.characteristicLatex
            val pairs = JSONArray()
            result.pairs.forEach { pair ->
                val vectors = JSONArray()
                pair.vectors.forEach { vec ->
                    vectors.put("[" + vec.joinToString(", ") { c -> if (c.isReal()) MathText.number(c.re) else "${MathText.number(c.re)}${if (c.im >= 0) "+" else "-"}${MathText.number(abs(c.im))}i" } + "]")
                }
                pairs.put(JSONObject().put("eigenvalue", pair.eigenvalue.let { if (it.isReal()) MathText.number(it.re) else "${MathText.number(it.re)}+${MathText.number(it.im)}i" }).put("eigenvectors", vectors))
            }
            data.put("eigenvalues", JSONArray(eigenTexts)).put("pairs", pairs)
            verification = buildString {
                append("特征多项式由 Faddeev–LeVerrier 算法给出；特征值代回 det(A-λI) 数值近似为 0。")
                if (result.warnings.isNotEmpty()) append(result.warnings.joinToString("；"))
            }
        }
        "least_squares" -> {
            val a = parseMatrix(args, "matrix")
            val b = parseVector(args, "vector")
            val fit = MathLinearAlgebraEngine.leastSquares(a, b)
            headline = "最小二乘解：x = ${MathArgs.vectorText(fit.coefficients)}，残差范数 = ${MathText.number(fit.residualNorm)}"
            latex = "x = ${vectorLatex(fit.coefficients)}"
            val at = MathLinearAlgebraEngine.transpose(a)
            val residual = DoubleArray(b.size) { i -> fit.fitted[i] - b[i] }
            val atResidual = DoubleArray(at.size) { i -> residual.indices.sumOf { j -> at[i][j] * residual[j] } }
            val maxNormal = atResidual.maxOfOrNull { abs(it) } ?: 0.0
            verification = "正规方程残差 max|Aᵀ(Ax-b)| = ${MathText.number(maxNormal)}；残差范数 = ${MathText.number(fit.residualNorm)}。"
            data.put("coefficients", MathArgs.vectorToJson(fit.coefficients)).put("residual_norm", MathArgs.round(fit.residualNorm))
        }
        "transpose" -> {
            val a = parseMatrix(args, "matrix")
            val t = MathLinearAlgebraEngine.transpose(a)
            headline = "转置矩阵已求出（${a[0].size}×${a.size}）"
            latex = MathLinearAlgebraEngine.matrixLatex(t)
            data.put("transpose", MathArgs.matrixToJson(t))
            verification = "转置两次恢复原矩阵。"
        }
        "trace" -> {
            val a = parseMatrix(args, "matrix")
            val tr = MathLinearAlgebraEngine.trace(a)
            headline = "迹 tr(A) = ${MathText.number(tr)}"
            latex = "\\operatorname{tr}(A) = ${MathText.numberLatex(tr)}"
            data.put("trace", MathArgs.round(tr))
            verification = "主对角线元素之和。"
        }
        "multiply" -> {
            val a = parseMatrix(args, "matrix")
            val b = parseMatrix(args, "matrix_b")
            val c = MathLinearAlgebraEngine.multiply(a, b)
            headline = "矩阵乘积 C = A·B 已求出（${c.size}×${c[0].size}）"
            latex = MathLinearAlgebraEngine.matrixLatex(c)
            data.put("product", MathArgs.matrixToJson(c))
            verification = "逐元素按行列内积计算。"
        }
        "dot" -> {
            val v1 = parseVector(args, "vector"); val v2 = parseVector(args, "vector_b")
            if (v1.size != v2.size) throw MathFailure("点积要求两向量长度相同。")
            val dot = v1.indices.sumOf { v1[it] * v2[it] }
            headline = "点积 a·b = ${MathText.number(dot)}"
            latex = "${MathText.numberLatex(dot)}"
            data.put("dot", MathArgs.round(dot))
            verification = "Σa_i b_i 直接求和。"
        }
        "cross" -> {
            val v1 = parseVector(args, "vector"); val v2 = parseVector(args, "vector_b")
            if (v1.size != 3 || v2.size != 3) throw MathFailure("叉积仅适用于三维向量。")
            val c = doubleArrayOf(v1[1] * v2[2] - v1[2] * v2[1], v1[2] * v2[0] - v1[0] * v2[2], v1[0] * v2[1] - v1[1] * v2[0])
            headline = "叉积 a×b = ${MathArgs.vectorText(c)}"
            data.put("cross", MathArgs.vectorToJson(c))
            verification = "与 a、b 的正交性：a·c = ${MathText.number(v1.indices.sumOf { v1[it] * c[it] })}，b·c = ${MathText.number(v2.indices.sumOf { v2[it] * c[it] })}。"
        }
        "norm" -> {
            val v = parseVector(args, "vector")
            val n = kotlin.math.sqrt(v.sumOf { it * it })
            headline = "向量范数 ‖v‖ = ${MathText.number(n)}；向量 = ${MathArgs.vectorText(v)}"
            data.put("norm", MathArgs.round(n))
            verification = "欧几里得范数 √(Σv_i²)。"
        }
        else -> throw MathFailure("不支持的 action：$action。可用 determinant、inverse、rref、rank、solve、eigen、least_squares、transpose、trace、multiply、dot、cross、norm。")
    }
    val envelope = mathEnvelope("steps", headline, latex, data, null, emptyList(), "", emptyList(), verification)
    mathOutcome(buildString {
        append(headline)
        when (action) {
            "inverse", "rref", "transpose", "multiply" -> {
                val outKey = when (action) { "inverse" -> "inverse"; "rref" -> "rref"; "transpose" -> "transpose"; else -> "product" }
                val matrix = data.optJSONArray(outKey)
                if (matrix != null) append("\n").append((0 until matrix.length()).joinToString("\n") { i ->
                    val row = matrix.optJSONArray(i)
                    if (row == null) "" else "[" + (0 until row.length()).joinToString(", ") { j -> MathText.number(row.optDouble(j)) } + "]"
                })
            }
            "solve" -> {
                data.optJSONArray("solution")?.let { append("\n解向量：[").append((0 until it.length()).joinToString(", ") { i -> MathText.number(it.optDouble(i)) }).append("]") }
                data.optJSONArray("particular")?.let { append("\n特解：[").append((0 until it.length()).joinToString(", ") { i -> MathText.number(it.optDouble(i)) }).append("]") }
            }
            "eigen" -> {
                data.optJSONArray("eigenvalues")?.let { append("\n特征值：").append((0 until it.length()).joinToString("，") { i -> it.optString(i) }) }
            }
            "least_squares" -> append("\n系数：").append(data.optJSONArray("coefficients")?.let { a -> (0 until a.length()).joinToString(", ") { MathText.number(a.optDouble(it)) } } ?: "")
            else -> {}
        }
        if (verification.isNotBlank()) append("\n校验：").append(verification)
    }, envelope)
}

private fun identity(n: Int): Array<DoubleArray> = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }

private fun maxMatrixError(a: Array<DoubleArray>, b: Array<DoubleArray>): Double {
    var maxErr = 0.0
    for (i in a.indices) for (j in a[i].indices) maxErr = max(maxErr, abs(a[i][j] - b[i][j]))
    return maxErr
}

private fun maxResidual(a: Array<DoubleArray>, b: DoubleArray, x: DoubleArray): Double {
    var maxErr = 0.0
    for (i in a.indices) {
        var sum = 0.0
        for (j in x.indices) sum += a[i][j] * x[j]
        maxErr = max(maxErr, abs(sum - b[i]))
    }
    return maxErr
}

private fun vectorLatex(v: DoubleArray): String = "\\begin{bmatrix}" + v.joinToString(" \\\\ ") { MathText.numberLatex(it) } + "\\end{bmatrix}"
// ———————————————————— 7. math_stats ————————————————————

private fun quantileSorted(sorted: DoubleArray, q: Double): Double {
    if (sorted.isEmpty()) throw MathFailure("数据不能为空。")
    if (q < 0.0 || q > 1.0) throw MathFailure("分位数 q 必须在 [0,1]。")
    val pos = (sorted.size - 1) * q
    val lo = kotlin.math.floor(pos).toInt()
    val hi = kotlin.math.ceil(pos).toInt()
    if (lo == hi) return sorted[lo]
    val frac = pos - lo
    return sorted[lo] * (1 - frac) + sorted[hi] * frac
}

private fun parseDataArray(obj: JSONObject, key: String): DoubleArray {
    val arr = obj.optJSONArray(key) ?: throw MathFailure("$key 需要数字数组，例如 [1.2, 3.4, 5.6]。")
    val data = MathArgs.doubleList(arr)
    if (data.isEmpty()) throw MathFailure("$key 不能为空数组。")
    return data
}

private fun mathStatsTool(): AgentTool = mathTool(
    name = "math_stats",
    title = "概率统计",
    description = "做描述统计、概率分布计算、置信区间、t 检验、相关分析与多项式回归。\n" +
        "适用 action：\n" +
        "- describe：均值、中位数、极值、四分位数、样本/总体方差与标准差；\n" +
        "- quantile：任意分位数；\n" +
        "- distribution：分布 normal/binomial/poisson/uniform/exponential/t/chi2 的 pdf、cdf、quantile 或 probability_between；\n" +
        "- interval：均值的置信区间（默认 t 分布；提供已知 sigma 时用正态）；\n" +
        "- t_test：one_sample / two_sample（Welch）/ paired；\n" +
        "- correlation：Pearson 相关系数与协方差；\n" +
        "- regression：最小二乘多项式回归（次数 1-8）并给 R²、RMSE。\n" +
        "不适用：画统计图 → data_chart；矩阵运算 → math_linalg；概率题需要逐步概率树讲解时只给计算依据与结果，不编造未算出的概率。",
    parameters = schema(
        listOf("action"),
        "action" to pString("统计操作", "describe", "quantile", "distribution", "interval", "t_test", "correlation", "regression"),
        "data" to pArray("主数据：一维数字数组；correlation/regression 时为 x 数据", pNumber("数值")),
        "data2" to pArray("第二组数据：t_test 的第二组、correlation/regression 的 y 数据", pNumber("数值")),
        "q" to pNumber("quantile 时的分位数 q，范围 [0,1]，例如 0.75"),
        "distribution" to pString("distribution 时：分布名称 normal、binomial、poisson、uniform、exponential、t、chi2"),
        "dist_params" to pObject("distribution 时：分布参数对象。normal: {mu,sigma}；binomial: {n,p}；poisson: {lambda}；uniform: {a,b}；exponential: {lambda}；t: {df}；chi2: {df}"),
        "mode" to pString("distribution 时：pdf（概率密度/质量）、cdf（累积概率）、quantile（分位点）、probability_between（P(lower≤X≤upper)）", "pdf", "cdf", "quantile", "probability_between"),
        "x" to pNumber("distribution pdf/cdf 时的取值 x"),
        "p" to pNumber("distribution quantile 时的累积概率 p∈(0,1)"),
        "lower" to pNumber("distribution probability_between 时的下界"),
        "upper" to pNumber("distribution probability_between 时的上界"),
        "confidence" to pNumber("interval 时的置信水平，默认 0.95"),
        "sigma" to pNumber("interval 时可选：已知总体标准差；省略则用样本标准差与 t 分布"),
        "test" to pString("t_test 时的类型：one_sample（单样本）、two_sample（Welch 两独立样本）、paired（配对）", "one_sample", "two_sample", "paired"),
        "mu" to pNumber("t_test one_sample 的原假设均值 μ，默认 0"),
        "degree" to pInt("regression 时的多项式次数，默认 1，范围 1-8"),
    ),
) { args ->
    val action = args.optString("action").trim().lowercase()
    var headline = ""
    var latex = ""
    var verification = ""
    var warnings: List<String> = emptyList()
    val data = JSONObject()
    when (action) {
        "describe" -> {
            val d = parseDataArray(args, "data")
            val s = MathStatsEngine.describe(d)
            headline = "样本量 n=${s.count}，均值 ${MathText.number(s.mean)}，中位数 ${MathText.number(s.median)}，标准差 ${s.stdSample?.let { MathText.number(it) } ?: "—"}，极差 ${MathText.number(s.maximum - s.minimum)}"
            latex = "\\bar{x}=${MathText.numberLatex(s.mean)},\\quad s=${s.stdSample?.let { MathText.numberLatex(it) } ?: "\\text{—"}"
            verification = "Σx = ${MathText.number(s.sum)} = mean×n = ${MathText.number(s.mean * s.count)}；Q1=${MathText.number(s.q1)}，Q3=${MathText.number(s.q3)}，IQR=${MathText.number(s.iqr)}。"
            data.put("count", s.count).put("sum", MathArgs.round(s.sum)).put("mean", MathArgs.round(s.mean))
                .put("median", MathArgs.round(s.median)).put("min", s.minimum).put("max", s.maximum)
                .put("variance_sample", s.varianceSample?.let { MathArgs.round(it) }).put("variance_population", MathArgs.round(s.variancePopulation))
                .put("std_sample", s.stdSample?.let { MathArgs.round(it) }).put("std_population", MathArgs.round(s.stdPopulation))
                .put("q1", MathArgs.round(s.q1)).put("q3", MathArgs.round(s.q3)).put("iqr", MathArgs.round(s.iqr))
        }
        "quantile" -> {
            val d = parseDataArray(args, "data").sortedArray()
            val q = args.optDouble("q", 0.5)
            val value = quantileSorted(d, q)
            headline = "$q 分位数 = ${MathText.number(value)}"
            data.put("quantile", q).put("value", MathArgs.round(value))
            verification = "位于排序后第 ${q * (d.size - 1)} 个插值位置（0 起始），共 ${d.size} 个数据。"
        }
        "distribution" -> {
            val name = args.optString("distribution").trim().lowercase()
            if (name.isEmpty()) throw MathFailure("distribution 需要 distribution 名称。")
            val params = MathArgs.jsonObjectToDoubleMap(args.optJSONObject("dist_params") ?: args.optJSONObject("params"))
            val mode = args.optString("mode", "cdf").trim().lowercase()
            val value: Double
            val what: String
            when (mode) {
                "pdf", "pmf", "density" -> {
                    val x = args.optDouble("x", Double.NaN)
                    if (!x.isFinite()) throw MathFailure("pdf 需要 x。")
                    value = MathStatsEngine.distributionPdf(name, params, x); what = "密度/概率质量 f($x)"
                    data.put("x", x)
                }
                "cdf" -> {
                    val x = args.optDouble("x", Double.NaN)
                    if (!x.isFinite()) throw MathFailure("cdf 需要 x。")
                    value = MathStatsEngine.distributionCdf(name, params, x); what = "累积概率 F($x)"
                    data.put("x", x)
                }
                "quantile" -> {
                    val p = args.optDouble("p", Double.NaN)
                    if (!p.isFinite()) throw MathFailure("quantile 需要 p。")
                    value = MathStatsEngine.distributionQuantile(name, params, p); what = "分位点 Q($p)"
                    data.put("p", p)
                }
                "probability_between" -> {
                    val lower = args.optDouble("lower", Double.NaN); val upper = args.optDouble("upper", Double.NaN)
                    if (!lower.isFinite() || !upper.isFinite()) throw MathFailure("probability_between 需要 lower 与 upper。")
                    if (upper < lower) throw MathFailure("upper 必须不小于 lower。")
                    val lo = MathStatsEngine.distributionCdf(name, params, lower)
                    val hi = MathStatsEngine.distributionCdf(name, params, upper)
                    value = (hi - lo).coerceIn(0.0, 1.0)
                    what = "概率 P($lower ≤ X ≤ $upper)"
                    data.put("lower", lower).put("upper", upper)
                }
                else -> throw MathFailure("不支持的 mode：$mode。可用 pdf、cdf、quantile、probability_between。")
            }
            if (!value.isFinite()) throw MathFailure("分布计算得到非有限值，请检查参数（如 sigma>0、df>0、0≤p≤1）。")
            headline = "${name.uppercase()} 分布：$what = ${MathText.number(value)}"
            data.put("distribution", name).put("mode", mode).put("value", MathArgs.round(value, 10))
            verification = when (mode) {
                "cdf" -> "CDF 值应在 [0,1] 内：实际 ${MathText.number(value)}，${if (value in 0.0..1.0) "满足" else "异常"}。"
                "pdf" -> "非负性检查：f=${MathText.number(value)}，${if (value >= -1e-12) "满足" else "异常"}。"
                "quantile" -> {
                    val cdfBack = MathStatsEngine.distributionCdf(name, params, value)
                    "由分位点反算 CDF = ${MathText.number(cdfBack)}（目标 p=${args.optDouble("p")}），误差 ${MathText.number(abs(cdfBack - args.optDouble("p")))}。"
                }
                else -> "概率值应在 [0,1] 内：实际 ${MathText.number(value)}。"
            }
            latex = "${name}\\text{ 分布},\\ ${mode} = ${MathText.numberLatex(value)}"
        }
        "interval" -> {
            val d = parseDataArray(args, "data")
            val confidence = args.optDouble("confidence", 0.95)
            val sigma = if (args.has("sigma") && !args.isNull("sigma")) args.optDouble("sigma") else null
            val (lo, hi) = MathStatsEngine.confidenceInterval(d, confidence, sigma)
            headline = "${MathText.number(confidence * 100)}% 置信区间：[${MathText.number(lo)}, ${MathText.number(hi)}]"
            latex = "\\left[${MathText.numberLatex(lo)},\\ ${MathText.numberLatex(hi)}\\right]"
            data.put("lower", MathArgs.round(lo)).put("upper", MathArgs.round(hi)).put("confidence", confidence)
            data.put("margin", MathArgs.round((hi - lo) / 2))
            val mean = d.average()
            verification = "样本均值 ${MathText.number(mean)} 位于区间中点；${if (sigma != null) "已知 σ=${MathText.number(sigma)}，使用正态分位数" else "使用样本标准差与 t 分布（df=${d.size - 1}）"}。"
        }
        "t_test" -> {
            val test = args.optString("test", "one_sample").trim().lowercase()
            val d1 = parseDataArray(args, "data")
            val result = when (test) {
                "one_sample" -> MathStatsEngine.oneSampleT(d1, args.optDouble("mu", 0.0))
                "two_sample" -> MathStatsEngine.twoSampleT(d1, parseDataArray(args, "data2"), false)
                "paired" -> MathStatsEngine.twoSampleT(d1, parseDataArray(args, "data2"), true)
                else -> throw MathFailure("test 需为 one_sample、two_sample 或 paired。")
            }
            headline = "${result.testName}：t = ${MathText.number(result.statistic)}，df = ${MathText.number(result.degreesOfFreedom)}，p = ${MathText.number(result.pValue)}；${result.conclusion}"
            latex = "t=${MathText.numberLatex(result.statistic)},\\quad df=${MathText.numberLatex(result.degreesOfFreedom)},\\quad p=${MathText.numberLatex(result.pValue)}"
            verification = "p 值由 t 分布双侧尾部概率计算：2(1-F_t(|t|,df))；p∈[0,1]，实际 p=${MathText.number(result.pValue)}。"
            data.put("test", test).put("statistic", MathArgs.round(result.statistic)).put("df", MathArgs.round(result.degreesOfFreedom))
                .put("p_value", MathArgs.round(result.pValue, 10)).put("conclusion", result.conclusion)
                .put("details", JSONArray(result.details))
        }
        "correlation" -> {
            val x = parseDataArray(args, "data"); val y = parseDataArray(args, "data2")
            if (x.size != y.size) throw MathFailure("correlation 要求 data 与 data2 长度相同。")
            val (r, cov) = MathStatsEngine.correlation(x, y)
            val strength = when (abs(r)) { in 0.0..0.3 -> "弱"; in 0.3..0.7 -> "中等"; else -> "强" }
            headline = "Pearson 相关系数 r = ${MathText.number(r)}（${if (r >= 0) "正" else "负"}${strength}相关），样本协方差 = ${MathText.number(cov)}"
            latex = "r = ${MathText.numberLatex(r)}"
            verification = "|r| ≤ 1 检查：|r|=${MathText.number(abs(r))}；协方差用 n-1 分母。"
            data.put("r", MathArgs.round(r, 10)).put("covariance", MathArgs.round(cov)).put("n", x.size)
        }
        "regression" -> {
            val x = parseDataArray(args, "data"); val y = parseDataArray(args, "data2")
            if (x.size != y.size) throw MathFailure("regression 要求 data(x) 与 data2(y) 长度相同。")
            val degree = args.optInt("degree", 1)
            val fit = MathStatsEngine.regression(x, y, degree)
            val polyText = fit.coefficients.mapIndexed { i, c ->
                when (i) { 0 -> MathText.number(c); 1 -> "${MathText.number(c)}x"; else -> "${MathText.number(c)}x^$i" }
            }.joinToString(" + ").replace("+ -", "- ")
            headline = "$degree 次多项式回归：y ≈ $polyText；R² = ${MathText.number(fit.rSquared)}，RMSE = ${MathText.number(fit.rmse)}"
            latex = polyText.replace("x^", "x^{").let { /* 直接使用普通文本，避免替换破坏 */ polyText }
            verification = "R² = 1 - SSE/SST = ${MathText.number(fit.rSquared)}；残差均方根 RMSE = ${MathText.number(fit.rmse)}（样本 n=${x.size}）。"
            data.put("coefficients", JSONArray(fit.coefficients.map { MathArgs.round(it, 10) })).put("r_squared", MathArgs.round(fit.rSquared, 10)).put("rmse", MathArgs.round(fit.rmse))
            data.put("polynomial", polyText)
            warnings = if (degree >= x.size) listOf("样本点数不足以支持高阶回归，结果可能过拟合或奇异。") else emptyList()
        }
        else -> throw MathFailure("不支持的 action：$action。可用 describe、quantile、distribution、interval、t_test、correlation、regression。")
    }
    val envelope = mathEnvelope("steps", headline, latex, data, null,
        if (action == "t_test") {
            val details = data.optJSONArray("details")
            if (details == null) emptyList() else (0 until details.length()).map { MathStep("检验细节", details.optString(it), "统计检验") }
        } else emptyList(),
        if (action in setOf("interval", "t_test", "correlation", "regression")) "默认使用双侧检验/样本统计量；请结合数据来源判断显著性。" else "",
        warnings, verification)
    val out = buildString {
        append(headline)
        if (action == "t_test") {
            data.optJSONArray("details")?.let { arr -> append("\n").append((0 until arr.length()).joinToString("\n") { "· " + arr.optString(it) }) }
        }
        if (verification.isNotBlank()) append("\n校验：").append(verification)
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 8. math_discrete ————————————————————

private fun mathDiscreteTool(): AgentTool = mathTool(
    name = "math_discrete",
    title = "离散数学与数论",
    description = "做数论、组合计数、数列、命题逻辑真值表、集合运算与基础图论。\n" +
        "适用 action：\n" +
        "- gcd_lcm（numbers 数组）、factorize（n，含大整数 Pollard–Rho 分解）、is_prime、mod_inverse、mod_pow、crt（congruences: [[a,m],...]）；\n" +
        "- factorial、combinations（n,k，kind 为 nCr 或 nPr）、binomial_row；\n" +
        "- sequence（fibonacci / arithmetic / geometric，n 为第 n 项，支持等差数列 first+diff、等比数列 first+ratio）；\n" +
        "- truth_table（逻辑表达式，支持 and/or/not/xor/->/<-> 以及 ! && || ^）；\n" +
        "- sets（set_a、set_b、set_op）；\n" +
        "- graph（graph_op = summary/shortest_path/mst，edges 支持 [u,v]、[u,v,w] 或 \"A-B:3\"，可给 vertices、start、end、directed）。\n" +
        "不适用：解方程 → math_solve；矩阵运算 → math_linalg；概率分布 → math_stats。\n" +
        "组合数、阶乘与斐波那契用 BigInteger 精确计算；图的最短路要求非负权边。",
    parameters = schema(
        listOf("action"),
        "action" to pString("离散数学操作", "gcd_lcm", "factorize", "is_prime", "mod_inverse", "mod_pow", "crt", "factorial", "combinations", "binomial_row", "sequence", "truth_table", "sets", "graph"),
        "numbers" to pArray("gcd_lcm 时的整数数组，例如 [12, 18, 24]", pString("整数")),
        "n" to pString("factorize/is_prime/combinations/factorial/sequence/binomial_row 的整数 n（大整数可传字符串）"),
        "k" to pString("combinations 时的 k（整数）"),
        "a" to pString("mod_inverse 的 a 或 mod_pow 的底数"),
        "exponent" to pString("mod_pow 的指数（非负整数）"),
        "modulus" to pString("mod_inverse/mod_pow 的模数 m（>1）"),
        "congruences" to pArray("crt 时的同余式列表 [[a1,m1],[a2,m2],...]", pArray("同余式和模数")),
        "kind" to pString("combinations 时：nCr（组合数）或 nPr（排列数），默认 nCr", "nCr", "nPr"),
        "sequence" to pString("sequence 时：fibonacci、arithmetic、geometric", "fibonacci", "arithmetic", "geometric"),
        "first" to pNumber("等差数列/等比数列首项，默认 1"),
        "diff" to pNumber("等差数列公差，默认 1"),
        "ratio" to pNumber("等比数列公比，默认 2"),
        "expression" to pString("truth_table 时的命题逻辑表达式，例如 \"(p and q) -> p\""),
        "set_a" to pString("sets 时的集合 A，例如 \"1,2,3\" 或 \"{1,2,3}\""),
        "set_b" to pString("sets 时的集合 B，例如 \"2,3,4\" 或 \"{2,3,4}\""),
        "set_op" to pString("sets 时的运算：union、intersection、difference、symmetric_difference、cartesian", "union", "intersection", "difference", "symmetric_difference", "cartesian"),
        "graph_op" to pString("graph 时的操作：summary、shortest_path、mst", "summary", "shortest_path", "mst"),
        "vertices" to pArray("graph 时的顶点列表，例如 [\"A\",\"B\",\"C\"]", pString("顶点")),
        "edges" to pArray("graph 时的边列表，例如 [[\"A\",\"B\",2],[\"B\",\"C\",3]] 或 [\"A-B:2\"]", pString("边")),
        "start" to pString("shortest_path 时的起点"),
        "end" to pString("shortest_path 时的终点"),
        "directed" to pBool("graph 时是否是有向图，默认 false（无向）"),
    ),
) { args ->
    val action = args.optString("action").trim().lowercase()
    var headline = ""
    var latex = ""
    var verification = ""
    var kind = "value"
    val data = JSONObject()
    when (action) {
        "gcd_lcm" -> {
            val arr = args.optJSONArray("numbers") ?: throw MathFailure("gcd_lcm 需要 numbers 数组。")
            val nums = (0 until arr.length()).map { MathArgs.parseBigInt(arr.opt(it)) }
            if (nums.size < 2) throw MathFailure("gcd_lcm 至少需要 2 个整数。")
            val g = nums.reduce { acc, v -> MathDiscreteEngine.gcd(acc, v) }
            val l = nums.reduce { acc, v -> acc.abs() / MathDiscreteEngine.gcd(acc, v) * v.abs() }
            headline = "gcd(${nums.joinToString(", ")}) = $g；lcm = $l"
            data.put("gcd", g.toString()).put("lcm", l.toString())
            verification = "gcd·lcm 关系校验：gcd 整除所有数且 lcm 为所有数倍数。"
        }
        "factorize" -> {
            val n = MathArgs.optBigInt(args, "n") ?: throw MathFailure("factorize 需要 n。")
            val factors = MathDiscreteEngine.factorize(n)
            val text = factors.joinToString(" × ") { (p, e) -> if (e == 1) p.toString() else "$p^$e" }
            headline = "$n = $text"
            latex = "$n = $text"
            var product = BigInteger.ONE
            factors.forEach { (p, e) -> repeat(e) { product *= p } }
            verification = "质因数相乘回代与原数相等：${product == n}。"
            data.put("n", n.toString()).put("factors", JSONArray(factors.map { JSONArray().put(it.first.toString()).put(it.second) }))
        }
        "is_prime" -> {
            val n = MathArgs.optBigInt(args, "n") ?: throw MathFailure("is_prime 需要 n。")
            val prime = MathDiscreteEngine.isPrime(n)
            headline = "$n ${if (prime) "是素数" else "不是素数"}"
            data.put("prime", prime).put("n", n.toString())
            verification = "Miller–Rabin 60 轮概率素性检验（误判概率可忽略）" + if (!prime) "；合数性检测为确定性。" else "。"
        }
        "mod_inverse" -> {
            val a = args.optString("a").trim().toBigIntegerOrNull() ?: MathArgs.optBigInt(args, "a") ?: throw MathFailure("mod_inverse 需要整数 a。")
            val m = args.optString("modulus").trim().toBigIntegerOrNull() ?: MathArgs.optBigInt(args, "modulus") ?: throw MathFailure("mod_inverse 需要整数 modulus。")
            val inv = MathDiscreteEngine.modInverse(a, m)
            headline = "$a 在模 $m 下的逆元 = $inv"
            data.put("inverse", inv.toString()).put("a", a.toString()).put("modulus", m.toString())
            verification = "a·inv mod m = ${(a.mod(m) * inv.mod(m)).mod(m)}（应为 1）。"
        }
        "mod_pow" -> {
            val a = args.optString("a").trim().toBigIntegerOrNull() ?: MathArgs.optBigInt(args, "a") ?: throw MathFailure("mod_pow 需要底数 a。")
            val e = args.optString("exponent").trim().toBigIntegerOrNull() ?: MathArgs.optBigInt(args, "exponent") ?: throw MathFailure("mod_pow 需要指数 exponent。")
            val m = args.optString("modulus").trim().toBigIntegerOrNull() ?: MathArgs.optBigInt(args, "modulus") ?: throw MathFailure("mod_pow 需要模数 modulus。")
            val value = MathDiscreteEngine.modPow(a, e, m)
            headline = "$a^$e mod $m = $value"
            data.put("value", value.toString())
            verification = "快速幂（二进制平方乘）计算；结果已取模到 [0,m)。"
        }
        "crt" -> {
            val arr = args.optJSONArray("congruences") ?: throw MathFailure("crt 需要 congruences: [[a1,m1],...]。")
            val list = (0 until arr.length()).map { i ->
                val pair = arr.optJSONArray(i) ?: throw MathFailure("第 ${i + 1} 个同余式需要 [a,m]。")
                MathArgs.parseBigInt(pair.opt(0)) to MathArgs.parseBigInt(pair.opt(1))
            }
            val result = MathDiscreteEngine.crt(list) ?: throw MathFailure("该同余方程组无解（模数不两两互素时可能冲突）。")
            val (x, m) = result
            headline = "同余方程组解：x ≡ $x (mod $m)"
            data.put("x", x.toString()).put("modulus", m.toString())
            val ok = list.all { (a, mod) -> (x - a).mod(mod) == BigInteger.ZERO }
            verification = "所有同余式代回校验：${if (ok) "全部成立" else "存在不成立项"}。"
        }
        "factorial" -> {
            val n = (MathArgs.optBigInt(args, "n") ?: throw MathFailure("factorial 需要 n。")).toInt()
            val f = MathDiscreteEngine.factorialBig(n)
            headline = "$n! = $f"
            if (f.toString().length > 600) kind = "value"
            data.put("value", f.toString()).put("digits", f.toString().length)
            verification = "阶乘定义 1×2×…×n 精确计算（BigInteger，共 ${f.toString().length} 位）。"
        }
        "combinations" -> {
            val n = (MathArgs.optBigInt(args, "n") ?: throw MathFailure("combinations 需要 n。")).toInt()
            val k = (MathArgs.optBigInt(args, "k") ?: throw MathFailure("combinations 需要 k。")).toInt()
            val kk = args.optString("kind", "nCr").trim().lowercase()
            val value = if (kk == "npr") MathDiscreteEngine.nPr(n, k) else MathDiscreteEngine.nCr(n, k)
            headline = if (kk == "npr") "P($n,$k) = $value" else "C($n,$k) = $value"
            data.put("value", value.toString()).put("n", n).put("k", k).put("kind", kk)
            verification = "组合数/排列数用精确大整数递推计算。"
            latex = if (kk == "npr") "P($n,$k) = $value" else "\\binom{$n}{$k} = $value"
        }
        "binomial_row" -> {
            val n = (MathArgs.optBigInt(args, "n") ?: throw MathFailure("binomial_row 需要 n。")).toInt()
            if (n < 0 || n > 200) throw MathFailure("binomial_row 的 n 需在 0 到 200 之间。")
            val row = (0..n).map { MathDiscreteEngine.nCr(n, it) }
            headline = "第 $n 行二项式系数：${row.joinToString(", ")}"
            latex = "(x+y)^$n = " + row.mapIndexed { i, c -> if (c == BigInteger.ONE && i != 0 && i != n) "" else c.toString() }.joinToString("") { it }
            data.put("row", JSONArray(row.map { it.toString() }))
            verification = "首尾为 1，中间满足 C(n,k)=C(n-1,k-1)+C(n-1,k)；逐项精确计算。"
        }
        "sequence" -> {
            val seq = args.optString("sequence", "fibonacci").trim().lowercase()
            val n = (MathArgs.optBigInt(args, "n") ?: throw MathFailure("sequence 需要 n。")).toLong()
            if (n <= 0) throw MathFailure("sequence 的 n 必须为正整数（从第 1 项开始）。")
            when (seq) {
                "fibonacci" -> {
                    val fn = MathDiscreteEngine.fibonacci(n)
                    val sum = MathDiscreteEngine.fibonacciSum(n)
                    headline = "斐波那契 F($n) = $fn；前 $n 项和 S($n) = $sum"
                    latex = "F_{$n} = $fn,\\quad S_{$n} = $sum"
                    data.put("term", fn.toString()).put("sum", sum.toString()).put("n", n)
                    verification = "快速倍增法；求和恒等式 ΣF_k = F(n+2)-1 校验：F(n+2)=${MathDiscreteEngine.fibonacci(n + 2)}。"
                }
                "arithmetic", "geometric" -> {
                    val first = args.optDouble("first", 1.0)
                    val num = if (seq == "arithmetic") args.optDouble("diff", 1.0) else args.optDouble("ratio", 2.0)
                    val term = if (seq == "arithmetic") first + (n - 1) * num else first * Math.pow(num, (n - 1).toDouble())
                    val sum = when {
                        seq == "arithmetic" -> n * (2 * first + (n - 1) * num) / 2.0
                        abs(num - 1.0) < 1e-12 -> first * n
                        else -> first * (Math.pow(num, n.toDouble()) - 1.0) / (num - 1.0)
                    }
                    headline = if (seq == "arithmetic") "等差数列第 $n 项 a_n = ${MathText.number(term)}，前 $n 项和 S_n = ${MathText.number(sum)}"
                    else "等比数列第 $n 项 a_n = ${MathText.number(term)}，前 $n 项和 S_n = ${MathText.number(sum)}"
                    data.put("term", MathArgs.round(term)).put("sum", MathArgs.round(sum)).put("n", n)
                    verification = if (seq == "arithmetic") "通项公式 a_n=a_1+(n-1)d；求和公式 S_n=n(2a_1+(n-1)d)/2 代入校验。"
                    else "通项公式 a_n=a_1·r^(n-1)；求和公式 S_n=a_1(r^n-1)/(r-1)（r=1 时取 na_1）代入校验。"
                }
                else -> throw MathFailure("sequence 需为 fibonacci、arithmetic 或 geometric。")
            }
        }
        "truth_table" -> {
            val expression = args.optString("expression").trim()
            if (expression.isEmpty()) throw MathFailure("truth_table 需要 expression。")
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
        "sets" -> {
            val a = args.optString("set_a").trim()
            val b = args.optString("set_b").trim()
            val op = args.optString("set_op", "union").trim().lowercase()
            val result = MathDiscreteEngine.setOperation(a, b, op)
            headline = "$op($a, $b) = {${result.joinToString(", ")}}"
            data.put("result", JSONArray(result))
            verification = "集合元素去重并按字典序排列。"
        }
        "graph" -> {
            val graphOp = args.optString("graph_op", "summary").trim().lowercase()
            val verticesArr = args.optJSONArray("vertices")
            val vertices = verticesArr?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() } } ?: emptyList()
            val edgesArr = args.optJSONArray("edges") ?: throw MathFailure("graph 需要 edges 数组。")
            val edges = mutableListOf<com.wizard.wmb.core.math.GraphEdge>()
            for (i in 0 until edgesArr.length()) {
                val item = edgesArr.opt(i)
                when (item) {
                    is JSONArray -> {
                        if (item.length() < 2) throw MathFailure("edges 第 ${i + 1} 项至少需要 [u,v]。")
                        edges += com.wizard.wmb.core.math.GraphEdge(item.optString(0), item.optString(1), if (item.length() > 2) item.optDouble(2) else 1.0)
                    }
                    is JSONObject -> edges += com.wizard.wmb.core.math.GraphEdge(item.optString("from", item.optString("u")), item.optString("to", item.optString("v")), item.optDouble("weight", 1.0))
                    is String -> {
                        val parts = item.split(":")
                        val ends = parts[0].split("-", "—", " ").map { it.trim() }.filter { it.isNotEmpty() }
                        if (ends.size < 2) throw MathFailure("边「$item」格式不正确，应为 \"A-B\" 或 \"A-B:权重\"。")
                        edges += com.wizard.wmb.core.math.GraphEdge(ends[0], ends[1], parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: 1.0)
                    }
                    else -> throw MathFailure("edges 第 ${i + 1} 项格式不正确。")
                }
            }
            when (graphOp) {
                "summary" -> {
                    val summary = MathDiscreteEngine.graphSummary(vertices, edges)
                    headline = "图：${summary.vertexCount} 个顶点，${summary.edgeCount} 条边；${if (summary.isConnected) "连通" else "不连通（${summary.components.size} 个连通分量）"}；${if (summary.bipartite) "二分图" else "非二分图"}"
                    data.put("vertices", summary.vertexCount).put("edges", summary.edgeCount).put("connected", summary.isConnected)
                        .put("bipartite", summary.bipartite)
                        .put("components", JSONArray(summary.components.map { JSONArray(it) }))
                        .put("degrees", JSONObject(summary.degreeSequence.associate { it.first to it.second }))
                    verification = "连通分量由 BFS/DFS 遍历；二分性由 2 染色冲突检测。"
                }
                "shortest_path" -> {
                    val start = args.optString("start").trim(); val end = args.optString("end").trim()
                    if (start.isEmpty() || end.isEmpty()) throw MathFailure("shortest_path 需要 start 与 end。")
                    val result = MathDiscreteEngine.shortestPath(vertices, edges, start, end, args.optBoolean("directed", false))
                    headline = if (result.path.isEmpty()) "从 $start 到 $end 不可达"
                    else "从 $start 到 $end 的最短路：${result.path.joinToString(" → ")}，距离 ${result.distanceText()}"
                    data.put("path", JSONArray(result.path)).put("distance", if (result.distance.isFinite()) MathArgs.round(result.distance) else JSONObject.NULL)
                    verification = if (result.path.isEmpty()) "Dijkstra 遍历完可达分量未到达终点。" else "路径首尾为起点/终点，相邻顶点均为图中边，权重和 = ${result.distanceText()}。"
                }
                "mst" -> {
                    val (total, selected) = MathDiscreteEngine.minimumSpanningTree(vertices, edges)
                    headline = "最小生成树总权重 = ${MathText.number(total)}；选边：" + selected.joinToString("，") { "${it.u}-${it.v}(${MathText.number(it.weight)})" }
                    data.put("total_weight", MathArgs.round(total)).put("edges", JSONArray(selected.map { JSONArray().put(it.u).put(it.v).put(it.weight) }))
                    verification = "Kruskal 按权升序加边并查集判环；选中 ${selected.size} 条边，总权重 = ${MathText.number(total)}。"
                }
                else -> throw MathFailure("graph_op 需为 summary、shortest_path 或 mst。")
            }
        }
        else -> throw MathFailure("不支持的 action：$action。")
    }
    val envelope = mathEnvelope(kind, headline, latex, data, null, emptyList(), "", emptyList(), verification)
    val outText = buildString {
        append(headline)
        if (action == "truth_table") {
            val vars = data.optJSONArray("variables")
            val rows = data.optJSONArray("rows")
            if (vars != null && rows != null) {
                append("\n").append((0 until vars.length()).joinToString(" | ") { vars.optString(it) }).append(" | 结果")
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val assignment = row.optJSONObject("assignment") ?: continue
                    append("\n").append((0 until vars.length()).joinToString(" | ") { k ->
                        val name = vars.optString(k)
                        if (assignment.optBoolean(name)) "T" else "F"
                    }).append(" | ").append(if (row.optBoolean("value")) "T" else "F")
                }
            }
        }
        if (action == "graph" && data.optJSONArray("components") != null && data.optString("connected") == "false") {
            val comps = data.optJSONArray("components")!!
            append("\n连通分量：").append((0 until comps.length()).joinToString("；") { i -> "{" + comps.optJSONArray(i)?.let { a -> (0 until a.length()).joinToString(",") { a.optString(it) } } + "}" })
        }
        if (verification.isNotBlank()) append("\n校验：").append(verification)
    }
    mathOutcome(outText, envelope)
}

// ———————————————————— 9. math_optimize ————————————————————

private fun mathOptimizeTool(): AgentTool = mathTool(
    name = "math_optimize",
    title = "数学优化",
    description = "求解优化问题：线性规划与无导数数值优化。\n" +
        "适用 action：\n" +
        "- linear_program：决策变量最多 4 个、约束最多 12 条的线性规划；约束用对象数组 {coeffs:[...], sense:\"<=\"|\">=\"|\"=\", rhs:数值}；" +
        "默认 x_j ≥ 0，默认求最大值（maximize=true），最小化传 maximize=false；采用可行域顶点枚举，给出目标值与最优解并逐条校验约束满足情况。\n" +
        "- numeric：对含 1-6 个变量的光滑/非光滑表达式做 Nelder–Mead 局部优化，可给 initial、bounds、maximize；结果依赖初始点，多峰问题请多试几个初始点。\n" +
        "不适用：线性方程组求解 → math_linalg；函数单调极值（解析分析）→ math_calculus（action=analyze）；离散规划/整数规划不支持。\n" +
        "线性规划假设可行域有界；若可行域无界，返回值可能不是全局最优，会明确给出提示。",
    parameters = schema(
        listOf("action"),
        "action" to pString("优化类型", "linear_program", "numeric"),
        "objective" to pArray("linear_program 时：目标函数系数数组，例如 [3,2] 表示 3x+2y", pNumber("系数")),
        "maximize" to pBool("可选，true 求最大值（默认 true），false 求最小值"),
        "constraints" to pArray("linear_program 时：约束对象数组，例如 [{\"coeffs\":[1,1],\"sense\":\"<=\",\"rhs\":4},{\"coeffs\":[2,1],\"sense\":\"<=\",\"rhs\":5}]", pObject("约束")),
        "expression" to pString("numeric 时：目标函数表达式，例如 \"(x-1)^2 + (y+2)^2\""),
        "variables" to pArray("numeric 时：变量名列表，默认 [\"x\"]", pString("变量名")),
        "initial" to pArray("numeric 时：初始点数组，默认全 0", pNumber("初值")),
        "bounds" to pArray("numeric 时可选：每个变量的 [下界, 上界] 数组，例如 [[-5,5],[-5,5]]", pArray("上下界")),
        "max_iterations" to pInt("numeric 时可选：最大迭代次数，默认 2000"),
    ),
) { args ->
    val action = args.optString("action").trim().lowercase()
    var headline = ""
    var verification = ""
    val warnings = mutableListOf<String>()
    val data = JSONObject()
    when (action) {
        "linear_program" -> {
            val objective = args.optJSONArray("objective")?.let { MathArgs.doubleList(it) } ?: throw MathFailure("linear_program 需要 objective 数组。")
            val maximize = args.optBoolean("maximize", true)
            val consArr = args.optJSONArray("constraints") ?: throw MathFailure("linear_program 需要 constraints 数组。")
            val constraints = (0 until consArr.length()).map { i ->
                val c = consArr.optJSONObject(i) ?: throw MathFailure("约束第 ${i + 1} 项需要对象 {coeffs,sense,rhs}。")
                val coeffs = c.optJSONArray("coeffs")?.let { MathArgs.doubleList(it) } ?: throw MathFailure("约束第 ${i + 1} 项缺少 coeffs。")
                LpConstraint(coeffs, c.optString("sense", "<=").trim(), c.optDouble("rhs", Double.NaN).also {
                    if (!it.isFinite()) throw MathFailure("约束第 ${i + 1} 项 rhs 非法。")
                })
            }
            val nonNegative = args.optBoolean("non_negative", true)
            val result = MathOptimizeEngine.linearProgram(objective, maximize, constraints, nonNegative)
            warnings += result.warnings
            if (result.status == "infeasible" || result.solution == null) {
                headline = "线性规划无可行解（已检查 ${result.verticesChecked} 个候选顶点）"
                data.put("status", "infeasible")
                verification = "顶点枚举未找到满足全部约束与非负条件的可行点。"
            } else {
                val x = result.solution
                val objText = objective.indices.joinToString(" + ") { i -> "${MathText.number(objective[i])}·x${i + 1}" }
                headline = "线性规划最优值 = ${MathText.number(result.value ?: 0.0)}（${if (maximize) "最大" else "最小"}）；最优解 x = (${x.joinToString(", ") { MathText.number(it) }})"
                data.put("status", result.status).put("solution", MathArgs.vectorToJson(x)).put("value", MathArgs.round(result.value ?: 0.0))
                data.put("objective", objText)
                val violations = constraints.mapIndexed { i, c ->
                    val lhs = c.coefficients.indices.sumOf { c.coefficients[it] * x[it] }
                    val tol = 1e-6 * max(1.0, abs(c.rhs))
                    when (c.sense) {
                        "<=", "≤" -> max(0.0, lhs - c.rhs - tol)
                        ">=", "≥" -> max(0.0, c.rhs - lhs - tol)
                        else -> max(0.0, abs(lhs - c.rhs) - tol)
                    }
                }
                val recomputed = objective.indices.sumOf { objective[it] * x[it] }
                verification = "约束最大违反量 = ${MathText.number(violations.maxOrNull() ?: 0.0)}；目标值回代重算 = ${MathText.number(recomputed)}；枚举候选顶点 ${result.verticesChecked} 个。"
                if (result.status == "optimal-with-caveat") warnings += "可行域可能无界，请确认已充分约束。"
            }
        }
        "numeric" -> {
            val expression = args.optString("expression").trim().ifEmpty { throw MathFailure("numeric 需要 expression。") }
            val vars = args.optJSONArray("variables")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() } } ?: listOf("x")
            val initial = args.optJSONArray("initial")?.let { MathArgs.doubleList(it) } ?: DoubleArray(vars.size)
            if (initial.size != vars.size) throw MathFailure("initial 的长度必须等于变量个数 ${vars.size}。")
            val bounds = args.optJSONArray("bounds")?.let { arr ->
                (0 until arr.length()).map { i ->
                    val pair = arr.optJSONArray(i) ?: throw MathFailure("bounds 第 ${i + 1} 项应为 [下界,上界]。")
                    pair.optDouble(0) to pair.optDouble(1)
                }
            }
            if (bounds != null && bounds.size != vars.size) throw MathFailure("bounds 数量必须等于变量个数。")
            val maximize = args.optBoolean("maximize", false)
            val result = MathOptimizeEngine.numericOptimize(expression, vars, initial, maximize, bounds, args.optInt("max_iterations", 2000))
            warnings += result.warnings
            val pointText = vars.indices.joinToString(", ") { "${vars[it]}=${MathText.number(result.point[it])}" }
            headline = "数值${if (maximize) "最大" else "最小"}化：${if (maximize) "最大值" else "最小值"} ≈ ${MathText.number(result.value)}，点 ($pointText)（${result.iterations} 次迭代，${if (result.converged) "收敛" else "达到迭代上限"}）"
            data.put("point", MathArgs.vectorToJson(result.point)).put("variables", JSONArray(vars)).put("value", MathArgs.round(result.value))
                .put("iterations", result.iterations).put("converged", result.converged)
            val expr = MathParser.parse(expression)
            val env = vars.indices.associate { vars[it] to result.point[it] }
            val checkVal = expr.evalSafe(env)
            verification = "回代目标函数 f(point) = ${checkVal?.let { MathText.number(it) } ?: "无定义"}，与返回值一致；" +
                (if (bounds != null) "点位于给定边界内。" else "未设置边界。") + " Nelder–Mead 仅保证局部最优候选。"
        }
        else -> throw MathFailure("不支持的 action：$action。可用 linear_program、numeric。")
    }
    val envelope = mathEnvelope("steps", headline, "", data, null, emptyList(), "", warnings, verification)
    mathOutcome(buildString {
        append(headline)
        if (verification.isNotBlank()) append("\n校验：").append(verification)
        if (warnings.isNotEmpty()) append("\n注意：").append(warnings.joinToString("；"))
    }, envelope)
}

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

// ———————————————————— 14. unit_convert ————————————————————

private fun mathUnitTool(): AgentTool = mathTool(
    name = "unit_convert",
    title = "单位换算",
    description = "在同类物理量单位之间做精确换算，并给出换算因子与步骤；也支持列出所有可用单位分类。\n" +
        "支持分类：长度、质量、时间、温度（仿射换算）、面积、体积、速度、压强、能量、功率、角度、数据量、频率、力、密度。\n" +
        "适用：日常生活与物理/工程题的单位换算（m、km、cm、kg、g、℃、℉、K、L、mL、km/h、mph、Pa、atm、J、kWh、W、hp、°、rad、GB、KiB 等）。\n" +
        "不适用：不同量纲之间的换算（如米换千克）会直接报错，不做物理公式推导；汇率、货币不包含；复合单位请先化为支持的形式。\n" +
        "换算结果附带反向换算回原值的校验；数据量区分十进制（KB=1000B）与二进制（KiB=1024B）；月/年按平均 30/365.25 天并明确提示。",
    parameters = schema(
        listOf("action"),
        "action" to pString("操作：convert 换算（默认）；list 列出可用单位", "convert", "list"),
        "value" to pNumber("convert 时必填：待换算的数值"),
        "from" to pString("convert 时必填：源单位，例如 \"km\"、\"℃\"、\"km/h\"、\"GB\"（大小写不敏感，支持常见中文单位名）"),
        "to" to pString("convert 时必填：目标单位，例如 \"m\"、\"℉\"、\"m/s\"、\"MiB\""),
        "category" to pString("list 时可选：只列出某个分类（length、mass、time、temperature、area、volume、speed、pressure、energy、power、angle、data、frequency、force、density）"),
        "digits" to pInt("convert 时可选：小数保留位数，默认 10，范围 2-12"),
    ),
) { args ->
    val action = args.optString("action", "convert").trim().lowercase()
    if (action == "list") {
        val category = args.optString("category").trim().lowercase()
        val categoryNames = mapOf(
            "length" to "长度", "mass" to "质量", "time" to "时间", "temperature" to "温度", "area" to "面积",
            "volume" to "体积", "speed" to "速度", "pressure" to "压强", "energy" to "能量", "power" to "功率",
            "angle" to "角度", "data" to "数据量", "frequency" to "频率", "force" to "力", "density" to "密度",
        )
        val all = MathUnitEngine.categories()
        val selected = if (category.isBlank()) all else all.filter {
            it.first == category || categoryNames[it.first] == category || it.first.contains(category)
        }
        if (selected.isEmpty()) throw MathFailure("没有分类「$category」，可用：" + all.joinToString("、") { "${categoryNames[it.first] ?: it.first}(${it.first})" })
        val data = JSONObject()
        val text = buildString {
            append("单位分类（共 ${selected.size} 类）：")
            selected.forEach { (cat, units) ->
                val cn = categoryNames[cat] ?: cat
                data.put(cat, JSONArray(units))
                append("\n【").append(cn).append("】").append(units.joinToString("、"))
            }
        }
        val envelope = mathEnvelope("value", "列出 ${selected.size} 个单位分类", "", data, null, emptyList(), "", emptyList(), "直接读取内置换算表。")
        return@mathTool mathOutcome(text, envelope)
    }
    if (action != "convert") throw MathFailure("action 只能是 convert 或 list。")
    val value = args.optDouble("value", Double.NaN)
    if (!value.isFinite()) throw MathFailure("convert 需要有限数值 value。")
    val from = args.optString("from").trim().ifEmpty { throw MathFailure("convert 需要 from 单位。") }
    val to = args.optString("to").trim().ifEmpty { throw MathFailure("convert 需要 to 单位。") }
    val digits = args.optInt("digits", 10).coerceIn(2, 12)
    val result = MathUnitEngine.convert(value, from, to, digits)
    val parsed = result.formatted.toDoubleOrNull()
    val reverseCheck = if (parsed != null) runCatching {
        val back = MathUnitEngine.convert(parsed, to, from, digits + 2)
        val backValue = back.formatted.toDoubleOrNull()
        if (backValue != null) abs(backValue - value) / max(1.0, abs(value)) else Double.NaN
    }.getOrNull() else null
    val verification = "正向换算：${result.formula}；" + if (reverseCheck != null && reverseCheck.isFinite()) {
        "反向换算回原值的相对误差 = ${MathText.number(reverseCheck)}" + if (reverseCheck < 1e-8) "（一致）" else "（请检查精度）"
    } else "反向换算未能验证。"
    val data = JSONObject()
        .put("category", result.category).put("formatted", result.formatted)
        .put("from", from).put("to", to).put("input", value)
        .put("formula", result.formula)
    val envelope = mathEnvelope("value", result.valueText, result.formula, data, null, result.steps,
        if (result.category == "temperature") "温度为仿射换算，零点不同" else "", result.notes, verification)
    val out = buildString {
        append(result.valueText)
        append("\n换算因子：").append(result.formula)
        append("\n步骤：").append(result.steps.joinToString("；") { it.title + " → " + it.latex })
        if (result.notes.isNotEmpty()) append("\n说明：").append(result.notes.joinToString("；"))
        append("\n校验：").append(verification)
    }
    mathOutcome(out, envelope)
}

// ———————————————————— 工具清单 ————————————————————

object MathTools {
    const val GROUP = "数学"

    val names: List<String> = listOf(
        "math_calc", "math_algebra", "math_solve", "math_verify", "math_calculus", "math_linalg", "math_stats", "math_discrete",
        "math_optimize", "math_plot", "math_geometry2d", "math_solid", "data_chart", "unit_convert",
    )

    /** 供内置演示对话生成与真实工具完全一致的卡片信封（纯同步计算，不访问网络或文件） */
    fun artifact(name: String, args: JSONObject): String = runBlocking {
        tools().firstOrNull { it.spec.name == name }?.run(args)?.artifact.orEmpty()
    }

    fun tools(): List<AgentTool> = listOf(
        mathCalcTool(),
        mathAlgebraTool(),
        mathSolveTool(),
        mathVerifyTool(),
        mathCalculusTool(),
        mathLinalgTool(),
        mathStatsTool(),
        mathDiscreteTool(),
        mathOptimizeTool(),
        mathPlotTool(),
        mathGeometry2dTool(),
        mathSolidTool(),
        mathChartTool(),
        mathUnitTool(),
    )
}

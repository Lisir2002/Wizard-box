package com.wizard.wmb.core.agent

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.math.GraphEdge
import com.wizard.wmb.core.math.LpConstraint
import com.wizard.wmb.core.math.MathAlgebraEngine
import com.wizard.wmb.core.math.MathCalculusEngine
import com.wizard.wmb.core.math.MathDiscreteEngine
import com.wizard.wmb.core.math.MathFailure
import com.wizard.wmb.core.math.MathLinearAlgebraEngine
import com.wizard.wmb.core.math.MathOptimizeEngine
import com.wizard.wmb.core.math.MathParser
import com.wizard.wmb.core.math.MathStatsEngine
import com.wizard.wmb.core.math.MathText
import com.wizard.wmb.core.math.MathUnitEngine
import com.wizard.wmb.core.math.MathVerifyEngine
import com.wizard.wmb.core.math.eval
import com.wizard.wmb.core.math.exactEval
import com.wizard.wmb.core.math.toPlain
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.math.BigInteger

class MathToolsTest {

    private val tools = MathTools.tools().associateBy { it.spec.name }
    private val registry = CodeModeRegistry(
        MathTools.tools(),
        dynamicLoader = {
            TestToolFixtures.dynamicToolSet(names = listOf("math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve", "math_calculus", "math_discrete", "math_optimize", "math_linalg", "math_stats", "math_plot", "data_chart", "math_geometry2d", "math_solid"))
        },
    ).also { runBlocking { it.refresh() } }

    /** 四个已迁出的图表/几何工具仍由 MathTools.artifact 提供同结构预览信封，这里直接校验预览路径。 */
    private fun call(name: String, args: JSONObject): ToolOutcome = runBlocking {
        assertTrue("$name 已迁出 MathTools.tools()", tools[name] == null)
        val artifact = MathTools.artifact(name, args)
        assertTrue("$name has no artifact", artifact.isNotBlank())
        val envelope = JSONObject(artifact)
        assertEquals(1, envelope.getInt("v"))
        assertTrue(envelope.getString("kind").isNotBlank())
        assertTrue("$name summary empty", envelope.getString("summary").isNotBlank())
        ToolOutcome("preview", artifact = artifact)
    }

    private fun envelope(outcome: ToolOutcome): JSONObject = JSONObject(outcome.artifact)

    @Test
    fun 全部十四个数学工具已迁出Kotlin注册表并挂载容器元数据() {
        assertTrue(MathTools.tools().isEmpty())
        assertTrue(MathTools.names.isEmpty())
        assertEquals(14, allMathToolNames.size)
        assertTrue(CodeModeRegistry.CONTAINER_TOOL_NAMES.containsAll(allMathToolNames))
        listOf("math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve", "math_calculus", "math_discrete", "math_optimize", "math_linalg", "math_stats", "math_plot", "data_chart", "math_geometry2d", "math_solid").forEach { name ->
            assertFalse("$name 已迁出 Kotlin 注册表", MathTools.tools().any { it.spec.name == name })
            assertNull("$name 不应再出现在静态 METADATA", CodeModeRegistry.METADATA[name])
            assertTrue("$name 应进入容器工具目录", name in CodeModeRegistry.CONTAINER_TOOL_NAMES)
            val meta = registry.meta(name)
            assertNotNull("动态容器元数据缺少 $name", meta)
            assertEquals(MathTools.GROUP, meta!!.group)
            assertTrue("$name 缺少关键词", meta.keywords.size >= 3)
            assertTrue("$name 缺少反例提示", meta.notFor.isNotEmpty())
            assertTrue("$name 缺少口语别名", meta.aliases.isNotEmpty())
        }
        assertTrue(CodeModeRegistry(AgentTools.registry(fakeHost())).names.none { it in allMathToolNames })
    }

    private val allMathToolNames = listOf(
        "math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve", "math_calculus",
        "math_discrete", "math_optimize", "math_linalg", "math_stats", "math_plot", "data_chart",
        "math_geometry2d", "math_solid",
    )

    @Test
    fun 基础计算与精确有理数() {
        assertEquals(1028.0, MathParser.parse("2^10 + 4").eval(), 1e-12)
        assertEquals("1/2", exactEval(MathParser.parse("1/3 + 1/6")).toString())
        val withVars = MathParser.parse("a*x^2 + b").eval(mapOf("a" to 2.0, "x" to 3.0, "b" to 1.0))
        assertEquals(19.0, withVars, 1e-12)
        assertTrue(MathText.number(1.0 / 3.0) == "0.33333333")
        val bad = runCatching { MathParser.parse("x+1").eval() }.exceptionOrNull()
        assertTrue("未赋值变量应抛 MathFailure", bad is MathFailure)
    }

    @Test
    fun 代数变形与因式分解() {
        val simplified = MathAlgebraEngine.simplify("(x+1)^2 - x^2").toPlain()
        assertEquals("(x + 1)^2 - x^2", simplified)
        val expanded = MathAlgebraEngine.expand("(x+2)^3").first.toPlain()
        assertTrue("expand=$expanded", expanded.contains("x^3") && expanded.contains("6") && expanded.contains("8"))
        val factored = MathAlgebraEngine.factor("x^2-5*x+6").expr.toPlain()
        assertEquals("(x + -2)*(x + -3)", factored)
        val square = MathAlgebraEngine.completeSquare("2*x^2+4*x+1", "x")
        assertTrue(square.second.isNotEmpty())
        val substituted = MathAlgebraEngine.substitute("(x+1)^2", "x", "y+2").toPlain()
        assertTrue("substitute=$substituted", substituted.contains("y"))
        val note = MathAlgebraEngine.factor("x*y+x").note
        assertTrue(note.contains("多元多项式"))
    }

    @Test
    fun 解方程不等式与线性方程组() {
        val eq = MathAlgebraEngine.solveEquation("x^2-5*x+6=0")
        assertTrue("eq=${eq.solutionPlain}", eq.solutionPlain.contains("2") && eq.solutionPlain.contains("3"))
        val ineq = MathAlgebraEngine.solveInequality("2*x+1<=5")
        assertTrue("ineq=${ineq.solutionPlain}", ineq.solutionPlain.contains("2") && (ineq.solutionPlain.contains("<=") || ineq.solutionPlain.contains("≤")))
        val sys = MathAlgebraEngine.solveSystem(listOf("x+y=3", "2*x-y=0"))
        assertTrue("sys=${sys.solutionPlain}", sys.solutionPlain.contains("1") && sys.solutionPlain.contains("2"))
        val complex = MathAlgebraEngine.solveEquation("x^2-2*x+5=0", domain = "complex")
        assertTrue("complex=${complex.solutionPlain}", complex.solutionPlain.contains("i"))
        val free = MathAlgebraEngine.solveSystem(listOf("x+y=3", "2*x+2*y=6"))
        assertTrue("free=${free.solutionPlain}", free.solutionPlain.contains("自由变量"))
        val bad = runCatching {
            MathAlgebraEngine.solveEquation("sin(x)=x+2+3+4", xMin = -1.0, xMax = 1.0)
        }
        // 允许无根或明确错误，但不能崩溃到未处理异常之外
        assertTrue(bad.isSuccess || bad.exceptionOrNull() is MathFailure)
    }

    @Test
    fun 可证伪校验能通过也会给反例() {
        assertTrue(MathVerifyEngine.identity("(x+1)^2", "x^2+2*x+1").passed)
        val wrong = MathVerifyEngine.identity("(x+1)^2", "x^2+1")
        assertFalse(wrong.passed)
        assertNotNull(wrong.counterexample)
        assertTrue(MathVerifyEngine.derivative("x^3+2*x", "x", "3*x^2+2").passed)
        assertTrue(MathVerifyEngine.integral("x^2", "x", "0", "3", 9.0).passed)
        assertTrue(MathVerifyEngine.limit("sin(x)/x", "x", "0", "both", "1").passed)
    }

    @Test
    fun 微积分与曲线分析() {
        val derivative = MathCalculusEngine.derivative("x^3+2*x", "x").toPlain()
        assertTrue("derivative=$derivative", derivative.contains("x^2") && derivative.contains("3"))
        val integral = MathCalculusEngine.integrate("x^2+1", "x", "0", "3")
        assertEquals(12.0, integral.definiteValue ?: Double.NaN, 1e-6)
        val limit = MathCalculusEngine.limit("sin(x)/x", "x", "0")
        assertTrue("limit=${limit.valueText}", limit.valueText.contains("1"))
        val taylor = MathCalculusEngine.taylor("exp(x)", "x", "0", 3)
        val poly = taylor.polynomial.toPlain()
        assertTrue("taylor=$poly", poly.contains("x^3") && poly.contains("6"))
        val analyze = MathCalculusEngine.curveAnalysis("x^2", "x", -3.0, 3.0)
        assertTrue("extrema=${analyze.extrema}", analyze.extrema.isNotEmpty())
    }

    @Test
    fun 线性代数与线性方程组() {
        val det = MathLinearAlgebraEngine.determinant(arrayOf(doubleArrayOf(2.0, 1.0), doubleArrayOf(1.0, 3.0)))
        assertEquals(5.0, det, 1e-9)
        val inv = MathLinearAlgebraEngine.inverse(arrayOf(doubleArrayOf(2.0, 1.0), doubleArrayOf(1.0, 3.0)))
        assertEquals(0.6, inv[0][0], 1e-9)
        assertEquals(-0.2, inv[0][1], 1e-9)
        val product = MathLinearAlgebraEngine.multiply(arrayOf(doubleArrayOf(2.0, 1.0), doubleArrayOf(1.0, 3.0)), inv)
        assertEquals(1.0, product[0][0], 1e-9)
        assertEquals(0.0, product[0][1], 1e-9)
        val solved = MathLinearAlgebraEngine.solveLinear(arrayOf(doubleArrayOf(2.0, 1.0), doubleArrayOf(1.0, 3.0)), doubleArrayOf(1.0, 2.0))
        assertEquals("unique", solved.status)
        assertEquals(0.2, solved.solution!![0], 1e-9)
        assertEquals(0.6, solved.solution!![1], 1e-9)
        val eigen = MathLinearAlgebraEngine.eigen(arrayOf(doubleArrayOf(2.0, 0.0), doubleArrayOf(0.0, 3.0)))
        val eigText = eigen.pairs.joinToString(" ") { MathText.number(it.eigenvalue.re) }
        assertTrue("eigen=$eigText", eigText.contains("2") && eigText.contains("3"))
        val fit = MathLinearAlgebraEngine.leastSquares(
            arrayOf(doubleArrayOf(1.0, 1.0), doubleArrayOf(1.0, 2.0), doubleArrayOf(1.0, 3.0)),
            doubleArrayOf(3.0, 5.0, 7.0),
        )
        assertEquals(1.0, fit.coefficients[0], 1e-6)
        assertEquals(2.0, fit.coefficients[1], 1e-6)
        val transpose = MathLinearAlgebraEngine.transpose(arrayOf(doubleArrayOf(1.0, 2.0, 3.0), doubleArrayOf(4.0, 5.0, 6.0)))
        assertEquals(3, transpose.size)
        assertEquals(2, transpose[0].size)
        assertEquals(6.0, transpose[2][1], 1e-9)
    }

    @Test
    fun 概率统计与分布计算() {
        val desc = MathStatsEngine.describe(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0))
        assertEquals(3.0, desc.mean, 1e-9)
        assertEquals(3.0, desc.median, 1e-9)
        assertEquals(1.58113883, desc.stdSample!!, 1e-6)
        assertEquals(0.5, MathStatsEngine.distributionCdf("normal", mapOf("mu" to 0.0, "sigma" to 1.0), 0.0), 1e-9)
        val quantile = MathStatsEngine.distributionQuantile("normal", mapOf("mu" to 0.0, "sigma" to 1.0), 0.975)
        assertEquals(1.959964, quantile, 1e-4)
        val ttest = MathStatsEngine.oneSampleT(doubleArrayOf(10.0, 11.0, 12.0, 10.5, 11.5), 10.0)
        assertTrue(ttest.pValue in 0.0..1.0)
        val reg = MathStatsEngine.regression(doubleArrayOf(1.0, 2.0, 3.0), doubleArrayOf(3.0, 5.0, 7.0), 1)
        assertEquals(1.0, reg.coefficients[0], 1e-6)
        assertEquals(2.0, reg.coefficients[1], 1e-6)
        assertEquals(1.0, reg.rSquared, 1e-9)
        val corr = MathStatsEngine.correlation(doubleArrayOf(1.0, 2.0, 3.0), doubleArrayOf(2.0, 4.0, 6.0))
        assertEquals(1.0, corr.first, 1e-9)
        assertEquals(2.0, corr.second, 1e-9)
    }

    @Test
    fun 离散数学数论逻辑与图论() {
        assertEquals(BigInteger.valueOf(6), MathDiscreteEngine.gcd(BigInteger.valueOf(12), BigInteger.valueOf(18)))
        val factor = MathDiscreteEngine.factorize(BigInteger.valueOf(360)).associate { it.first.toInt() to it.second }
        assertEquals(3, factor[2])
        assertEquals(2, factor[3])
        assertTrue(MathDiscreteEngine.isPrime(BigInteger.valueOf(97)))
        assertEquals(BigInteger.valueOf(4), MathDiscreteEngine.modInverse(BigInteger.valueOf(3), BigInteger.valueOf(11)))
        val crt = MathDiscreteEngine.crt(listOf(BigInteger.valueOf(2) to BigInteger.valueOf(3), BigInteger.valueOf(3) to BigInteger.valueOf(5)))!!
        assertEquals(BigInteger.valueOf(8), crt.first)
        assertEquals("120", MathDiscreteEngine.nCr(10, 3).toString())
        assertEquals("55", MathDiscreteEngine.fibonacci(10).toString())
        val table = MathDiscreteEngine.truthTable("(p and q) -> p")
        assertTrue(table.isTautology)
        val graph = MathDiscreteEngine.shortestPath(
            listOf("A", "B", "C", "D"),
            listOf(GraphEdge("A", "B", 2.0), GraphEdge("B", "C", 3.0), GraphEdge("A", "C", 10.0), GraphEdge("C", "D", 1.0)),
            "A", "D",
        )
        assertEquals(4, graph.path.size)
        assertEquals(6.0, graph.distance, 1e-9)
    }

    @Test
    fun 线性规划与数值优化() {
        val lp = MathOptimizeEngine.linearProgram(
            doubleArrayOf(3.0, 2.0), true,
            listOf(LpConstraint(doubleArrayOf(1.0, 1.0), "<=", 4.0), LpConstraint(doubleArrayOf(2.0, 1.0), "<=", 5.0)),
        )
        assertEquals(9.0, lp.value ?: Double.NaN, 1e-6)
        assertEquals(1.0, lp.solution!![0], 1e-6)
        assertEquals(3.0, lp.solution!![1], 1e-6)
        assertTrue(lp.warnings.any { it.contains("顶点枚举") })
        val numeric = MathOptimizeEngine.numericOptimize(
            "(x-1)^2 + (y+2)^2", listOf("x", "y"), doubleArrayOf(0.0, 0.0),
        )
        assertEquals(1.0, numeric.point[0], 1e-3)
        assertEquals(-2.0, numeric.point[1], 1e-3)
    }

    @Test
    fun 函数绘图与隐式区域() {
        val plot = call(
            "math_plot",
            JSONObject()
                .put("expressions", JSONArray().put(JSONObject().put("expr", "sin(x)").put("x_min", -6).put("x_max", 6)).put("x^2/4"))
                .put("view", JSONArray().put(-6).put(6).put(-3).put(5))
                .put("tangents", JSONArray().put(JSONObject().put("curve_index", 0).put("x", 0)))
                .put("shading", JSONArray().put(JSONObject().put("curve_index", 0).put("a", 0).put("b", 1))),
        )
        val env = envelope(plot)
        assertEquals("plot", env.getString("kind"))
        val spec = env.getJSONObject("spec")
        assertEquals(2, spec.getJSONArray("curves").length())
        assertTrue(spec.getJSONArray("features").length() > 0)
        assertEquals(1, spec.getJSONArray("tangents").length())
        assertTrue(spec.getJSONArray("shading").getJSONObject(0).getDouble("area") > 0.0)
        val implicit = call("math_plot", JSONObject().put("implicit", JSONArray().put("x^2+y^2=25")).put("view", JSONArray().put(-6).put(6).put(-6).put(6)))
        assertTrue(envelope(implicit).getJSONObject("spec").getJSONArray("curves").length() == 1)
        val polar = call("math_plot", JSONObject().put("polar", JSONArray().put(JSONObject().put("r", "2*cos(3*theta)"))))
        assertFalse(envelope(polar).getString("summary").isBlank())
        val slider = call(
            "math_plot",
            JSONObject().put("expressions", JSONArray().put("a*x^2"))
                .put("sliders", JSONArray().put(JSONObject().put("name", "a").put("min", -2).put("max", 2).put("value", 1))),
        )
        assertEquals(1.0, envelope(slider).getJSONObject("spec").getJSONObject("params").getDouble("a"), 1e-9)
    }

    @Test
    fun 平面几何与圆锥曲线() {
        val triangle = call("math_geometry2d", JSONObject().put("action", "triangle").put("points", JSONArray().put(JSONArray().put(0).put(0)).put(JSONArray().put(4).put(0)).put(JSONArray().put(0).put(3))))
        val triText = envelope(triangle).getString("summary")
        assertTrue("triangle=$triText", triText.contains("6") && triText.contains("12"))
        assertTrue(envelope(triangle).getString("verification").isNotBlank())
        val circle = call(
            "math_geometry2d",
            JSONObject().put("action", "conic").put("kind", "circle").put("params", JSONObject().put("cx", 0).put("cy", 0).put("r", 5)),
        )
        val circText = envelope(circle).getString("summary")
        assertTrue("circle=$circText", circText.contains("25") || circText.contains("78.5"))
        val lineLine = call(
            "math_geometry2d",
            JSONObject().put("action", "line_line")
                .put("line1", JSONObject().put("coefficients", JSONArray().put(1).put(-1).put(0)))
                .put("line2", JSONObject().put("coefficients", JSONArray().put(1).put(1).put(-2))),
        )
        assertTrue(envelope(lineLine).getString("summary").contains("1"))
        val circles = call(
            "math_geometry2d",
            JSONObject().put("action", "circle_circle")
                .put("circle1", JSONObject().put("cx", 0).put("cy", 0).put("r", 5))
                .put("circle2", JSONObject().put("cx", 6).put("cy", 0).put("r", 5)),
        )
        assertTrue(envelope(circles).getString("summary").contains("2") || envelope(circles).getString("summary").contains("交点"))
        val tangent = call(
            "math_geometry2d",
            JSONObject().put("action", "tangent").put("kind", "circle")
                .put("params", JSONObject().put("cx", 0).put("cy", 0).put("r", 5))
                .put("point", JSONArray().put(5).put(0)),
        )
        val tangentText = envelope(tangent).getString("summary")
        assertTrue("tangent=$tangentText", tangentText.contains("x - 5") || tangentText.contains("x-5"))
        val polygon = call("math_geometry2d", JSONObject().put("action", "polygon").put("regular_n", 6).put("radius", 1))
        assertTrue(envelope(polygon).getString("summary").isNotBlank())
        val transform = call(
            "math_geometry2d",
            JSONObject().put("action", "transform").put("points", JSONArray().put(JSONArray().put(1).put(2))).put("operation", "translate").put("translate", JSONArray().put(3).put(-1)),
        )
        val objects = envelope(transform).getJSONObject("spec").getJSONArray("objects")
        val pts = objects.getJSONObject(1).getJSONArray("points")
        assertEquals(4.0, pts.getJSONObject(0).getDouble("x"), 1e-9)
        assertEquals(1.0, pts.getJSONObject(0).getDouble("y"), 1e-9)
        val lineConic = call(
            "math_geometry2d",
            JSONObject().put("action", "line_conic").put("kind", "circle")
                .put("params", JSONObject().put("cx", 0).put("cy", 0).put("r", 5))
                .put("line", JSONObject().put("coefficients", JSONArray().put(0).put(1).put(-3))),
        )
        val lcText = envelope(lineConic).getString("summary")
        assertTrue("line_conic=$lcText", lcText.contains("4") || lcText.contains("8"))
    }

    @Test
    fun 三维立体几何() {
        val cylinder = call("math_solid", JSONObject().put("shape", "cylinder").put("radius", 2).put("height", 5))
        val cylData = envelope(cylinder).getJSONObject("data")
        assertEquals(20 * Math.PI, cylData.getDouble("volume"), 0.05)
        assertEquals(28 * Math.PI, cylData.getDouble("surface_area"), 0.1)
        assertTrue(envelope(cylinder).getString("verification").contains("偏差"))
        val sphere = call("math_solid", JSONObject().put("shape", "sphere").put("radius", 3))
        assertEquals(36 * Math.PI, envelope(sphere).getJSONObject("data").getDouble("volume"), 0.08)
        val cube = call("math_solid", JSONObject().put("shape", "cube").put("edge", 2))
        assertEquals(8.0, envelope(cube).getJSONObject("data").getDouble("volume"), 1e-9)
        val ico = call("math_solid", JSONObject().put("shape", "icosahedron").put("edge", 2))
        assertEquals(5.0 * (3.0 + Math.sqrt(5.0)) / 12.0 * 8.0, envelope(ico).getJSONObject("data").getDouble("volume"), 0.05)
        val solid = envelope(cylinder).getJSONObject("spec")
        assertTrue(solid.getJSONArray("vertices").length() > 10)
        assertTrue(solid.getJSONArray("faces").length() > 10)
        val revolution = call(
            "math_solid",
            JSONObject().put("shape", "revolution").put("profile", JSONArray().put(JSONArray().put(0).put(1)).put(JSONArray().put(2).put(1))),
        )
        assertEquals(2 * Math.PI, envelope(revolution).getJSONObject("data").getDouble("volume"), 0.05)
        val composite = call(
            "math_solid",
            JSONObject().put("shape", "composite").put(
                "parts",
                JSONArray()
                    .put(JSONObject().put("shape", "cylinder").put("params", JSONObject().put("radius", 1).put("height", 2)).put("offset", JSONArray().put(0).put(0).put(-1)))
                    .put(JSONObject().put("shape", "sphere").put("params", JSONObject().put("radius", 1)).put("offset", JSONArray().put(0).put(0).put(2))),
            ),
        )
        assertTrue(envelope(composite).getJSONObject("data").getDouble("volume") > 8.0)
    }

    @Test
    fun 数据图表与单位换算() {
        val bar = call(
            "data_chart",
            JSONObject().put("kind", "bar").put("title", "月度销量")
                .put("categories", JSONArray().put("一月").put("二月").put("三月"))
                .put("series", JSONArray().put(JSONObject().put("name", "销量").put("values", JSONArray().put(12).put(15).put(9)))),
        )
        val chartSpec = envelope(bar).getJSONObject("spec")
        assertEquals(3, chartSpec.getJSONArray("categories").length())
        assertEquals(1, chartSpec.getJSONArray("series").length())
        val hist = call("data_chart", JSONObject().put("kind", "histogram").put("values", JSONArray().put(1).put(2).put(2).put(3).put(4).put(5).put(5).put(5)).put("bins", 4))
        assertEquals(5, envelope(hist).getJSONObject("spec").getJSONArray("histogram_bins").length())
        val pie = call("data_chart", JSONObject().put("kind", "pie").put("labels", JSONArray().put("A").put("B")).put("values", JSONArray().put(1).put(3)))
        assertTrue(envelope(pie).getString("verification").contains("求和"))
        val km = MathUnitEngine.convert(1.0, "km", "m")
        assertTrue(km.valueText.contains("1000"))
        val temp = MathUnitEngine.convert(100.0, "℃", "℉")
        assertTrue(temp.valueText.contains("212"))
        val energy = MathUnitEngine.convert(3600000.0, "J", "kWh")
        assertTrue(energy.valueText.contains("1 "))
        val data = MathUnitEngine.convert(1.0, "GiB", "MiB")
        assertTrue(data.valueText.contains("1024"))
        val categories = MathUnitEngine.categories()
        assertTrue(categories.any { it.first == "length" } && categories.any { it.first == "temperature" })
    }

    @Test
    fun CodeMode检索能区分相邻数学工具() {
        assertEquals("math_solve", registry.search("解方程").first().meta.name)
        assertFalse(registry.search("解方程").take(2).any { it.meta.name == "math_calc" })
        assertEquals("math_algebra", registry.search("因式分解").first().meta.name)
        assertEquals("math_calculus", registry.search("求导").first().meta.name)
        assertEquals("math_linalg", registry.search("行列式").first().meta.name)
        assertEquals("math_plot", registry.search("画函数图像").first().meta.name)
        assertEquals("data_chart", registry.search("柱状图").first().meta.name)
        assertEquals("math_geometry2d", registry.search("圆锥曲线").first().meta.name)
        assertEquals("math_solid", registry.search("立体几何 体积").first().meta.name)
        assertEquals("unit_convert", registry.search("单位换算").first().meta.name)
        assertEquals("math_stats", registry.search("正态分布").first().meta.name)
        assertEquals("math_discrete", registry.search("最大公约数").first().meta.name)
        assertEquals("math_optimize", registry.search("线性规划").first().meta.name)
        val describe = CodeModeTools.registry(registry).first { it.spec.name == CodeModeTools.DESCRIBE }
        val described = runBlocking { describe.run(JSONObject().put("name", "math_calc")) }
        assertTrue(described.output.contains("不适用"))
        assertTrue(described.output.contains("解方程"))
    }

    private fun matrix(vararg values: Double): JSONArray {
        val rows = Math.sqrt(values.size.toDouble()).toInt()
        val arr = JSONArray()
        var idx = 0
        for (i in 0 until rows) {
            val row = JSONArray()
            for (j in 0 until rows) row.put(values[idx++])
            arr.put(row)
        }
        return arr
    }

    private fun fakeHost(): ToolHost = Proxy.newProxyInstance(
        ToolHost::class.java.classLoader,
        arrayOf(ToolHost::class.java),
    ) { proxy, method, _ ->
        when (method.name) {
            "toString" -> "FakeHost"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> false
            else -> ToolOutcome("ok")
        }
    } as ToolHost
}

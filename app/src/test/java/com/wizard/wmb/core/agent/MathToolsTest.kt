package com.wizard.wmb.core.agent

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class MathToolsTest {

    private val tools = MathTools.tools().associateBy { it.spec.name }
    private val registry = CodeModeRegistry(MathTools.tools())

    private fun call(name: String, args: JSONObject): ToolOutcome = runBlocking {
        val tool = tools[name] ?: error("missing tool $name")
        val outcome = tool.run(args)
        assertFalse("$name failed: ${outcome.output}", outcome.isError)
        assertTrue("$name has no artifact", outcome.artifact.isNotBlank())
        val envelope = JSONObject(outcome.artifact)
        assertEquals(1, envelope.getInt("v"))
        assertTrue(envelope.getString("kind").isNotBlank())
        assertTrue("$name summary empty", envelope.getString("summary").isNotBlank())
        outcome
    }

    private fun envelope(outcome: ToolOutcome): JSONObject = JSONObject(outcome.artifact)

    @Test
    fun 全部十四个数学工具已注册并挂载元数据() {
        assertEquals(14, MathTools.tools().size)
        assertEquals(14, MathTools.names.toSet().size)
        assertTrue(CodeModeRegistry(AgentTools.registry(fakeHost())).names.containsAll(MathTools.names))
        MathTools.names.forEach { name ->
            val meta = CodeModeRegistry.METADATA[name]
            assertNotNull("缺少 $name 的 Code Mode 元数据", meta)
            assertEquals(MathTools.GROUP, meta!!.group)
            assertTrue("$name 缺少关键词", meta.keywords.size >= 3)
            assertTrue("$name 缺少反例提示", meta.notFor.isNotEmpty())
            assertTrue("$name 缺少口语别名", meta.aliases.isNotEmpty())
        }
    }

    @Test
    fun 基础计算与精确有理数() {
        val out = call("math_calc", JSONObject().put("expression", "2^10 + 4"))
        assertTrue(out.output.contains("1028"))
        val exact = call("math_calc", JSONObject().put("expression", "1/3 + 1/6").put("exact", true))
        val env = envelope(exact)
        assertEquals("1/2", env.getJSONObject("data").getString("exact"))
        val withVars = call("math_calc", JSONObject().put("expression", "a*x^2 + b").put("variables", JSONObject().put("a", 2).put("x", 3).put("b", 1)))
        assertTrue(withVars.output.contains("19"))
        val bad = runBlocking { tools["math_calc"]!!.run(JSONObject().put("expression", "x+1")) }
        assertTrue(bad.isError)
        assertTrue(bad.artifact.isBlank())
    }

    @Test
    fun 代数变形与因式分解() {
        val simplify = call("math_algebra", JSONObject().put("action", "simplify").put("expression", "(x+1)^2 - x^2"))
        val simplified = envelope(simplify).getJSONObject("data").getString("result")
        assertTrue("simplify=$simplified", simplified.contains("2") && simplified.contains("x"))
        val expand = call("math_algebra", JSONObject().put("action", "expand").put("expression", "(x+2)^3"))
        val expanded = envelope(expand).getJSONObject("data").getString("result")
        assertTrue("expand=$expanded", expanded.contains("x^3") && expanded.contains("6") && expanded.contains("8"))
        val factor = call("math_algebra", JSONObject().put("action", "factor").put("expression", "x^2-5*x+6"))
        val factored = envelope(factor).getJSONObject("data").getString("result")
        assertTrue("factor=$factored", factored.contains("x - 2") || factored.contains("x-2"))
        assertTrue("factor=$factored", factored.contains("x - 3") || factored.contains("x-3"))
        val square = call("math_algebra", JSONObject().put("action", "complete_square").put("expression", "2*x^2+4*x+1"))
        assertTrue(envelope(square).getString("verification").isNotBlank())
    }

    @Test
    fun 解方程不等式与线性方程组() {
        val eq = call("math_solve", JSONObject().put("action", "equation").put("equation", "x^2-5*x+6=0"))
        val eqText = envelope(eq).getJSONObject("data").getString("solution")
        assertTrue("eq=$eqText", eqText.contains("2") && eqText.contains("3"))
        val ineq = call("math_solve", JSONObject().put("action", "inequality").put("equation", "2*x+1<=5"))
        val ineqText = envelope(ineq).getJSONObject("data").getString("solution")
        assertTrue("ineq=$ineqText", ineqText.contains("2") && (ineqText.contains("<=") || ineqText.contains("≤")))
        val sys = call(
            "math_solve",
            JSONObject().put("action", "system").put("equations", JSONArray().put("x+y=3").put("2*x-y=0")),
        )
        val sysText = envelope(sys).getJSONObject("data").getString("solution")
        assertTrue("sys=$sysText", sysText.contains("1") && sysText.contains("2"))
        val bad = runBlocking { tools["math_solve"]!!.run(JSONObject().put("action", "equation").put("equation", "sin(x)=x+2+3+4").put("x_min", -1).put("x_max", 1)) }
        // 只要不崩溃即可：无实根时允许 isError 或明确的无解说明
        assertTrue(bad.artifact.isBlank() || !bad.output.isBlank())
    }

    @Test
    fun 可证伪校验能通过也会给反例() {
        val identity = call("math_verify", JSONObject().put("action", "identity").put("left", "(x+1)^2").put("right", "x^2+2*x+1"))
        assertTrue(envelope(identity).getJSONObject("data").getBoolean("passed"))
        val wrong = runBlocking { tools["math_verify"]!!.run(JSONObject().put("action", "identity").put("left", "(x+1)^2").put("right", "x^2+1")) }
        assertFalse(wrong.isError)
        assertFalse(envelope(wrong).getJSONObject("data").getBoolean("passed"))
        val derivative = call("math_verify", JSONObject().put("action", "derivative").put("expression", "x^3+2*x").put("claimed", "3*x^2+2"))
        assertTrue(envelope(derivative).getJSONObject("data").getBoolean("passed"))
        val integral = call("math_verify", JSONObject().put("action", "integral").put("expression", "x^2").put("lower", "0").put("upper", "3").put("claimed", "9"))
        assertTrue(envelope(integral).getJSONObject("data").getBoolean("passed"))
        val limit = call("math_verify", JSONObject().put("action", "limit").put("expression", "sin(x)/x").put("point", "0").put("claimed", "1"))
        assertTrue(envelope(limit).getJSONObject("data").getBoolean("passed"))
    }

    @Test
    fun 微积分与曲线分析() {
        val d = call("math_calculus", JSONObject().put("action", "derivative").put("expression", "x^3+2*x"))
        val derivative = envelope(d).getJSONObject("data").getString("derivative")
        assertTrue("derivative=$derivative", derivative.contains("x^2") && derivative.contains("3"))
        val integral = call("math_calculus", JSONObject().put("action", "integrate").put("expression", "x^2+1").put("lower", "0").put("upper", "3"))
        val value = envelope(integral).getJSONObject("data").optDouble("value", Double.NaN)
        assertEquals(12.0, value, 1e-6)
        val limit = call("math_calculus", JSONObject().put("action", "limit").put("expression", "sin(x)/x").put("point", "0"))
        val limitText = envelope(limit).getJSONObject("data").getString("value_text")
        assertTrue("limit=$limitText", limitText.contains("1"))
        val taylor = call("math_calculus", JSONObject().put("action", "taylor").put("expression", "exp(x)").put("order", 3))
        val poly = envelope(taylor).getJSONObject("data").getString("polynomial")
        assertTrue("taylor=$poly", poly.contains("x^3") && poly.contains("6"))
        val analyze = call("math_calculus", JSONObject().put("action", "analyze").put("expression", "x^2").put("x_min", -3).put("x_max", 3))
        val extrema = envelope(analyze).getJSONObject("data").getJSONArray("extrema")
        assertTrue("extrema=$extrema", extrema.length() > 0)
    }

    @Test
    fun 线性代数与线性方程组() {
        val det = call("math_linalg", JSONObject().put("action", "determinant").put("matrix", matrix(2.0, 1.0, 1.0, 3.0)))
        assertEquals(5.0, envelope(det).getJSONObject("data").getDouble("determinant"), 1e-9)
        val inv = call("math_linalg", JSONObject().put("action", "inverse").put("matrix", matrix(2.0, 1.0, 1.0, 3.0)))
        val invData = envelope(inv).getJSONObject("data").getJSONArray("inverse")
        assertEquals(0.6, invData.getJSONArray(0).getDouble(0), 1e-9)
        assertEquals(-0.2, invData.getJSONArray(0).getDouble(1), 1e-9)
        assertTrue(envelope(inv).getString("verification").contains("误差"))
        val solve = call("math_linalg", JSONObject().put("action", "solve").put("matrix", matrix(2.0, 1.0, 1.0, 3.0)).put("vector", JSONArray().put(1).put(2)))
        val solution = envelope(solve).getJSONObject("data").getJSONArray("solution")
        assertEquals(0.2, solution.getDouble(0), 1e-9)
        assertEquals(0.6, solution.getDouble(1), 1e-9)
        val eigen = call("math_linalg", JSONObject().put("action", "eigen").put("matrix", matrix(2.0, 0.0, 0.0, 3.0)))
        val eigText = envelope(eigen).getJSONObject("data").getJSONArray("eigenvalues").let { a -> (0 until a.length()).joinToString(" ") { a.optString(it) } }
        assertTrue("eigen=$eigText", eigText.contains("2") && eigText.contains("3"))
        val fit = call(
            "math_linalg",
            JSONObject().put("action", "least_squares")
                .put("matrix", JSONArray().put(JSONArray().put(1).put(1)).put(JSONArray().put(1).put(2)).put(JSONArray().put(1).put(3)))
                .put("vector", JSONArray().put(3).put(5).put(7)),
        )
        val coeff = envelope(fit).getJSONObject("data").getJSONArray("coefficients")
        assertEquals(1.0, coeff.getDouble(0), 1e-6)
        assertEquals(2.0, coeff.getDouble(1), 1e-6)
        val cross = call("math_linalg", JSONObject().put("action", "cross").put("vector", JSONArray().put(1).put(0).put(0)).put("vector_b", JSONArray().put(0).put(1).put(0)))
        val crossData = envelope(cross).getJSONObject("data").getJSONArray("cross")
        assertEquals(1.0, crossData.getDouble(2), 1e-9)
    }

    @Test
    fun 概率统计与分布计算() {
        val desc = call("math_stats", JSONObject().put("action", "describe").put("data", JSONArray().put(1).put(2).put(3).put(4).put(5)))
        val data = envelope(desc).getJSONObject("data")
        assertEquals(3.0, data.getDouble("mean"), 1e-9)
        assertEquals(3.0, data.getDouble("median"), 1e-9)
        assertEquals(1.58113883, data.getDouble("std_sample"), 1e-6)
        val normal = call(
            "math_stats",
            JSONObject().put("action", "distribution").put("distribution", "normal")
                .put("dist_params", JSONObject().put("mu", 0).put("sigma", 1))
                .put("mode", "cdf").put("x", 0),
        )
        assertEquals(0.5, envelope(normal).getJSONObject("data").getDouble("value"), 1e-9)
        val quantile = call(
            "math_stats",
            JSONObject().put("action", "distribution").put("distribution", "normal")
                .put("dist_params", JSONObject().put("mu", 0).put("sigma", 1))
                .put("mode", "quantile").put("p", 0.975),
        )
        assertEquals(1.959964, envelope(quantile).getJSONObject("data").getDouble("value"), 1e-4)
        val ttest = call("math_stats", JSONObject().put("action", "t_test").put("test", "one_sample").put("data", JSONArray().put(10).put(11).put(12).put(10.5).put(11.5)).put("mu", 10))
        assertTrue(envelope(ttest).getJSONObject("data").getDouble("p_value") in 0.0..1.0)
        val reg = call(
            "math_stats",
            JSONObject().put("action", "regression").put("data", JSONArray().put(1).put(2).put(3))
                .put("data2", JSONArray().put(3).put(5).put(7)).put("degree", 1),
        )
        val coef = envelope(reg).getJSONObject("data").getJSONArray("coefficients")
        assertEquals(1.0, coef.getDouble(0), 1e-6)
        assertEquals(2.0, coef.getDouble(1), 1e-6)
        assertEquals(1.0, envelope(reg).getJSONObject("data").getDouble("r_squared"), 1e-9)
    }

    @Test
    fun 离散数学数论逻辑与图论() {
        val gcd = call("math_discrete", JSONObject().put("action", "gcd_lcm").put("numbers", JSONArray().put(12).put(18)))
        assertEquals("6", envelope(gcd).getJSONObject("data").getString("gcd"))
        assertEquals("36", envelope(gcd).getJSONObject("data").getString("lcm"))
        val factor = call("math_discrete", JSONObject().put("action", "factorize").put("n", 360))
        assertTrue(envelope(factor).getString("summary").contains("2^3") && envelope(factor).getString("summary").contains("3^2"))
        val prime = call("math_discrete", JSONObject().put("action", "is_prime").put("n", 97))
        assertTrue(envelope(prime).getJSONObject("data").getBoolean("prime"))
        val inverse = call("math_discrete", JSONObject().put("action", "mod_inverse").put("a", 3).put("modulus", 11))
        assertEquals("4", envelope(inverse).getJSONObject("data").getString("inverse"))
        val crt = call("math_discrete", JSONObject().put("action", "crt").put("congruences", JSONArray().put(JSONArray().put(2).put(3)).put(JSONArray().put(3).put(5))))
        assertEquals("8", envelope(crt).getJSONObject("data").getString("x"))
        val comb = call("math_discrete", JSONObject().put("action", "combinations").put("n", 10).put("k", 3))
        assertEquals("120", envelope(comb).getJSONObject("data").getString("value"))
        val fib = call("math_discrete", JSONObject().put("action", "sequence").put("sequence", "fibonacci").put("n", 10))
        assertEquals("55", envelope(fib).getJSONObject("data").getString("term"))
        val table = call("math_discrete", JSONObject().put("action", "truth_table").put("expression", "(p and q) -> p"))
        assertTrue(envelope(table).getJSONObject("data").getBoolean("tautology"))
        val graph = call(
            "math_discrete",
            JSONObject().put("action", "graph").put("graph_op", "shortest_path")
                .put("vertices", JSONArray().put("A").put("B").put("C").put("D"))
                .put("edges", JSONArray().put(JSONArray().put("A").put("B").put(2)).put(JSONArray().put("B").put("C").put(3)).put(JSONArray().put("A").put("C").put(10)).put(JSONArray().put("C").put("D").put(1)))
                .put("start", "A").put("end", "D"),
        )
        val path = envelope(graph).getJSONObject("data").getJSONArray("path")
        assertEquals(4, path.length())
        assertEquals(6.0, envelope(graph).getJSONObject("data").getDouble("distance"), 1e-9)
    }

    @Test
    fun 线性规划与数值优化() {
        val lp = call(
            "math_optimize",
            JSONObject().put("action", "linear_program").put("objective", JSONArray().put(3).put(2)).put("maximize", true)
                .put(
                    "constraints",
                    JSONArray()
                        .put(JSONObject().put("coeffs", JSONArray().put(1).put(1)).put("sense", "<=").put("rhs", 4))
                        .put(JSONObject().put("coeffs", JSONArray().put(2).put(1)).put("sense", "<=").put("rhs", 5)),
                ),
        )
        val lpData = envelope(lp).getJSONObject("data")
        assertEquals(9.0, lpData.getDouble("value"), 1e-6)
        assertEquals(1.0, lpData.getJSONArray("solution").getDouble(0), 1e-6)
        assertEquals(3.0, lpData.getJSONArray("solution").getDouble(1), 1e-6)
        assertTrue(envelope(lp).getString("verification").contains("违反量"))
        val numeric = call(
            "math_optimize",
            JSONObject().put("action", "numeric").put("expression", "(x-1)^2 + (y+2)^2")
                .put("variables", JSONArray().put("x").put("y")).put("initial", JSONArray().put(0).put(0)),
        )
        val point = envelope(numeric).getJSONObject("data").getJSONArray("point")
        assertEquals(1.0, point.getDouble(0), 1e-3)
        assertEquals(-2.0, point.getDouble(1), 1e-3)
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
        val km = call("unit_convert", JSONObject().put("action", "convert").put("value", 1).put("from", "km").put("to", "m"))
        assertTrue(km.output.contains("1000"))
        val temp = call("unit_convert", JSONObject().put("action", "convert").put("value", 100).put("from", "℃").put("to", "℉"))
        assertTrue(temp.output.contains("212"))
        val energy = call("unit_convert", JSONObject().put("action", "convert").put("value", 3600000).put("from", "J").put("to", "kWh"))
        assertTrue(energy.output.contains("1 "))
        val data = call("unit_convert", JSONObject().put("action", "convert").put("value", 1).put("from", "GiB").put("to", "MiB"))
        assertTrue(data.output.contains("1024"))
        val list = call("unit_convert", JSONObject().put("action", "list"))
        assertTrue(list.output.contains("长度") && list.output.contains("温度"))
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

    @Test
    fun 数学计算默认保留分数根式与圆周率而非小数() {
        val frac = envelope(call("math_calc", JSONObject().put("expression", "1/3")))
        assertEquals("1/3", frac.getJSONObject("data").getString("value_text"))
        assertFalse(frac.getString("summary").contains("0.333"))
        assertFalse(frac.getString("latex").contains("0.333"))
        assertEquals("1/3", frac.getJSONObject("data").getString("exact"))

        val rad = envelope(call("math_calc", JSONObject().put("expression", "sqrt(8)")))
        assertEquals("2√2", rad.getJSONObject("data").getString("value_text"))
        assertEquals("2\\sqrt{2}", rad.getString("latex"))
        assertFalse(rad.getString("summary").contains("2.828"))

        val halfSqrt = envelope(call("math_calc", JSONObject().put("expression", "1/sqrt(2)")))
        assertEquals("\\frac{\\sqrt{2}}{2}", halfSqrt.getString("latex"))

        val trig = envelope(call("math_calc", JSONObject().put("expression", "cos(pi/4)")))
        assertEquals("\\frac{\\sqrt{2}}{2}", trig.getString("latex"))

        // 显式要求小数时才给小数
        val dec = envelope(call("math_calc", JSONObject().put("expression", "1/3").put("exact", false)))
        assertTrue(dec.getString("summary").contains("0.333"))
        val rounded = envelope(call("math_calc", JSONObject().put("expression", "1/2").put("decimal_digits", 2)))
        assertEquals("0.50", rounded.getJSONObject("data").getString("value_text"))
        val roundedSqrt = envelope(call("math_calc", JSONObject().put("expression", "sqrt(2)").put("decimal_digits", 3)))
        assertEquals("1.414", roundedSqrt.getJSONObject("data").getString("value_text"))
    }

    @Test
    fun 解方程默认给出精确根式与分数解() {
        val irr = envelope(call("math_solve", JSONObject().put("action", "equation").put("equation", "x^2 - 2 = 0")))
        val irrSol = irr.getJSONObject("data").getString("solution")
        val irrLatex = irr.getJSONObject("data").getString("solution_latex")
        assertTrue("irrSol=$irrSol", irrSol.contains("√2"))
        assertTrue("irrLatex=$irrLatex", irrLatex.contains("\\sqrt{2}"))
        assertFalse(irrLatex.contains("1.414"))

        val linear = envelope(call("math_solve", JSONObject().put("action", "equation").put("equation", "2*x + 1 = 0")))
        assertEquals("x = -1/2", linear.getJSONObject("data").getString("solution"))
        assertEquals("x = -\\frac{1}{2}", linear.getJSONObject("data").getString("solution_latex"))

        val sys = envelope(call("math_solve", JSONObject().put("action", "system").put("equations", JSONArray(listOf("x+y=1", "x-y=0")))))
        val sysSol = sys.getJSONObject("data").getString("solution")
        assertTrue("sysSol=$sysSol", sysSol.contains("1/2") && !sysSol.contains("0.5"))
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

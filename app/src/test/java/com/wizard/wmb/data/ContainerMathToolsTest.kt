package com.wizard.wmb.data

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.core.agent.AgentTools
import com.wizard.wmb.core.agent.CodeModePolicy
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.MathTools
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * 第九至十三阶段：全部 14 个数学工具（math_calc / math_verify / unit_convert / math_algebra /
 * math_solve / math_calculus / math_discrete / math_optimize / math_linalg / math_stats /
 * math_plot / data_chart / math_geometry2d / math_solid）迁到容器预置包。
 * 校验静态注册清理、tool.json 元信息与审批、只读/stateChange、提示词能力判断与演示预览。
 */
class ContainerMathToolsTest {

    private val mathTools = listOf(
        "math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve",
        "math_calculus", "math_discrete", "math_optimize", "math_linalg", "math_stats",
        "math_plot", "data_chart", "math_geometry2d", "math_solid",
    )
    private val executor = ContainerToolExecutor { _, _ -> ToolOutcome("ok") }

    @Test
    fun 数学工具移出静态注册表并进入五十六个容器工具() {
        assertTrue(CodeModeRegistry.CONTAINER_TOOL_NAMES.containsAll(mathTools))
        assertEquals(56, CodeModeRegistry.CONTAINER_TOOL_NAMES.size)
        mathTools.forEach { name ->
            assertFalse("$name 不应再出现在静态 METADATA", CodeModeRegistry.METADATA.containsKey(name))
            assertFalse("$name 不应再出现在 MathTools.names", name in MathTools.names)
            assertFalse("$name 不应再出现在 MathTools.tools()", MathTools.tools().any { it.spec.name == name })
            assertFalse("静态状态变更表不再包含 $name", CodeModePolicy.isStateChange(name))
        }
        assertTrue("全部数学工具已迁出 Kotlin 注册表", MathTools.tools().isEmpty())
        assertTrue("MathTools.names 应为空", MathTools.names.isEmpty())
        assertFalse("全部十四项数学工具已迁出", mathTools.any { it in MathTools.names })
        val staticTools = AgentTools.registry(fakeHost()).map { it.spec.name }.toSet()
        mathTools.forEach { name -> assertFalse("$name 应已移出 Kotlin 注册表", name in staticTools) }
        assertTrue("非数学工具也已全部迁出，静态注册表为空", staticTools.isEmpty())
        assertFalse("apk_tool 也已迁出 Kotlin 注册表", "apk_tool" in staticTools)
        assertFalse("attachment_list/inspect 已迁出 Kotlin 注册表", "attachment_list" in staticTools || "attachment_inspect" in staticTools)
    }

    @Test
    fun 内置演示对话的求解卡片不依赖已迁移工具入口() {
        val preview = MathTools.artifact(
            "math_solve",
            JSONObject().put("action", "equation").put("equation", "x^2-5*x+6=0"),
        )
        assertTrue("演示 math_solve artifact 不能为空", preview.isNotBlank())
        val env = JSONObject(preview)
        assertEquals(1, env.getInt("v"))
        assertEquals("steps", env.getString("kind"))
        assertEquals("解得 2 个根", env.getString("summary"))
        assertEquals("x = 3，x = 2", env.getJSONObject("data").getString("solution"))
        assertEquals(4, env.getJSONArray("steps").length())
        assertEquals("x=3 成立；x=2 成立", env.getString("verification"))
        // 演示对话中的其它卡片仍走剩余 Kotlin 工具或保留引擎预览
        val calculus = MathTools.artifact(
            "math_calculus",
            JSONObject().put("action", "integrate").put("expression", "exp(-x^2)").put("variable", "x").put("lower", "0").put("upper", "10"),
        )
        assertTrue("演示 math_calculus artifact 不能为空", calculus.isNotBlank())
        val calcEnv = JSONObject(calculus)
        assertEquals(1, calcEnv.getInt("v"))
        assertEquals("steps", calcEnv.getString("kind"))
        assertTrue(calcEnv.getString("summary").contains("定积分"))
        assertTrue(calcEnv.getJSONObject("data").has("value"))
        assertTrue(calcEnv.getJSONArray("steps").length() > 0)
        val discrete = MathTools.artifact(
            "math_discrete",
            JSONObject().put("action", "truth_table").put("expression", "(p and q) -> p"),
        )
        assertTrue("演示 math_discrete artifact 不能为空", discrete.isNotBlank())
        val discEnv = JSONObject(discrete)
        assertEquals(1, discEnv.getInt("v"))
        assertEquals("table", discEnv.getString("kind"))
        assertTrue(discEnv.getJSONObject("data").getBoolean("tautology"))
        assertEquals(4, discEnv.getJSONObject("data").getJSONArray("rows").length())

        // 阶段十三：内置演示对话的四个函数图象/立体/平面几何/数据图表卡片同样由引擎预览生成
        val curve = JSONObject()
            .put("expr", "x^2-5*x+6").put("x_min", 0.5).put("x_max", 4.5).put("label", "y = x² − 5x + 6")
        val plot = MathTools.artifact(
            "math_plot",
            JSONObject()
                .put("title", "y = x² − 5x + 6")
                .put("expressions", org.json.JSONArray().put(curve))
                .put("view", org.json.JSONArray().put(-1).put(6).put(-2).put(8))
                .put("features", true)
                .put("tangents", org.json.JSONArray().put(JSONObject().put("curve_index", 0).put("x", 2.5))),
        )
        assertTrue("演示 math_plot artifact 不能为空", plot.isNotBlank())
        val plotEnv = JSONObject(plot)
        assertEquals(1, plotEnv.getInt("v"))
        assertEquals("plot", plotEnv.getString("kind"))
        val plotSpec = plotEnv.getJSONObject("spec")
        assertEquals("y = x² − 5x + 6", plotSpec.getString("title"))
        assertEquals(1, plotSpec.getJSONArray("curves").length())
        assertEquals(1, plotSpec.getJSONArray("tangents").length())
        assertTrue(plotSpec.getJSONArray("features").length() >= 2)
        assertTrue(plotEnv.getString("summary").contains("切线斜率 0"))
        assertTrue(plotEnv.getJSONObject("data").getInt("curves") == 1)

        val solid = MathTools.artifact(
            "math_solid",
            JSONObject().put("shape", "cylinder").put("radius", 1.5).put("height", 3.0),
        )
        assertTrue("演示 math_solid artifact 不能为空", solid.isNotBlank())
        val solidEnv = JSONObject(solid)
        assertEquals("solid", solidEnv.getString("kind"))
        assertEquals(1.5 * 1.5 * Math.PI * 3.0, solidEnv.getJSONObject("data").getDouble("volume"), 0.05)
        assertTrue(solidEnv.getJSONObject("spec").getJSONArray("vertices").length() > 10)
        assertTrue(solidEnv.getJSONObject("spec").getJSONArray("faces").length() > 10)

        val geometry = MathTools.artifact(
            "math_geometry2d",
            JSONObject().put("action", "triangle")
                .put("points", org.json.JSONArray().put(org.json.JSONArray().put(0).put(0))
                    .put(org.json.JSONArray().put(4).put(0)).put(org.json.JSONArray().put(0).put(3))),
        )
        assertTrue("演示 math_geometry2d artifact 不能为空", geometry.isNotBlank())
        val geometryEnv = JSONObject(geometry)
        assertEquals("geometry2d", geometryEnv.getString("kind"))
        assertTrue(geometryEnv.getString("summary").contains("面积 6"))
        assertTrue(geometryEnv.getJSONObject("spec").getJSONArray("objects").length() >= 1)

        val chart = MathTools.artifact(
            "data_chart",
            JSONObject().put("kind", "bar").put("title", "季度销量（万元）")
                .put("categories", org.json.JSONArray().put("一月").put("二月").put("三月"))
                .put("series", org.json.JSONArray().put(
                    JSONObject().put("name", "销量").put("values", org.json.JSONArray().put(12).put(15).put(9)),
                )),
        )
        assertTrue("演示 data_chart artifact 不能为空", chart.isNotBlank())
        val chartEnv = JSONObject(chart)
        assertEquals("chart", chartEnv.getString("kind"))
        val chartSpec = chartEnv.getJSONObject("spec")
        assertEquals("bar", chartSpec.getString("kind"))
        assertEquals(3, chartSpec.getJSONArray("categories").length())
        assertEquals(3, chartSpec.getJSONArray("series").getJSONObject(0).getJSONArray("values").length())
        assertTrue(chartEnv.getString("summary").contains("最大值 15"))
    }

    @Test
    fun 数学基础三工具元信息审批与只读属性来自tool_json() {
        val calc = TestToolFixtures.descriptor("math_calc")
        assertEquals("数值与精确计算", calc.title)
        assertEquals("数学", calc.group)
        assertEquals("python3", calc.runtime)
        assertEquals("json", calc.output)
        assertEquals(60, calc.timeoutSec)
        assertTrue(calc.readOnly)
        assertFalse(calc.stateChange)
        assertEquals("never", calc.approvalMode)
        assertEquals("root", calc.runAs)
        assertTrue(calc.description.contains("精确模式"))
        assertTrue(calc.keywords.contains("计算") && calc.keywords.contains("sin"))
        assertTrue(calc.aliases.contains("calculator"))
        assertTrue(calc.notFor.contains("解方程"))
        val calcProps = calc.parameters.getJSONObject("properties")
        assertEquals(setOf("expression", "variables", "exact"), calcProps.keys().asSequence().toSet())
        assertEquals(listOf("expression"), required(calc))

        val verify = TestToolFixtures.descriptor("math_verify")
        assertEquals("可证伪校验", verify.title)
        assertEquals("数学", verify.group)
        assertEquals("json", verify.output)
        assertEquals(90, verify.timeoutSec)
        assertTrue(verify.readOnly)
        assertFalse(verify.stateChange)
        assertEquals("never", verify.approvalMode)
        assertTrue(verify.description.contains("高精度数值积分"))
        assertTrue(verify.keywords.contains("验证") && verify.keywords.contains("verify"))
        assertTrue(verify.aliases.contains("验算"))
        assertTrue(verify.notFor.contains("求根"))
        val verifyProps = verify.parameters.getJSONObject("properties")
        assertEquals(
            setOf("action", "equation", "assignments", "left", "right", "expression", "variable", "claimed", "lower", "upper", "point", "direction", "tolerance"),
            verifyProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("action"), required(verify))
        assertEquals(
            listOf("solution", "identity", "truth", "derivative", "integral", "limit"),
            enumStrings(verifyProps.getJSONObject("action")),
        )
        assertEquals(listOf("both", "left", "right"), enumStrings(verifyProps.getJSONObject("direction")))

        val unit = TestToolFixtures.descriptor("unit_convert")
        assertEquals("单位换算", unit.title)
        assertEquals("数学", unit.group)
        assertEquals("json", unit.output)
        assertEquals(30, unit.timeoutSec)
        assertTrue(unit.readOnly)
        assertFalse(unit.stateChange)
        assertEquals("never", unit.approvalMode)
        assertTrue(unit.description.contains("15") || unit.description.contains("长度、质量、时间、温度"))
        assertTrue(unit.keywords.contains("单位换算") && unit.keywords.contains("km/h"))
        assertTrue(unit.aliases.contains("摄氏转华氏"))
        assertTrue(unit.notFor.contains("汇率"))
        val unitProps = unit.parameters.getJSONObject("properties")
        assertEquals(setOf("action", "value", "from", "to", "category", "digits"), unitProps.keys().asSequence().toSet())
        assertEquals(listOf("action"), required(unit))
        assertEquals(listOf("convert", "list"), enumStrings(unitProps.getJSONObject("action")))

        listOf(calc, verify, unit).forEach { desc ->
            val tool = desc.toAgentTool(executor, trusted = true)
            assertNull("${desc.name} 免审批回调", tool.approvalCheck)
            assertFalse("${desc.name} 不应需要审批", tool.requiresApproval(JSONObject()))
            assertEquals("只读，无需审批", tool.approvalSummary)
            assertEquals("只读", tool.riskSummary)
            assertEquals(false, tool.stateChange)
            assertFalse(CodeModePolicy.needsApproval(tool, JSONObject(), emptySet()))
            assertFalse(CodeModePolicy.isStateChange(desc.name, tool))
            assertEquals(desc.output, "json")
            assertEquals("python3", desc.runtime)
        }
    }

    @Test
    fun 代数化简与求解工具元信息审批与只读属性来自tool_json() {
        val algebra = TestToolFixtures.descriptor("math_algebra")
        assertEquals("代数化简与变形", algebra.title)
        assertEquals("数学", algebra.group)
        assertEquals("python3", algebra.runtime)
        assertEquals("json", algebra.output)
        assertEquals(60, algebra.timeoutSec)
        assertTrue(algebra.readOnly)
        assertFalse(algebra.stateChange)
        assertEquals("never", algebra.approvalMode)
        assertEquals("root", algebra.runAs)
        assertTrue(algebra.description.contains("恒等变形"))
        assertTrue(algebra.keywords.contains("因式分解") && algebra.keywords.contains("algebra"))
        assertTrue(algebra.aliases.contains("化简") && algebra.aliases.contains("配方"))
        assertTrue(algebra.notFor.contains("解方程"))
        val algebraProps = algebra.parameters.getJSONObject("properties")
        assertEquals(setOf("action", "expression", "variable", "value", "with_steps"), algebraProps.keys().asSequence().toSet())
        assertEquals(listOf("action", "expression"), required(algebra))
        assertEquals(listOf("simplify", "expand", "factor", "complete_square", "substitute"), enumStrings(algebraProps.getJSONObject("action")))
        assertEquals("boolean", algebraProps.getJSONObject("with_steps").getString("type"))

        val solve = TestToolFixtures.descriptor("math_solve")
        assertEquals("解方程与不等式", solve.title)
        assertEquals("数学", solve.group)
        assertEquals("python3", solve.runtime)
        assertEquals("json", solve.output)
        assertEquals(90, solve.timeoutSec)
        assertTrue(solve.readOnly)
        assertFalse(solve.stateChange)
        assertEquals("never", solve.approvalMode)
        assertEquals("root", solve.runAs)
        assertTrue(solve.description.contains("线性方程组"))
        assertTrue(solve.keywords.contains("解方程") && solve.keywords.contains("inequality"))
        assertTrue(solve.aliases.contains("求根") && solve.aliases.contains("解方程组"))
        assertTrue(solve.notFor.contains("因式分解"))
        val solveProps = solve.parameters.getJSONObject("properties")
        assertEquals(
            setOf("action", "equation", "equations", "variable", "variables", "domain", "x_min", "x_max", "with_steps"),
            solveProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("action"), required(solve))
        assertEquals(listOf("equation", "inequality", "system"), enumStrings(solveProps.getJSONObject("action")))
        assertEquals(listOf("real", "complex"), enumStrings(solveProps.getJSONObject("domain")))
        assertEquals("array", solveProps.getJSONObject("equations").getString("type"))
        assertEquals("array", solveProps.getJSONObject("variables").getString("type"))
        assertEquals("number", solveProps.getJSONObject("x_min").getString("type"))

        listOf(algebra, solve).forEach { desc ->
            val tool = desc.toAgentTool(executor, trusted = true)
            assertNull("${desc.name} 免审批回调", tool.approvalCheck)
            assertFalse("${desc.name} 不应需要审批", tool.requiresApproval(JSONObject()))
            assertEquals("只读，无需审批", tool.approvalSummary)
            assertEquals("只读", tool.riskSummary)
            assertEquals(false, tool.stateChange)
            assertFalse(CodeModePolicy.needsApproval(tool, JSONObject(), emptySet()))
            assertFalse(CodeModePolicy.isStateChange(desc.name, tool))
            assertEquals("json", desc.output)
            assertEquals("python3", desc.runtime)
        }
    }


    @Test
    fun 阶段十一微积分离散与优化工具元信息来自tool_json() {
        val calculus = TestToolFixtures.descriptor("math_calculus")
        assertEquals("微积分与函数分析", calculus.title)
        assertEquals("数学", calculus.group)
        assertEquals("python3", calculus.runtime)
        assertEquals("json", calculus.output)
        assertEquals(90, calculus.timeoutSec)
        assertTrue(calculus.readOnly)
        assertFalse(calculus.stateChange)
        assertEquals("never", calculus.approvalMode)
        assertEquals("root", calculus.runAs)
        assertTrue(calculus.description.contains("微积分"))
        assertTrue(calculus.keywords.contains("求导") && calculus.keywords.contains("calculus"))
        assertTrue(calculus.aliases.contains("求导") && calculus.aliases.contains("泰勒展开"))
        assertTrue(calculus.notFor.contains("解方程"))
        val calcProps = calculus.parameters.getJSONObject("properties")
        assertEquals(
            setOf("action", "expression", "variable", "lower", "upper", "point", "direction", "center", "order", "x_min", "x_max"),
            calcProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("action", "expression"), required(calculus))
        assertEquals(listOf("derivative", "integrate", "limit", "taylor", "analyze"), enumStrings(calcProps.getJSONObject("action")))
        assertEquals(listOf("both", "left", "right"), enumStrings(calcProps.getJSONObject("direction")))
        assertEquals("integer", calcProps.getJSONObject("order").getString("type"))
        assertEquals("number", calcProps.getJSONObject("x_min").getString("type"))

        val discrete = TestToolFixtures.descriptor("math_discrete")
        assertEquals("离散数学与数论", discrete.title)
        assertEquals("数学", discrete.group)
        assertEquals(60, discrete.timeoutSec)
        assertTrue(discrete.description.contains("离散数学"))
        assertTrue(discrete.keywords.contains("数论") && discrete.keywords.contains("truth table"))
        assertTrue(discrete.aliases.contains("真值表") && discrete.aliases.contains("最小生成树"))
        assertTrue(discrete.notFor.contains("解方程"))
        val discProps = discrete.parameters.getJSONObject("properties")
        assertEquals(
            setOf("action", "numbers", "n", "k", "a", "exponent", "modulus", "congruences", "kind", "sequence", "first", "diff", "ratio", "expression", "set_a", "set_b", "set_op", "graph_op", "vertices", "edges", "start", "end", "directed"),
            discProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("action"), required(discrete))
        assertEquals(13, enumStrings(discProps.getJSONObject("action")).size)
        assertEquals(listOf("nCr", "nPr"), enumStrings(discProps.getJSONObject("kind")))
        assertEquals(listOf("fibonacci", "arithmetic", "geometric"), enumStrings(discProps.getJSONObject("sequence")))
        assertEquals(listOf("summary", "shortest_path", "mst"), enumStrings(discProps.getJSONObject("graph_op")))

        val optimize = TestToolFixtures.descriptor("math_optimize")
        assertEquals("数学优化", optimize.title)
        assertEquals("数学", optimize.group)
        assertEquals(60, optimize.timeoutSec)
        assertTrue(optimize.description.contains("线性规划"))
        assertTrue(optimize.keywords.contains("优化") && optimize.keywords.contains("nelder mead"))
        assertTrue(optimize.aliases.contains("线性规划") && optimize.aliases.contains("约束优化"))
        assertTrue(optimize.notFor.contains("解方程"))
        val optProps = optimize.parameters.getJSONObject("properties")
        assertEquals(
            setOf("action", "objective", "maximize", "constraints", "expression", "variables", "initial", "bounds", "max_iterations"),
            optProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("action"), required(optimize))
        assertEquals(listOf("linear_program", "numeric"), enumStrings(optProps.getJSONObject("action")))
        assertEquals("boolean", optProps.getJSONObject("maximize").getString("type"))
        assertEquals("integer", optProps.getJSONObject("max_iterations").getString("type"))

        listOf(calculus, discrete, optimize).forEach { desc ->
            val tool = desc.toAgentTool(executor, trusted = true)
            assertNull("${desc.name} 免审批回调", tool.approvalCheck)
            assertFalse("${desc.name} 不应需要审批", tool.requiresApproval(JSONObject()))
            assertEquals("只读，无需审批", tool.approvalSummary)
            assertEquals("只读", tool.riskSummary)
            assertEquals(false, tool.stateChange)
            assertFalse(CodeModePolicy.needsApproval(tool, JSONObject(), emptySet()))
            assertFalse(CodeModePolicy.isStateChange(desc.name, tool))
            assertEquals("json", desc.output)
            assertEquals("python3", desc.runtime)
        }
    }

    @Test
    fun 阶段十二线性代数与概率统计工具元信息来自tool_json() {
        val linalg = TestToolFixtures.descriptor("math_linalg")
        assertEquals("线性代数", linalg.title)
        assertEquals("数学", linalg.group)
        assertEquals("python3", linalg.runtime)
        assertEquals("json", linalg.output)
        assertEquals(60, linalg.timeoutSec)
        assertTrue(linalg.readOnly)
        assertFalse(linalg.stateChange)
        assertEquals("never", linalg.approvalMode)
        assertEquals("root", linalg.runAs)
        assertTrue(linalg.description.contains("行列式") && linalg.description.contains("特征值"))
        assertTrue(linalg.keywords.contains("矩阵") && linalg.keywords.contains("determinant"))
        assertTrue(linalg.aliases.contains("矩阵运算") && linalg.aliases.contains("特征值"))
        assertTrue(linalg.notFor.contains("单位换算"))
        val laProps = linalg.parameters.getJSONObject("properties")
        assertEquals(setOf("action", "matrix", "matrix_b", "vector", "vector_b"), laProps.keys().asSequence().toSet())
        assertEquals(listOf("action"), required(linalg))
        assertEquals(
            listOf("determinant", "inverse", "rref", "rank", "solve", "eigen", "least_squares", "transpose", "trace", "multiply", "dot", "cross", "norm"),
            enumStrings(laProps.getJSONObject("action")),
        )
        assertEquals("array", laProps.getJSONObject("matrix").getString("type"))
        assertEquals("number", laProps.getJSONObject("vector").getJSONObject("items").getString("type"))

        val stats = TestToolFixtures.descriptor("math_stats")
        assertEquals("概率统计", stats.title)
        assertEquals("数学", stats.group)
        assertEquals("python3", stats.runtime)
        assertEquals("json", stats.output)
        assertEquals(60, stats.timeoutSec)
        assertTrue(stats.readOnly)
        assertFalse(stats.stateChange)
        assertEquals("never", stats.approvalMode)
        assertEquals("root", stats.runAs)
        assertTrue(stats.description.contains("描述统计") && stats.description.contains("置信区间"))
        assertTrue(stats.keywords.contains("统计") && stats.keywords.contains("probability"))
        assertTrue(stats.aliases.contains("算均值") && stats.aliases.contains("回归分析"))
        assertTrue(stats.notFor.contains("画图"))
        val stProps = stats.parameters.getJSONObject("properties")
        assertEquals(
            setOf("action", "data", "data2", "q", "distribution", "dist_params", "mode", "x", "p", "lower", "upper", "confidence", "sigma", "test", "mu", "degree"),
            stProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("action"), required(stats))
        assertEquals(
            listOf("describe", "quantile", "distribution", "interval", "t_test", "correlation", "regression"),
            enumStrings(stProps.getJSONObject("action")),
        )
        assertEquals(listOf("pdf", "cdf", "quantile", "probability_between"), enumStrings(stProps.getJSONObject("mode")))
        assertEquals(listOf("one_sample", "two_sample", "paired"), enumStrings(stProps.getJSONObject("test")))
        assertEquals("integer", stProps.getJSONObject("degree").getString("type"))

        listOf(linalg, stats).forEach { desc ->
            val tool = desc.toAgentTool(executor, trusted = true)
            assertNull("${desc.name} 免审批回调", tool.approvalCheck)
            assertFalse("${desc.name} 不应需要审批", tool.requiresApproval(JSONObject()))
            assertEquals("只读，无需审批", tool.approvalSummary)
            assertEquals("只读", tool.riskSummary)
            assertEquals(false, tool.stateChange)
            assertFalse(CodeModePolicy.needsApproval(tool, JSONObject(), emptySet()))
            assertFalse(CodeModePolicy.isStateChange(desc.name, tool))
            assertEquals("json", desc.output)
            assertEquals("python3", desc.runtime)
        }
    }

    @Test
    fun 提示词按数学能力判断并覆盖容器化数学工具() {
        fun promptFor(vararg names: String): String = AgentPromptBuilder().build(
            AgentPromptContext(model = "test-model", toolNames = names.toSet()),
        ).text
        mathTools.forEach { name ->
            val text = promptFor(name)
            assertTrue("$name 应触发数学任务提示", text.contains("数学任务"))
            assertTrue("$name 应提示检索 math_* / data_chart / unit_convert", text.contains("code_search 检索对应 math_* / data_chart / unit_convert"))
        }
        assertFalse(promptFor("shell", "read_file").contains("数学任务"))
    }

    @Test
    fun 图表与几何四工具元信息审批与只读属性来自tool_json() {
        val plot = TestToolFixtures.descriptor("math_plot")
        assertEquals("函数与区域绘图", plot.title)
        assertEquals("数学", plot.group)
        assertEquals("python3", plot.runtime)
        assertEquals("json", plot.output)
        assertEquals(90, plot.timeoutSec)
        assertTrue(plot.readOnly)
        assertFalse(plot.stateChange)
        assertEquals("never", plot.approvalMode)
        assertEquals("root", plot.runAs)
        assertTrue(plot.description.contains("显式函数"))
        assertTrue(plot.description.contains("隐函数方程"))
        assertTrue(plot.keywords.contains("画函数") && plot.keywords.contains("plot"))
        assertTrue(plot.aliases.contains("画函数图像"))
        assertTrue(plot.notFor.contains("三维"))
        val plotProps = plot.parameters.getJSONObject("properties")
        assertEquals(
            setOf("expressions", "parametric", "polar", "implicit", "inequalities", "view", "params", "sliders", "tangents", "shading", "title", "features"),
            plotProps.keys().asSequence().toSet(),
        )
        assertEquals(emptyList<String>(), required(plot))
        assertEquals("array", plotProps.getJSONObject("expressions").getString("type"))
        assertEquals("boolean", plotProps.getJSONObject("features").getString("type"))

        val chart = TestToolFixtures.descriptor("data_chart")
        assertEquals("数据图表", chart.title)
        assertEquals(60, chart.timeoutSec)
        assertTrue(chart.readOnly)
        assertFalse(chart.stateChange)
        assertEquals("never", chart.approvalMode)
        assertTrue(chart.description.contains("histogram"))
        assertTrue(chart.keywords.contains("柱状图") && chart.keywords.contains("pie"))
        assertTrue(chart.aliases.contains("统计图"))
        assertTrue(chart.notFor.contains("函数图像"))
        val chartProps = chart.parameters.getJSONObject("properties")
        assertEquals(
            setOf("kind", "title", "categories", "labels", "series", "values", "x_label", "y_label", "bins"),
            chartProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("kind", "series"), required(chart))
        assertEquals(
            listOf("bar", "line", "pie", "scatter", "area", "histogram"),
            enumStrings(chartProps.getJSONObject("kind")),
        )
        assertEquals("integer", chartProps.getJSONObject("bins").getString("type"))

        val geometry = TestToolFixtures.descriptor("math_geometry2d")
        assertEquals("平面几何与圆锥曲线", geometry.title)
        assertEquals(60, geometry.timeoutSec)
        assertTrue(geometry.readOnly)
        assertFalse(geometry.stateChange)
        assertEquals("never", geometry.approvalMode)
        assertTrue(geometry.description.contains("圆锥曲线"))
        assertTrue(geometry.keywords.contains("三角形") && geometry.keywords.contains("conic"))
        assertTrue(geometry.aliases.contains("平面几何"))
        assertTrue(geometry.notFor.contains("三维"))
        val geoProps = geometry.parameters.getJSONObject("properties")
        assertEquals(
            setOf("action", "points", "sides", "kind", "params", "quadratic", "line", "line1", "line2", "circle1", "circle2", "point", "mode", "regular_n", "radius", "center", "rotation_deg", "operation", "translate", "angle_deg", "scale_x", "scale_y"),
            geoProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("action"), required(geometry))
        assertEquals(
            listOf("triangle", "conic", "line_conic", "line_line", "circle_circle", "tangent", "polygon", "transform"),
            enumStrings(geoProps.getJSONObject("action")),
        )

        val solid = TestToolFixtures.descriptor("math_solid")
        assertEquals("立体几何与三维展示", solid.title)
        assertEquals(90, solid.timeoutSec)
        assertTrue(solid.readOnly)
        assertFalse(solid.stateChange)
        assertEquals("never", solid.approvalMode)
        assertTrue(solid.description.contains("圆柱"))
        assertTrue(solid.keywords.contains("体积") && solid.keywords.contains("volume"))
        assertTrue(solid.aliases.contains("立体几何"))
        assertTrue(solid.notFor.contains("函数图像"))
        val solidProps = solid.parameters.getJSONObject("properties")
        assertEquals(
            setOf("shape", "params", "radius", "height", "sides", "r1", "r2", "edge", "polyhedron", "profile", "parts"),
            solidProps.keys().asSequence().toSet(),
        )
        assertEquals(listOf("shape"), required(solid))
        assertEquals(
            listOf("prism", "cylinder", "pyramid", "cone", "frustum", "sphere", "hemisphere", "tetrahedron", "cube", "octahedron", "dodecahedron", "icosahedron", "regular_polyhedron", "revolution", "composite"),
            enumStrings(solidProps.getJSONObject("shape")),
        )

        listOf(plot, chart, geometry, solid).forEach { desc ->
            val tool = desc.toAgentTool(executor, trusted = true)
            assertNull("${desc.name} 免审批回调", tool.approvalCheck)
            assertFalse("${desc.name} 不应需要审批", tool.requiresApproval(JSONObject()))
            assertEquals("只读，无需审批", tool.approvalSummary)
            assertEquals("只读", tool.riskSummary)
            assertEquals(false, tool.stateChange)
            assertFalse(CodeModePolicy.needsApproval(tool, JSONObject(), emptySet()))
            assertFalse(CodeModePolicy.isStateChange(desc.name, tool))
            assertEquals("json", desc.output)
            assertEquals("python3", desc.runtime)
        }
    }

    private fun required(desc: ContainerToolDescriptor): List<String> {
        val arr = desc.parameters.getJSONArray("required")
        return (0 until arr.length()).map { arr.optString(it) }
    }

    private fun enumStrings(obj: JSONObject): List<String> {
        val arr = obj.getJSONArray("enum")
        return (0 until arr.length()).map { arr.optString(it) }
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

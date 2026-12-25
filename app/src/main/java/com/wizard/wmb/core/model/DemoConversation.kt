package com.wizard.wmb.core.model

import com.wizard.wmb.core.agent.MathTools
import org.json.JSONArray
import org.json.JSONObject

/**
 * 内置的对话流演示对话：硬编码在包里，只读，不能删除或修改。
 *
 * 打开对话页就能看到完整的思考、中间回复、操作子折叠、公式、代码与列表渲染，
 * 不依赖 AI 供应商配置，用来演示这一套对话流交互。
 */
object DemoConversation {

    const val ID = "riolu-demo-timeline"

    val conversation = AgentConversation(
        id = ID,
        title = "对话流演示",
        preview = "思考、中间回复、数学卡片、全屏画布与公式代码的完整对话流",
        updatedAt = 0L,
        pinned = true,
        order = 0L,
        builtIn = true,
    )

    /** 演示文案里用 § 占位美元符号，避免和字符串模板冲突；两个 § 代表公式块的 $$ */
    private fun md(source: String) = source.replace("§§", "$$").replace('§', '$')

    private fun arr(vararg values: Any?): JSONArray = JSONArray().apply { values.forEach { put(it) } }

    private fun solveArtifact(): String = MathTools.artifact(
        "math_solve",
        JSONObject().put("action", "equation").put("equation", "x^2-5*x+6=0"),
    )

    private fun plotArtifact(withTangent: Boolean): String {
        val curve = JSONObject()
            .put("expr", "x^2-5*x+6")
            .put("x_min", 0.5)
            .put("x_max", 4.5)
            .put("label", "y = x² − 5x + 6")
        val args = JSONObject()
            .put("title", "y = x² − 5x + 6")
            .put("expressions", arr(curve))
            .put("view", arr(-1, 6, -2, 8))
            .put("features", true)
        if (withTangent) args.put("tangents", arr(JSONObject().put("curve_index", 0).put("x", 2.5)))
        return MathTools.artifact("math_plot", args)
    }

    private fun gaussianArtifact(): String = MathTools.artifact(
        "math_calculus",
        JSONObject()
            .put("action", "integrate")
            .put("expression", "exp(-x^2)")
            .put("variable", "x")
            .put("lower", "0")
            .put("upper", "10"),
    )

    private fun solidArtifact(): String = MathTools.artifact(
        "math_solid",
        JSONObject().put("shape", "cylinder").put("radius", 1.5).put("height", 3.0),
    )

    private fun geometryArtifact(): String = MathTools.artifact(
        "math_geometry2d",
        JSONObject().put("action", "triangle").put("points", arr(arr(0, 0), arr(4, 0), arr(0, 3))),
    )

    private fun chartArtifact(): String = MathTools.artifact(
        "data_chart",
        JSONObject()
            .put("kind", "bar")
            .put("title", "季度销量（万元）")
            .put("categories", arr("一月", "二月", "三月"))
            .put("series", arr(JSONObject().put("name", "销量").put("values", arr(12, 15, 9)))),
    )

    private fun truthTableArtifact(): String = MathTools.artifact(
        "math_discrete",
        JSONObject().put("action", "truth_table").put("expression", "(p and q) -> p"),
    )

    val messages: List<ChatMessage> = listOf(
        ChatMessage(
            id = "demo-user-1",
            role = ChatRole.User,
            text = "解 x² − 5x + 6 = 0，并画一下曲线。",
        ),
        ChatMessage(
            id = "demo-assistant-1",
            role = ChatRole.Assistant,
            model = "演示模型",
            processMs = 22_000L,
            blocks = listOf(
                ChatBlock.Segment(
                    id = "demo-seg-1",
                    thinking = ChatThinking(
                        text = "题目是二次方程 x² − 5x + 6 = 0。先看能不能因式分解：需要两个数乘积为 6、和为 −5，取 −2 和 −3，于是 (x − 2)(x − 3) = 0，两个根是 2 和 3。\n为了答案更完整，我打算再用符号计算验证一遍，并画出抛物线确认开口方向与交点位置。",
                        durationMs = 5_000L,
                    ),
                    reply = ChatReply(
                        text = "我先用符号工具解方程，再确认极坐标变换的积分限。",
                        kind = ChatReplyKind.Intermediate,
                    ),
                ),
                ChatBlock.Operations(
                    id = "demo-ops-1",
                    durationMs = 6_000L,
                    items = listOf(
                        ChatOp(
                            id = "demo-op-1",
                            kind = ChatOpKind.Tool,
                            name = "符号计算 · solve()",
                            detail = "x² − 5x + 6 = 0",
                        ),
                        ChatOp(
                            id = "demo-op-2",
                            kind = ChatOpKind.Skill,
                            name = "数学推导",
                            detail = "因式分解与求根",
                            artifact = solveArtifact(),
                        ),
                        ChatOp(
                            id = "demo-op-3",
                            kind = ChatOpKind.Tool,
                            name = "函数绘图 · plot()",
                            detail = "y = x² − 5x + 6",
                            artifact = plotArtifact(false),
                        ),
                    ),
                ),
                ChatBlock.Segment(
                    id = "demo-seg-2",
                    thinking = ChatThinking(
                        text = "符号计算的结果和手算一致，两个根是 2 和 3；判别式 Δ = 25 − 24 = 1 > 0，也确实有两个不同的实根。\n接下来把极坐标下的积分算出来，验证高斯积分，并准备曲线的代码。",
                        durationMs = 4_000L,
                    ),
                    reply = ChatReply(
                        text = "两个根已经确认，接下来把极坐标下的积分算出来。",
                        kind = ChatReplyKind.Intermediate,
                    ),
                ),
                ChatBlock.Operations(
                    id = "demo-ops-2",
                    durationMs = 8_000L,
                    items = listOf(
                        ChatOp(
                            id = "demo-op-4",
                            kind = ChatOpKind.Tool,
                            name = "极坐标积分校验",
                            detail = "∫ e^(−x²) dx",
                            artifact = gaussianArtifact(),
                        ),
                        ChatOp(
                            id = "demo-op-5",
                            kind = ChatOpKind.Tool,
                            name = "函数绘图 · plot()",
                            detail = "标注根、顶点与顶点处切线",
                            artifact = plotArtifact(true),
                        ),
                    ),
                ),
                ChatBlock.Segment(
                    id = "demo-seg-3",
                    thinking = ChatThinking(
                        text = "高斯积分用平方换元：记 I = ∫ e^(−x²) dx 从负无穷到正无穷，则 I² = ∬ e^(−(x²+y²)) dxdy；换成极坐标得 ∫₀^(2π) dθ ∫₀^∞ e^(−r²) r dr = 2π · 1/2 = π，所以 I = √π。\n画图部分：抛物线 y = x² − 5x + 6 = (x − 2.5)² − 0.25，开口向上，顶点是 (2.5, −0.25)，与 x 轴交于 (2, 0) 和 (3, 0)。用 numpy 画曲线并标出两个根。",
                        durationMs = 12_000L,
                    ),
                    reply = ChatReply(
                        text = md(
                            """
                            **求根**

                            用求根公式（等价于因式分解 (x − 2)(x − 3) = 0）：

                            §§
                            x = \frac{5 \pm \sqrt{25 - 24}}{2} = \frac{5 \pm 1}{2}
                            §§

                            所以两个根是 `x₁ = 2`、`x₂ = 3`；抛物线开口向上，顶点在 `(2.5, −0.25)`。

                            **高斯积分**

                            记 §I = \int_{-\infty}^{\infty} e^{-x^2}\,\mathrm{d}x§，平方后换成极坐标：

                            §§
                            \int_{-\infty}^{\infty} e^{-x^2}\,\mathrm{d}x = \sqrt{\pi}
                            §§

                            极坐标下 §I^2 = 2\pi \cdot \frac{1}{2} = \pi§，开方取正值即得 §I = \sqrt{\pi}§。

                            **画图**

                            ```python
                            import numpy as np
                            import matplotlib.pyplot as plt

                            x = np.linspace(0.5, 4.5, 400)
                            y = x**2 - 5*x + 6
                            plt.plot(x, y)
                            plt.scatter([2, 3], [0, 0])
                            plt.axhline(0, linewidth=0.8)
                            plt.show()
                            ```

                            - 根：`(2, 0)` 与 `(3, 0)`
                            - 顶点：`(2.5, −0.25)`
                            - 开口方向：向上
                            """.trimIndent(),
                        ),
                        kind = ChatReplyKind.Final,
                    ),
                ),
            ),
        ),
        ChatMessage(
            id = "demo-user-2",
            role = ChatRole.User,
            text = "再看一个三维圆柱、平面三角形、一个统计图和一张真值表。",
        ),
        ChatMessage(
            id = "demo-assistant-2",
            role = ChatRole.Assistant,
            model = "演示模型",
            processMs = 14_000L,
            blocks = listOf(
                ChatBlock.Segment(
                    id = "demo-seg-4",
                    thinking = ChatThinking(
                        text = "这一轮同时调用立体几何、平面几何、数据图表与离散数学四个工具：圆柱半径 1.5、高 3；三角形取直角边 4 和 3；销量三个月分别为 12、15、9；逻辑式 (p ∧ q) → p 是重言式。\n所有结果都会以卡片形式附在回复后面，点击任意卡片进入全屏交互画布。",
                        durationMs = 6_000L,
                    ),
                    reply = ChatReply(
                        text = "我并行计算这四个图形与数据结果，并把它们放在可交互卡片里。",
                        kind = ChatReplyKind.Intermediate,
                    ),
                ),
                ChatBlock.Operations(
                    id = "demo-ops-3",
                    durationMs = 8_000L,
                    items = listOf(
                        ChatOp(
                            id = "demo-op-6",
                            kind = ChatOpKind.Tool,
                            name = "立体几何 · solid()",
                            detail = "圆柱 radius=1.5, height=3",
                            artifact = solidArtifact(),
                        ),
                        ChatOp(
                            id = "demo-op-7",
                            kind = ChatOpKind.Tool,
                            name = "平面几何 · geometry2d()",
                            detail = "三角形 (0,0)、(4,0)、(0,3)",
                            artifact = geometryArtifact(),
                        ),
                        ChatOp(
                            id = "demo-op-8",
                            kind = ChatOpKind.Tool,
                            name = "数据图表 · data_chart()",
                            detail = "柱状图：一月 12、二月 15、三月 9",
                            artifact = chartArtifact(),
                        ),
                        ChatOp(
                            id = "demo-op-9",
                            kind = ChatOpKind.Tool,
                            name = "数理逻辑 · truth_table()",
                            detail = "(p and q) -> p",
                            artifact = truthTableArtifact(),
                        ),
                    ),
                ),
                ChatBlock.Segment(
                    id = "demo-seg-5",
                    thinking = ChatThinking(
                        text = "四个结果都通过了各自的内在校验：圆柱的体积与表面积由网格积分回代校验；三角形面积 6、周长 12；柱状图最大值为三月 15；真值表四行全为真，是重言式。",
                        durationMs = 3_000L,
                    ),
                    reply = ChatReply(
                        text = md(
                            """
                            **圆柱**：底面半径 §r = 1.5§，高 §h = 3§，体积 §V = \pi r^2 h = 6.75\pi \approx 21.21§，表面积 §S = 2\pi r^2 + 2\pi r h = 13.5\pi \approx 42.41§。

                            **三角形**：三边为 3、4、5 的直角三角形，面积 `6`，周长 `12`，外接圆半径 `2.5`，内切圆半径 `1`。

                            **柱状图**：三月销量最高（`15`），一月最低（`9`），三个月平均 `12`。

                            **真值表**：`(p ∧ q) → p` 在全部 4 种赋值下都为真，是重言式。

                            点击下方任意卡片，可以进入全屏画布旋转圆柱、缩放三角形、查看图表或完整真值表。
                            """.trimIndent(),
                        ),
                        kind = ChatReplyKind.Final,
                    ),
                ),
            ),
        ),
    )
}

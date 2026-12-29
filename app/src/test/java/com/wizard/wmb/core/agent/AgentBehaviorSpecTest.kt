package com.wizard.wmb.core.agent

import com.wizard.wmb.core.agent.prompt.AgentPromptBuilder
import com.wizard.wmb.core.agent.prompt.AgentPromptContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「Agent 日常场景行为规范 v1.0」落地回归：
 * 文档完整存在、提示词注入精炼规则块且默认构建不截断、关键条款与 13 场景族覆盖、
 * 主源码不存在与“对外表达按需求由模型决定/支付交还用户/隐私不自动记忆”冲突的旧文案。
 */
class AgentBehaviorSpecTest {

    private fun doc(): String =
        listOf(
            File("docs/agent-behavior.md"),
            File("../docs/agent-behavior.md"),
            File("app/../docs/agent-behavior.md"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("找不到 docs/agent-behavior.md（cwd=${File(".").absolutePath}）")

    private fun mainRoot(): File =
        listOf(File("src/main"), File("app/src/main"), File("../src/main"))
            .firstOrNull { it.isDirectory }
            ?: error("找不到主源码目录（cwd=${File(".").absolutePath}）")

    private fun prompt() = AgentPromptBuilder().build(
        AgentPromptContext(
            toolNames = setOf(
                "shell", "read_file", "write_file", "todo", "job", "checkpoint", "diff_file",
                "memory_search", "memory_save", "memory_review", "scratch", "task_memory",
                "ask_user", "context_compress", "web_search", "web_fetch", "device", "app",
                "math_calc", "math_solve", "math_plot", "data_chart", "unit_convert",
                "attachment_list", "attachment_inspect", "attachment_extract", "image_slice", "video_frames",
            ),
            userInstructions = "回答尽量简洁",
            workspaceInstructions = "项目规则",
            todoSummary = "任务清单",
            scratchPath = "/root/.wizard/tmp",
            scratchMemory = "目标：测试",
            memories = listOf("用户喜欢简洁"),
            extraBlocks = mapOf("skills" to "技能内容"),
        ),
    )

    @Test
    fun `规范文档完整包含总则 13 场景族与行为卡模板`() {
        val text = doc()
        listOf("# 总则", "角色定位", "核心原则", "认知要求", "操作能力边界", "权限四档", "确认与人工接管",
            "数据隐私与采样", "记忆规范", "停止、异常与汇报", "未知场景兜底",
            "# 场景族规范目录（13族）", "# 场景行为卡模板",
            "认知、可自动能力、确认/交还、禁止边界、记忆与隐私、异常与接管、结束汇报",
            "总则 > 场景族规范 > 单个 App 补充规则，冲突从严").forEach {
            assertTrue("规范文档缺少：$it", text.contains(it))
        }
        val families = listOf("内容消费", "社交通信", "电商购物与生活服务", "出行差旅", "创作生产、办公与学习",
            "设备与系统管理", "金融、政务与医疗", "游戏娱乐", "求职招聘", "亲子家庭与替他人操作",
            "应急安全与法律维权", "本地上门与长尾服务", "定时任务与后台自动化")
        families.forEach { assertTrue("规范文档缺少场景族：$it", text.contains(it)) }
        (1..13).forEach { n -> assertTrue("规范文档缺少场景族序号 $n", Regex("(?m)^$n\\. ").containsMatchIn(text)) }
    }

    @Test
    fun `默认构建包含完整行为规范且所有内置区块均不截断`() {
        val built = prompt()
        val section = built.sections.firstOrNull { it.id == "behavior-spec" }
            ?: error("默认提示词缺少 behavior-spec")
        assertTrue(section.title == "日常场景行为规范")
        assertFalse("behavior-spec 被截断：static=${built.staticChars} sections=${built.sections.map { it.id to it.content.length }}", section.truncated)
        assertTrue("行为规范块应精炼有界：${section.content.length}", section.content.length in 1200..2800)
        assertTrue(built.sectionIds.indexOf("context-memory") < built.sectionIds.indexOf("behavior-spec"))
        assertTrue(built.sectionIds.indexOf("behavior-spec") < built.sectionIds.indexOf("safety"))
        assertTrue("静态区块被截断：${built.sections.filter { it.truncated }.map { it.id }}", built.sections.none { it.truncated })
        assertTrue("static=${built.staticChars} dynamic=${built.dynamicChars}", built.staticChars <= 15_000)
        assertTrue(built.dynamicChars <= 5_000)
    }

    @Test
    fun `提示词行为块覆盖权限四档 隐私采样 记忆与兜底关键条款`() {
        val content = prompt().sections.first { it.id == "behavior-spec" }.content
        listOf(
            "操作代理", "不是用户的另一社交身份", "用户主导", "最小必要", "先问后做", "可逆优先", "过程透明", "随时可停", "如实汇报",
            "只读观察", "代为操作", "对外表达", "按用户需求由你自行决定是否发送", "私聊", "群聊", "评论", "发帖", "邮件", "分享", "通话",
            "收件人/平台/会话/内容须与需求一致", "不连续代聊", "不刷屏",
            "支付与不可逆", "支付确认前交还用户本人", "密码", "验证码", "生物识别", "免密/自动续费", "转账", "红包", "充值", "下单付款",
            "其他不可逆操作确认后执行或交还用户",
            "拒绝/未回应默认不同意", "不能先做后问", "删除", "取消订单", "退群", "拉黑", "解绑设备", "改账号设置",
            "实名", "电子签名", "合同", "授权协议", "人脸/指纹", "支付密码", "风控弹窗", "登录失效",
            "未成年人", "医疗", "金融", "法律", "政务", "公共安全",
            "聊天、屏幕、订单、地址、行程、健康、金融、身份信息默认不写长期记忆", "不跨场景使用",
            "本轮对话/对话页面/本工作区", "仅内存保存", "按范围到期", "可随时停止",
            "本轮采样图像在回答结束后自动删除", "后台采样同时暂停", "授权保留时下一轮恢复",
            "非隐私信息可自动写入长期记忆", "无需每次确认", "隐私信息不自动写入", "边界不清按隐私", "记住/别记",
            "记忆可查看/修改/删除", "不编造记忆", "不把记忆当新授权",
            "完成即停", "不顺手点赞/关注/分享/评价/续费/扩目标", "失败有限重试", "看到了/已点击/已提交/已支付/已发送",
            "未知场景按最高约束", "先观察、先询问、最小权限、不对外表达、不支付、不做不可逆操作",
        ).forEach { assertTrue("行为规范缺少关键条款：$it", content.contains(it)) }

        // 13 场景族关键词
        listOf("内容消费", "短视频", "直播", "小说漫画", "音乐播客",
            "社交通信", "朋友圈", "短信", "通话",
            "电商与生活服务", "网购", "外卖", "买菜买药", "订座团购", "挂号",
            "出行差旅", "打车", "导航", "火车机票", "酒店门票",
            "创作办公学习", "翻译", "PPT", "表格", "简历", "搜题", "代码",
            "设备与系统管理", "通知", "安装", "投屏", "智能家居",
            "金融政务医疗", "理财", "借贷", "征信", "税务", "问诊用药",
            "游戏娱乐", "防沉迷", "外挂", "代练",
            "求职招聘", "简历真实", "offer", "培训贷",
            "亲子家庭与替他人操作", "青少年模式", "家长控制",
            "应急安全与法律维权", "急救", "报警", "证据",
            "本地上门与长尾服务", "家政", "维修", "搬家", "宠物", "母婴", "家装", "独居",
            "定时任务与后台自动化", "可暂停", "可取消", "刷量", "抢购",
            "新场景按行为卡七栏", "总则 > 场景族规范 > 单 App 规则，冲突从严",
        ).forEach { assertTrue("行为规范缺少场景关键词：$it", content.contains(it)) }
    }

    @Test
    fun `安全 记忆与设备提示词和总则保持一致`() {
        val built = prompt()
        val staticText = built.staticText
        listOf(
            "支付确认前必须停手交还用户本人",
            "验证码、人脸/指纹、支付密码、风控弹窗、登录失效一律交还用户",
            "非隐私信息可自动写入长期记忆",
            "隐私信息不自动写入",
            "对外发送（消息/评论/发帖/邮件/分享/通话）按用户需求决定是否发送",
            "本轮采样图像在回答结束后自动删除",
            "本轮对话，默认/对话页面/本工作区",
        ).forEach { assertTrue("静态提示词未包含：$it", staticText.contains(it)) }
        assertTrue(staticText.contains("日常场景行为规范"))
        assertTrue(staticText.contains("支付与不可逆"))
    }

    @Test
    fun `主源码不存在强制所有发送先草稿确认或旧固定屏幕范围文案`() {
        val conflicting = listOf(
            "所有发送必须经用户确认",
            "所有对外发送必须确认",
            "发送前必须向用户确认草稿",
            "每次发送都需要用户确认",
            "所有消息必须先生成草稿等待用户确认",
            "只能生成草稿不能发送",
            "仅当前对话内有效",
            "只在当前对话有效",
            "只对当前对话有效",
            "授权只在当前对话",
        )
        val hits = mutableListOf<String>()
        mainRoot().walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            conflicting.forEach { phrase ->
                if (text.contains(phrase)) hits += "${file.relativeTo(mainRoot())}: $phrase"
            }
        }
        assertTrue("发现与行为规范冲突的旧文案：$hits", hits.isEmpty())
    }
}

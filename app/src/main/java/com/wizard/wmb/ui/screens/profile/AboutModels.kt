package com.wizard.wmb.ui.screens.profile

/** 组件致谢条目 */
internal data class AboutCredit(val title: String, val note: String)

/** 开源与反馈链接条目；URL 必须是 https，避免明文跳转 */
internal data class AboutLink(val title: String, val subtitle: String, val url: String)

/** 功能理念一条：小标题 + 一句解释 */
internal data class AboutPrinciple(val title: String, val note: String)

/**
 * 关于页的全部静态文案与可测试规则（不依赖 Compose / ViewModel）。
 * 只保留品牌、构建信息、组件致谢、隐私合规与开源链接；
 * 不包含节点、线路、内核状态、账号或套餐等运行态/账号信息。
 */
internal object AboutContent {
    const val SLOGAN = "一盒万象 · 随取随用"
    const val INTRO = "把连接、终端、对话与灵感，都收进同一只魔盒。"

    val storyParagraphs = listOf(
        "Wizard MagicBox 是一只装进手机里的万能魔盒：连接、Linux 环境、智能对话与组件生态，都在同一处安静地待命，随取随用。",
        "我们相信工具应当退到幕后：需要时立刻出现，不需要时不打扰。界面里的每一层玻璃、每一段动效，都只为让操作更顺手、更清楚。",
        "魔盒会持续打磨连接体验、本地能力与可组合的组件生态；不收集使用数据，也不做打扰你的推送。",
    )

    val principles = listOf(
        AboutPrinciple("连接透明", "节点、延迟与连接状态按真实来源展示，不粉饰、不隐瞒。"),
        AboutPrinciple("本地优先", "日志、偏好与记忆尽量留在设备私有目录，由你掌握。"),
        AboutPrinciple("可组合", "内核、Linux 环境、字体与对话能力按需组合，各取所需。"),
    )

    val credits = listOf(
        AboutCredit("mihomo", "代理内核，负责协议解析与隧道转发"),
        AboutCredit("haze", "底部胶囊的玻璃材质与折射"),
        AboutCredit("Jetpack Compose · OkHttp", "界面与网络请求"),
        AboutCredit("Alpine Linux · PostgreSQL · pgvector", "Linux 环境与本地记忆库"),
        AboutCredit("开源字体", "思源宋体、霞鹜文楷、得意黑、霞鹜漫黑，均按 SIL OFL 分发，按需下载"),
    )

    val privacyPoints = listOf(
        "不收集使用数据，不含广告与第三方统计",
        "订阅、节点与套餐由你登录的服务方提供，应用只按其接口读写",
        "启动及更新时访问 GitHub 发布页检查版本，内核与字体资源同样从发布页下载",
        "运行日志与崩溃记录仅保存在应用私有目录，可自行导出排查",
    )

    const val LEGAL_NOTE = "请遵守所在地法律法规与所接入服务的条款使用本应用。"

    val links = listOf(
        AboutLink("项目主页", "github.com/Lisir2002/Wizard-box", "https://github.com/Lisir2002/Wizard-box"),
        AboutLink("问题反馈", "遇到问题或想许愿新工具，来提 Issue", "https://github.com/Lisir2002/Wizard-box/issues"),
        AboutLink(
            "开源许可",
            "第三方组件与字体授权说明",
            "https://github.com/Lisir2002/Wizard-box/blob/main/THIRD_PARTY_NOTICES.md",
        ),
    )

    val footerSignature = "© 2026 Wizard MagicBox · 签名 CN=Wizard MagicBox"

    /** 长按复制的版本与构建信息，保持多行可读、字段完整 */
    fun copyText(versionName: String, versionCode: Int, buildStamp: String): String =
        "Wizard MagicBox\n版本号：$versionName\n构建号：$versionCode\n构建时间：$buildStamp"
}

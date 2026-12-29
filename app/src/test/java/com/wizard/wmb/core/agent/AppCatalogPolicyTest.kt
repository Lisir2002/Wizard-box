package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppCatalogPolicyTest {

    private val apps = listOf(
        AppEntry("com.tencent.mm", "微信"),
        AppEntry("com.android.settings", "设置"),
        AppEntry("com.example.wechatlite", "微信分身"),
        AppEntry("com.example.notes", "便签"),
    )

    @Test
    fun `应用列表按名称匹配并排序`() {
        val exact = AppCatalogPolicy.match(apps, "微信")
        assertEquals(listOf("com.tencent.mm", "com.example.wechatlite"), exact.map { it.packageName })
        val byPkg = AppCatalogPolicy.match(apps, "tencent")
        assertEquals(listOf("com.tencent.mm"), byPkg.map { it.packageName })
        val byLabelPrefix = AppCatalogPolicy.match(apps, "设")
        assertEquals(listOf("com.android.settings"), byLabelPrefix.map { it.packageName })
        assertTrue(AppCatalogPolicy.match(apps, "不存在").isEmpty())

        val sorted = AppCatalogPolicy.sortApps(apps.shuffled())
        assertEquals(
            listOf("便签", "设置", "微信", "微信分身").sorted(),
            sorted.map { it.label }.sorted(),
        )
    }

    @Test
    fun `按名称解析打开目标并区分歧义`() {
        val pkg = AppCatalogPolicy.resolve(apps, "com.tencent.mm")
        assertTrue(pkg is AppCatalogPolicy.NameResolution.Exact)
        assertEquals("微信", (pkg as AppCatalogPolicy.NameResolution.Exact).app.label)

        val exact = AppCatalogPolicy.resolve(apps, "设置")
        assertTrue(exact is AppCatalogPolicy.NameResolution.Exact)

        // 名称完全匹配优先于前缀匹配：输入「微信」直接命中微信，不会被「微信分身」干扰
        val exactName = AppCatalogPolicy.resolve(apps, "微信")
        assertTrue(exactName is AppCatalogPolicy.NameResolution.Exact)
        assertEquals("com.tencent.mm", (exactName as AppCatalogPolicy.NameResolution.Exact).app.packageName)

        // 仅前缀匹配且命中多个应用时才要求模型改用包名确认
        val ambiguous = AppCatalogPolicy.resolve(apps, "微")
        assertTrue(ambiguous is AppCatalogPolicy.NameResolution.Ambiguous)
        assertEquals(2, (ambiguous as AppCatalogPolicy.NameResolution.Ambiguous).candidates.size)

        val unique = AppCatalogPolicy.resolve(apps, "便签")
        assertTrue(unique is AppCatalogPolicy.NameResolution.Exact)
        assertEquals("com.example.notes", (unique as AppCatalogPolicy.NameResolution.Exact).app.packageName)

        assertTrue(AppCatalogPolicy.resolve(apps, "短信") is AppCatalogPolicy.NameResolution.NotFound)
        assertTrue(AppCatalogPolicy.resolve(apps, "  ") is AppCatalogPolicy.NameResolution.NotFound)
    }

    @Test
    fun `应用列表输出包含包名名称与启动提示`() {
        val text = AppCatalogPolicy.formatList(apps.take(2), apps.size, limit = 2)
        assertTrue(text.contains("共 4 个"))
        assertTrue(text.contains("显示前 2 个"))
        assertTrue(text.contains("com.tencent.mm\t微信"))
        assertTrue(text.contains("app(action=\"open\""))
    }
}
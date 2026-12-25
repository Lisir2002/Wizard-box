package com.wizard.wmb.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SkillProvisioningTest {

    private fun skill(root: File, name: String, description: String = "测试技能") {
        val dir = File(root, name).apply { mkdirs() }
        File(dir, "SKILL.md").writeText(
            "---\nname: $name\ndescription: $description\nmetadata:\n  version: 1.0.0\n---\n# $name\n\n正文。\n",
        )
    }

    @Test
    fun 预装技能只投放一次且删除后不复活() {
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-skill-seed-${System.nanoTime()}").apply { mkdirs() }
        try {
            val rootfs = File(base, "rootfs").apply { mkdirs() }
            val preload = File(base, "preload").apply { mkdirs() }
            skill(preload, "skill-creator")

            assertEquals(1, SkillProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            val installed = File(rootfs, "var/lib/wizard/skills/skill-creator/SKILL.md")
            assertTrue(installed.isFile)
            assertTrue(File(rootfs, "var/lib/wizard/skills/.seeded").readText().contains("skill-creator"))

            // 用户修改或删除预装技能后，重启不覆盖、不复活
            val custom = "---\nname: skill-creator\ndescription: 用户自定义\n---\n\n自定义正文\n"
            installed.writeText(custom)
            assertEquals(0, SkillProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertEquals(custom, installed.readText())
            installed.parentFile?.deleteRecursively()
            assertEquals(0, SkillProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertFalse(installed.exists())

            // 后续新增的预置技能仍会投放
            skill(preload, "second-skill")
            assertEquals(1, SkillProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertTrue(File(rootfs, "var/lib/wizard/skills/second-skill/SKILL.md").isFile)
            assertFalse(installed.exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 已有同名用户技能时不覆盖并记为已投放() {
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-skill-existing-${System.nanoTime()}").apply { mkdirs() }
        try {
            val rootfs = File(base, "rootfs").apply { mkdirs() }
            val preload = File(base, "preload").apply { mkdirs() }
            skill(preload, "skill-creator", "预置版本")
            val target = File(rootfs, "var/lib/wizard/skills/skill-creator").apply { mkdirs() }
            File(target, "SKILL.md").writeText("---\nname: skill-creator\ndescription: 用户已有\n---\n\n已有正文\n")

            assertEquals(0, SkillProvisioning.seedPreloadedFromDirectory(preload, rootfs))
            assertTrue(File(target, "SKILL.md").readText().contains("用户已有"))
            assertTrue(File(rootfs, "var/lib/wizard/skills/.seeded").readText().contains("skill-creator"))
        } finally {
            base.deleteRecursively()
        }
    }
}
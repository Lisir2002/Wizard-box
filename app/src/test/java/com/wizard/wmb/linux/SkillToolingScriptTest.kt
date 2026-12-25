package com.wizard.wmb.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillToolingScriptTest {

    private fun script(): File = listOf(
        File("src/main/assets/skills/wmb-skill"),
        File("app/src/main/assets/skills/wmb-skill"),
    ).first { it.isFile }

    private fun writeSkill(dir: File, name: String, description: String = "演示技能描述") {
        dir.mkdirs()
        File(dir, "SKILL.md").writeText(
            "---\nname: $name\ndescription: >-\n  $description\nmetadata:\n  version: 1.2.3\n---\n\n# $name\n\n正文步骤。\n",
        )
    }

    private fun run(env: Map<String, String>, vararg args: String): Pair<Int, String> {
        val command = mutableListOf("/bin/sh", script().absolutePath)
        command.addAll(args)
        val process = ProcessBuilder(command)
            .apply { environment().putAll(env) }
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output
    }

    @Test
    fun 安装列表工作区覆盖打包与移除() {
        assumeTrue(File("/bin/sh").isFile)
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-skill-tool-${System.nanoTime()}").apply { mkdirs() }
        try {
            val global = File(base, "global")
            val workspace = File(base, "workspace")
            val env = mapOf(
                "WIZARD_GLOBAL_SKILLS" to global.absolutePath,
                "WIZARD_WORKSPACE_SKILLS" to workspace.absolutePath,
            )
            val staging = File(workspace, ".staging/demo")
            writeSkill(staging, "demo")

            val (validateCode, validateOut) = run(env, "validate", staging.absolutePath)
            assertEquals(validateOut, 0, validateCode)
            assertTrue(validateOut.contains("OK\tdemo\t1.2.3"))

            val (installCode, installOut) = run(env, "install", staging.absolutePath)
            assertEquals(installOut, 0, installCode)
            assertTrue(File(global, "demo/SKILL.md").isFile)

            val (listCode, listOut) = run(env, "list")
            assertEquals(listOut, 0, listCode)
            assertTrue(listOut.contains("demo\tglobal\t1.2.3"))
            assertTrue(listOut.contains("演示技能描述"))

            val (jsonCode, jsonOut) = run(env, "list", "--json")
            assertEquals(jsonOut, 0, jsonCode)
            assertTrue(jsonOut.contains("\"scope\":\"global\""))
            assertTrue(jsonOut.contains("\"version\":\"1.2.3\""))

            val (shadowCode, _) = run(env, "install", staging.absolutePath, "--scope", "workspace")
            assertTrue("工作区覆盖全局需要 --force", shadowCode != 0)
            val (workspaceCode, _) = run(env, "install", staging.absolutePath, "--scope", "workspace", "--force")
            assertEquals(0, workspaceCode)

            val (_, effectiveOut) = run(env, "list")
            assertTrue(effectiveOut.contains("demo\tworkspace\t1.2.3"))
            assertFalse(effectiveOut.contains("demo\tglobal"))
            val (_, allOut) = run(env, "list", "--all")
            assertTrue(allOut.contains("demo\tglobal\t1.2.3\tshadowed"))
            assertTrue(allOut.contains("demo\tworkspace\t1.2.3\teffective"))

            val archive = File(base, "demo-backup.skill")
            val (packCode, packOut) = run(env, "pack", "demo", archive.absolutePath)
            assertEquals(packOut, 0, packCode)
            assertTrue(archive.isFile)

            val global2 = File(base, "global2")
            val workspace2 = File(base, "workspace2")
            val env2 = mapOf(
                "WIZARD_GLOBAL_SKILLS" to global2.absolutePath,
                "WIZARD_WORKSPACE_SKILLS" to workspace2.absolutePath,
            )
            val (reinstallCode, reinstallOut) = run(env2, "install", archive.absolutePath)
            assertEquals(reinstallOut, 0, reinstallCode)
            assertTrue(File(global2, "demo/SKILL.md").isFile)

            val (removeCode, _) = run(env, "remove", "demo")
            assertEquals(0, removeCode)
            assertFalse(File(workspace, "demo").exists())
            assertTrue(File(global, "demo/SKILL.md").isFile)
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 拒绝包含路径穿越的zip包() {
        assumeTrue(File("/bin/sh").isFile)
        val base = File(System.getProperty("java.io.tmpdir"), "wizard-skill-evil-${System.nanoTime()}").apply { mkdirs() }
        try {
            val archive = File(base, "evil.zip")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("../evil/SKILL.md"))
                zip.write("---\nname: evil\ndescription: bad\n---\n\nbad\n".toByteArray())
                zip.closeEntry()
            }
            val env = mapOf(
                "WIZARD_GLOBAL_SKILLS" to File(base, "global").absolutePath,
                "WIZARD_WORKSPACE_SKILLS" to File(base, "workspace").absolutePath,
            )
            val (code, output) = run(env, "validate", archive.absolutePath)
            assertTrue(output, code != 0)
            assertTrue(output.contains(".."))
            assertFalse(File(base, "evil").exists())
            assertFalse(File(base, "global/evil").exists())
        } finally {
            base.deleteRecursively()
        }
    }
}
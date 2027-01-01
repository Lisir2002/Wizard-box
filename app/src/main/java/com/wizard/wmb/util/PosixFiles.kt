package com.wizard.wmb.util

import android.annotation.SuppressLint
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * Android 7（API 24/25）没有 java.nio.file，这里把跨版本需要的少量 POSIX 文件操作收口。
 *
 * JVM 单测（SDK_INT 默认为 0）与 Android 8.0+ 走 NIO；Android 7 走 android.system.Os。
 * NIO 实现单独放在 object 中，只有真正走 NIO 分支时才会被类加载。
 */
internal object PosixFiles {
    private val useNio: Boolean = Build.VERSION.SDK_INT == 0 || Build.VERSION.SDK_INT >= 26

    fun isSymbolicLink(file: File): Boolean =
        if (useNio) NioOps.isSymbolicLink(file) else OsOps.isSymbolicLink(file)

    fun readSymbolicLink(file: File): String? =
        if (useNio) NioOps.readSymbolicLink(file) else OsOps.readSymbolicLink(file)

    fun isDirectoryNoFollow(file: File): Boolean =
        if (useNio) NioOps.isDirectoryNoFollow(file) else OsOps.isDirectoryNoFollow(file)

    fun deleteIfExists(file: File): Boolean =
        if (useNio) NioOps.deleteIfExists(file) else OsOps.deleteIfExists(file)

    fun createSymbolicLink(link: File, target: String) {
        if (useNio) NioOps.createSymbolicLink(link, target) else OsOps.createSymbolicLink(link, target)
    }

    fun createLink(link: File, existing: File) {
        if (useNio) NioOps.createLink(link, existing) else OsOps.createLink(link, existing)
    }

    /** 原子替换目标文件；NIO 不支持原子移动时退回普通替换，Android 7 用 POSIX rename 覆盖。 */
    fun renameReplace(source: File, target: File) {
        if (useNio) NioOps.renameReplace(source, target) else OsOps.renameReplace(source, target)
    }

    @SuppressLint("NewApi")
    private object NioOps {
        fun isSymbolicLink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

        fun readSymbolicLink(file: File): String? =
            runCatching { Files.readSymbolicLink(file.toPath()).toString() }.getOrNull()

        fun isDirectoryNoFollow(file: File): Boolean =
            Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)

        fun deleteIfExists(file: File): Boolean = Files.deleteIfExists(file.toPath())

        fun createSymbolicLink(link: File, target: String) {
            Files.createSymbolicLink(link.toPath(), Paths.get(target))
        }

        fun createLink(link: File, existing: File) {
            Files.createLink(link.toPath(), existing.toPath())
        }

        fun renameReplace(source: File, target: File) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private object OsOps {
        fun isSymbolicLink(file: File): Boolean = runCatching {
            val stat = Os.lstat(file.absolutePath)
            OsConstants.S_ISLNK(stat.st_mode)
        }.getOrDefault(false)

        fun readSymbolicLink(file: File): String? =
            runCatching { Os.readlink(file.absolutePath) }.getOrNull()

        fun isDirectoryNoFollow(file: File): Boolean = runCatching {
            val stat = Os.lstat(file.absolutePath)
            OsConstants.S_ISDIR(stat.st_mode)
        }.getOrDefault(false)

        fun deleteIfExists(file: File): Boolean {
            if (!isSymbolicLink(file) && !file.exists()) return false
            return file.delete()
        }

        fun createSymbolicLink(link: File, target: String) {
            Os.symlink(target, link.absolutePath)
        }

        fun createLink(link: File, existing: File) {
            Os.link(existing.absolutePath, link.absolutePath)
        }

        fun renameReplace(source: File, target: File) {
            try {
                Os.rename(source.absolutePath, target.absolutePath)
            } catch (e: Exception) {
                throw IOException("重命名失败：${e.message}", e)
            }
        }
    }
}

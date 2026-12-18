package com.henry.dalapp.storage

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes

/** 回滚本身失败：部分文件可能已被替换，调用方必须如实告知用户。 */
class RestoreIncompleteException(cause: Throwable) : IOException(cause.message, cause)

/**
 * 一组文件写入的两阶段提交：
 * 1. [apply] 先把全部新内容写成同目录临时文件（失败则清理临时文件，目标文件原封不动）；
 * 2. 再把已有目标改名为备份、临时文件改名为目标。中途失败自动回滚已替换的文件。
 * 成功后返回 [Applied]：调用方后续步骤失败时调用 [Applied.rollback]，全部成功时调用 [Applied.finish] 删除备份。
 */
internal class StagedFileWrites {
    private val planned = LinkedHashMap<File, ByteArray>()

    fun put(target: File, bytes: ByteArray) {
        if (Files.isSymbolicLink(target.toPath())) throw IOException("Invalid restore target: $target")
        val file = target.canonicalFile
        if (planned.putIfAbsent(file, bytes) != null) throw IOException("Duplicate restore target: $file")
    }

    // Check the entire plan before creating even a directory or temporary file.
    private fun preflight() {
        val directories = HashSet<File>()
        for (target in planned.keys) {
            var parent = target.parentFile ?: throw IOException("Invalid restore target: $target")
            while (directories.add(parent)) {
                if (parent in planned) throw IOException("Restore target is also a parent directory: $parent")
                val attributes = attributesOf(parent)
                if (attributes != null && !attributes.isDirectory) throw IOException("Not a directory: $parent")
                parent = parent.parentFile ?: break
            }
            existingRegularFile(target)
        }
        for (target in planned.keys) {
            for (artifact in listOf(tempFor(target), backupFor(target))) {
                if (artifact in planned || artifact in directories || attributesOf(artifact) != null) {
                    throw IOException("Restore staging path is already in use: $artifact")
                }
            }
        }
    }

    private fun attributesOf(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun existingRegularFile(file: File): Boolean {
        val attributes = attributesOf(file) ?: return false
        if (!attributes.isRegularFile) throw IOException("Not a regular file: $file")
        return true
    }

    private fun tempFor(target: File) = File(target.parentFile, ".${target.name}.restore-tmp")
    private fun backupFor(target: File) = File(target.parentFile, ".${target.name}.restore-bak")

    fun apply(): Applied {
        preflight()
        val staged = ArrayList<Pair<File, File>>(planned.size)
        try {
            for ((target, bytes) in planned) {
                val parent = target.parentFile ?: throw IOException("Invalid target: $target")
                if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create directory: $parent")
                val temp = tempFor(target)
                Files.newOutputStream(temp.toPath(), CREATE_NEW, WRITE).use { output ->
                    staged += target to temp
                    output.write(bytes)
                }
            }
        } catch (e: Exception) {
            staged.forEach { (_, temp) -> temp.delete() }
            throw e
        }

        val applied = Applied()
        try {
            for ((target, temp) in staged) {
                val backup = if (existingRegularFile(target)) {
                    backupFor(target).also { move(target, it) }
                } else {
                    null
                }
                applied.swapped += Swap(target, backup)
                move(temp, target)
            }
        } catch (e: Exception) {
            staged.forEach { (_, temp) -> temp.delete() }
            applied.rollback(e)
            throw e
        }
        return applied
    }

    internal data class Swap(val target: File, val backup: File?)

    inner class Applied internal constructor() {
        internal val swapped = ArrayList<Swap>()

        /** 恢复所有被替换文件的原内容、删除新建文件；任何一步失败抛 [RestoreIncompleteException]。 */
        fun rollback(cause: Throwable) {
            var failure: Throwable? = null
            for (swap in swapped.asReversed()) {
                try {
                    if (swap.backup != null) {
                        move(swap.backup, swap.target)
                    } else if (swap.target.exists() && !swap.target.delete()) {
                        throw IOException("Cannot delete ${swap.target}")
                    }
                } catch (e: Exception) {
                    failure = failure ?: e
                }
            }
            if (failure != null) throw RestoreIncompleteException(cause).apply { addSuppressed(failure) }
        }

        /** 全部步骤已成功：删除旧内容备份。 */
        fun finish() {
            swapped.forEach { it.backup?.delete() }
        }
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

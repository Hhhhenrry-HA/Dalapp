package com.henry.dalapp.storage

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
        planned[target.canonicalFile] = bytes
    }

    fun apply(): Applied {
        val staged = ArrayList<Pair<File, File>>(planned.size)
        try {
            for ((target, bytes) in planned) {
                val parent = target.parentFile ?: throw IOException("Invalid target: $target")
                if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create directory: $parent")
                val temp = File(parent, ".${target.name}.restore-tmp")
                temp.writeBytes(bytes)
                staged += target to temp
            }
        } catch (e: Exception) {
            staged.forEach { (_, temp) -> temp.delete() }
            throw e
        }

        val applied = Applied()
        try {
            for ((target, temp) in staged) {
                val backup = if (target.exists()) {
                    File(target.parentFile, ".${target.name}.restore-bak").also { move(target, it) }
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

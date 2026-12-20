package com.henry.dalapp.feature.environment

import com.henry.dalapp.env.isFileStagingPath

/**
 * 工作区里单个文件或文件夹的名字：去掉首尾空白，拒绝路径分隔符、`.`/`..` 和内部暂存前缀。
 * 新建与重命名只改名字，位置由当前文件夹决定。
 */
internal fun safeFileName(raw: String): String? {
    val name = raw.trim()
    if (name.isEmpty() || name == "." || name == "..") return null
    if ('/' in name || '\\' in name || name.any { it.code < 0x20 }) return null
    if (isFileStagingPath(name)) return null
    return name
}

/** [dir] 下名为 [name] 的相对路径。 */
internal fun childPath(dir: String, name: String): String = if (dir.isBlank()) name else "${dir.trimEnd('/')}/$name"

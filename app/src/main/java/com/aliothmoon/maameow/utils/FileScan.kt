package com.aliothmoon.maameow.utils

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** [path] 相对扫描根，分隔符统一为 / */
class FileStat(val path: String, val size: Long, val mtime: Long)

/** 递归列出普通文件，每个文件只 stat 一次（外置存储走 FUSE，逐个 length/lastModified 很贵）；不跟符号链接 */
fun scanFiles(root: File): List<FileStat> {
    if (!root.isDirectory) return emptyList()
    val base = root.toPath()
    val out = ArrayList<FileStat>()
    Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (attrs.isRegularFile) {
                val rel = base.relativize(file).toString().replace(File.separatorChar, '/')
                out += FileStat(rel, attrs.size(), attrs.lastModifiedTime().toMillis())
            }
            return FileVisitResult.CONTINUE
        }

        // 遍历途中被删的文件或目录跳过
        override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE

        override fun postVisitDirectory(dir: Path, exc: IOException?) = FileVisitResult.CONTINUE
    })
    return out
}

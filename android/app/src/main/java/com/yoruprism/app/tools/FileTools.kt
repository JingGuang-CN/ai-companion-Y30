package com.yoruprism.app.tools

import android.content.Context
import com.yoruprism.app.data.YoruPrismParams
import java.io.File

object FileTools {

    private fun readLimit(context: Context): Int = YoruPrismParams.int(context, YoruPrismParams.FILE_READ_CHARS)

    private fun resolve(context: Context, raw: String): File {
        var p = raw.trim()
        if (p.startsWith("~/") || p == "~") {
            p = context.filesDir.parentFile?.absolutePath + p.removePrefix("~")
        }
        val f = File(p)
        if (f.isAbsolute) return f
        return File("/sdcard", p)
    }

    fun read(context: Context, rawPath: String, maxCharsArg: Int = 0): String {
        if (rawPath.isBlank()) return "（缺少 path 参数）"
        val f = resolve(context, rawPath)
        if (!f.exists()) return "（文件不存在：${f.absolutePath}）"
        if (f.isDirectory) {
            val children = runCatching { f.list()?.take(100) }.getOrNull()
            return if (children.isNullOrEmpty()) {
                "（目录：${f.absolutePath}，为空）"
            } else {
                "（${f.absolutePath} 是目录，共 ${f.list()?.size ?: 0} 项，前 100 项：）\n" +
                    children.joinToString("\n") { c -> if (File(f, c).isDirectory) "$c/" else c }
            }
        }
        if (!f.canRead()) return "（无权限读取：${f.absolutePath}）"
        if (f.length() > 8L * 1024 * 1024) {
            return "（文件太大：${f.length() / 1024} KB，超过单次读取上限 8 MB。请用 head/tail 思路换其他工具分段读）"
        }
        val bytes = runCatching { f.readBytes() }.getOrElse { return "（读取失败：${it.message}）" }
        if (bytes.any { it == 0.toByte() }) {
            return "（这是二进制文件：${f.absolutePath}，${f.length()} 字节。不返回内容，避免污染上下文；如需处理请告知用户）"
        }
        val limit = if (maxCharsArg > 0) minOf(maxCharsArg, readLimit(context)) else readLimit(context)
        val text = String(bytes, Charsets.UTF_8)
        return if (text.length > limit) {
            text.take(limit) + "\n（已截断：全文 ${text.length} 字，只返回前 $limit 字）"
        } else {
            text
        }
    }

    fun write(context: Context, rawPath: String, content: String, append: Boolean = false): String {
        if (rawPath.isBlank()) return "（缺少 path 参数）"
        val f = resolve(context, rawPath)
        if (f.isDirectory) return "（目标是一个目录，不能当文件写：${f.absolutePath}）"
        val parent = f.parentFile
        if (parent != null && !parent.exists()) {
            val ok = parent.mkdirs()
            if (!ok && !parent.exists()) return "（无法创建父目录：${parent.absolutePath}）"
        }
        return try {
            if (append) {
                f.appendText(content, Charsets.UTF_8)
            } else {
                val tmp = File(parent, f.name + ".yoruprismtmp")
                tmp.writeText(content, Charsets.UTF_8)
                if (parent != null && f.exists() && !tmp.renameTo(f)) {
                    f.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            }
            val verb = if (append) "追加写入" else "写入"
            "（已${verb}：${f.absolutePath}，共 ${f.length()} 字节）"
        } catch (e: SecurityException) {
            "（无权限写入 ${f.absolutePath}：${e.message}。外部存储需要到系统授予「所有文件访问权限」，系统目录需要 root）"
        } catch (e: Exception) {
            "（写入失败：${e.message}）"
        }
    }

    fun delete(context: Context, rawPath: String): String {
        if (rawPath.isBlank()) return "（缺少 path 参数）"
        val f = resolve(context, rawPath)
        if (!f.exists()) return "（文件不存在：${f.absolutePath}）"
        val abs = f.absolutePath.trimEnd('/')
        val dangerous = listOf("/", "", "/sdcard", "/storage", "/storage/emulated", "/storage/emulated/0",
            "/data", "/system", "/vendor", "/proc", "/sys", "/mnt")
        if (dangerous.contains(abs)) {
            return "（拒绝删除：${abs} 是根目录/存储根/系统目录，删除会清空全机数据。请让用户指定具体文件）"
        }
        return try {
            if (f.isDirectory) {
                val count = runCatching { f.walkTopDown().count() }.getOrDefault(0)
                val ok = f.deleteRecursively()
                if (ok) "（已删除目录：${f.absolutePath}，含 $count 项）"
                else "（目录部分未能删除：${f.absolutePath}，如被系统保护或无权限）"
            } else {
                val ok = f.delete()
                if (ok) "（已删除文件：${f.absolutePath}）"
                else "（删除失败：${f.absolutePath}，可能无权限——系统文件需要 root，外部存储需要「所有文件访问权限」）"
            }
        } catch (e: SecurityException) {
            "（无权限删除：${e.message}）"
        } catch (e: Exception) {
            "（删除失败：${e.message}）"
        }
    }
}

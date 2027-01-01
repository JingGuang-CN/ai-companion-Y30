package com.y30.app.tools

import android.content.Context
import com.y30.app.data.Y30Params
import java.io.File

/**
 * 「文件工具」：读 / 写 / 删除本机文件，供 AI 直接操作用户的文件。
 *
 * 为什么单列而不是让 AI 拼 `cat >` / `rm -rf`：
 * - 拼 shell 命令有三个真实风险：①命令注入（文件名里带引号或 `;`）；②误把二进制当文本灌给模型；
 *   ③删除时不校验路径，一条手滑 `rm -rf` 就能把目录清空。这里全部改成显式的文件 API，风险可收敛。
 * - 写文件顺手做「父目录自动创建 + 临时文件原子替换」，避免半截文件；删文件先算清删除范围再删。
 *
 * 可写范围（如实边界）：
 * - 外部存储（/sdcard 等）：需要 MANAGE_EXTERNAL_STORAGE（已声明，需用户到系统页开启）；
 * - 应用私有目录（/data/data/com.y30.app/…）：始终可写，但普通用户不容易找到，故不作为默认目标。
 * 其余系统目录（如 /system）未 root 时写不进去，会如实报 errno，不做伪装。
 */
object FileTools {

    /** 读文件时单次最多返回多少字（「设置 → 参数调整」）。 */
    private fun readLimit(context: Context): Int = Y30Params.int(context, Y30Params.FILE_READ_CHARS)

    /** 解析用户给的路径：支持 `~/`、`/sdcard` 简写、相对路径补成外部存储根。 */
    private fun resolve(context: Context, raw: String): File {
        var p = raw.trim()
        if (p.startsWith("~/") || p == "~") {
            p = context.filesDir.parentFile?.absolutePath + p.removePrefix("~")
        }
        val f = File(p)
        if (f.isAbsolute) return f
        // 相对路径 → 外部存储根（AI 说 "Documents/a.txt" 通常指手机存储 /sdcard）
        return File("/sdcard", p)
    }

    /** 读文件：返回文本（超长截断）；二进制 / 不存在 / 无权限 都返回明确原因。 */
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
        // 二进制判定：含 NUL 字节即视为非文本，不灌给模型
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

    /** 写文件（覆盖或追加）：自动建父目录，覆盖走"临时文件 + 原子替换"。 */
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
                // 原子替换：先写 .tmp 再 rename，避免中途失败留下半截文件
                val tmp = File(parent, f.name + ".y30tmp")
                tmp.writeText(content, Charsets.UTF_8)
                if (parent != null && f.exists() && !tmp.renameTo(f)) {
                    // rename 失败（跨分区等）退回直接覆盖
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

    /** 删除文件 / 目录：递归删除，但拒绝删除危险根路径，并返回真实删除范围。 */
    fun delete(context: Context, rawPath: String): String {
        if (rawPath.isBlank()) return "（缺少 path 参数）"
        val f = resolve(context, rawPath)
        if (!f.exists()) return "（文件不存在：${f.absolutePath}）"
        val abs = f.absolutePath.trimEnd('/')
        // 危险路径护栏：这些目录绝不允许 AI 一键删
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

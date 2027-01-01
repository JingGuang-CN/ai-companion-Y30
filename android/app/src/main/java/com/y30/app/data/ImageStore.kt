package com.y30.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.util.concurrent.ThreadLocalRandom

/**
 * 聊天图片的本地存取。
 *
 * - 图片统一落在 filesDir/images：
 *   完整图 `img_<ts>_<rand>.jpg`，缩略图 `thumb_<ts>_<rand>.jpg`（64×64）。
 * - 完整图最多保留 [MAX_IMAGES] 张，超出自动删除最旧的完整图（连同其缩略图）。
 * - 缩略图用一个小型 LRU 内存缓存，避免滚动反复解码；配合 LazyColumn 视口回收防止内存泄漏。
 */
object ImageStore {
    private const val MAX_IMAGES = 200
    private const val THUMB_SIZE = 64
    private const val MAX_FULL_PX = 1600
    // 内存缩略图缓存：容量固定，超限自动逐出最久，不会无限增长
    private val thumbCache = LruCache<String, Bitmap>(24)

    private fun imagesDir(context: Context): File =
        File(context.filesDir, "images").apply { mkdirs() }

    /**
     * @param protectedPaths 仍被消息引用的图片绝对路径；淘汰旧图时会跳过它们。
     *        多选后一张消息最多 9 张，很快会撞上 [MAX_IMAGES] 上限，
     *        若照旧按时间硬删，历史消息里的图会变成空白、AI 也没法再复查。
     */
    fun saveImage(context: Context, uri: Uri, protectedPaths: Set<String> = emptySet()): String? {
        return try {
            val dir = imagesDir(context)
            val ts = System.currentTimeMillis()
            val rand = ThreadLocalRandom.current().nextInt(1000, 9999)
            val stem = "${ts}_$rand"
            val fullFile = File(dir, "img_$stem.jpg")
            val thumbFile = File(dir, "thumb_$stem.jpg")

            // 把源图降采样到合理尺寸
            val full = decodeWithBounds(context, uri, MAX_FULL_PX, MAX_FULL_PX)
            if (full == null) {
                // 最后兜底：直接用系统解码
                context.contentResolver.openInputStream(uri)?.let {
                    fullFile.outputStream().let { out ->
                        it.copyTo(out)
                    }
                }
            } else {
                fullFile.outputStream().use { out -> full.compress(Bitmap.CompressFormat.JPEG, 88, out) }
                val thumb = Bitmap.createScaledBitmap(full, THUMB_SIZE, THUMB_SIZE, true)
                thumbFile.outputStream().use { out -> thumb.compress(Bitmap.CompressFormat.JPEG, 85, out) }
                thumb.recycle()
                full.recycle()
            }

            enforceCap(dir, protectedPaths)
            fullFile.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    fun thumbOf(fullPath: String): String {
        val file = File(fullPath)
        val name = file.name.removePrefix("img_")
        return File(file.parentFile ?: File("images"), "thumb_$name").absolutePath
    }

    fun deleteImage(fullPath: String) {
        if (fullPath.isBlank()) return
        File(fullPath).delete()
        File(thumbOf(fullPath)).delete()
        thumbCache.remove(fullPath)
    }

    /** 当前已保存的完整图片张数。 */
    fun imageCount(context: Context): Int {
        val dir = imagesDir(context)
        return dir.listFiles { f -> f.name.startsWith("img_") }?.size ?: 0
    }

    /** 清空全部图片（含缩略图）与内存缓存，返回删除的文件数。 */
    fun clearImages(context: Context): Int {
        thumbCache.evictAll()
        val dir = imagesDir(context)
        val files = dir.listFiles() ?: return 0
        var removed = 0
        for (f in files) {
            if (f.isFile && (f.name.startsWith("img_") || f.name.startsWith("thumb_"))) {
                f.delete()
                removed++
            }
        }
        return removed
    }

    private fun enforceCap(dir: File, protectedPaths: Set<String>) {
        val full = dir.listFiles { f -> f.name.startsWith("img_") }
            ?.sortedByDescending { it.lastModified() } ?: return
        if (full.size <= MAX_IMAGES) return
        // 从最旧开始删，跳过仍被消息引用的图。全部都被引用时就不删：
        // 宁可多占一点存储，也不能让历史消息的图和 AI 的复查索引凭空失效。
        var count = full.size
        for (old in full.asReversed()) {
            if (count <= MAX_IMAGES) break
            if (old.absolutePath in protectedPaths) continue
            File(dir, "thumb_" + old.name.removePrefix("img_")).delete()
            if (old.delete()) count--
        }
    }

    /** 解码缩略图（带内存缓存）。 */
    fun loadThumb(context: Context, fullPath: String): Bitmap? {
        thumbCache.get(fullPath)?.let { return it }
        val bmp = decodeSampledFromFile(thumbOf(fullPath), THUMB_SIZE, THUMB_SIZE)
        if (bmp != null) thumbCache.put(fullPath, bmp)
        return bmp
    }

    /** 解码完整图（预览用），按需降采样。 */
    fun loadFull(context: Context, fullPath: String, reqW: Int, reqH: Int): Bitmap? =
        decodeSampledFromFile(fullPath, reqW, reqH)

    /**
     * 把本地图片压成「最长边不超过 [maxPx]」的 JPEG，再 base64 编码（不含 dataURL 前缀）。
     * 供「图片识别」以 `data:image/jpeg;base64,...` 形式发给视觉模型；失败返回 null。
     * 压图是必要的：手机原图动辄几 MB，直接 base64 会让请求体过大、被网关拒绝。
     */
    fun toJpegBase64(path: String, maxPx: Int = 1024, quality: Int = 80): String? {
        return try {
            val decoded = decodeSampledFromFile(path, maxPx, maxPx) ?: return null
            val scaled = scaleDownTo(decoded, maxPx)
            val bos = java.io.ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    /** 等比缩放到最长边 = [maxPx]；本来就够小则原样返回（不复制）。 */
    private fun scaleDownTo(bmp: Bitmap, maxPx: Int): Bitmap {
        val longSide = maxOf(bmp.width, bmp.height)
        if (longSide <= maxPx) return bmp
        val ratio = maxPx.toFloat() / longSide
        return Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * ratio).toInt().coerceAtLeast(1),
            (bmp.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    // ===== 带 inJustDecodeBounds 的降采样 =====

    private fun decodeWithBounds(context: Context, uri: Uri, reqW: Int, reqH: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample >= reqW && bounds.outHeight / sample >= reqH) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeSampledFromFile(path: String, reqW: Int, reqH: Int): Bitmap? {
        return try {
            val f = File(path)
            if (!f.exists() || f.length() == 0L) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample >= reqW && bounds.outHeight / sample >= reqH) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(path, opts)
        } catch (_: Exception) {
            null
        }
    }
}
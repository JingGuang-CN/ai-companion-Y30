package com.yoruprism.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.util.concurrent.ThreadLocalRandom

object ImageStore {
    private const val MAX_IMAGES = 200
    private const val THUMB_SIZE = 64
    private const val MAX_FULL_PX = 1600
    private val thumbCache = LruCache<String, Bitmap>(24)

    private fun imagesDir(context: Context): File =
        File(context.filesDir, "images").apply { mkdirs() }

    fun saveImage(context: Context, uri: Uri, protectedPaths: Set<String> = emptySet()): String? {
        return try {
            val dir = imagesDir(context)
            val ts = System.currentTimeMillis()
            val rand = ThreadLocalRandom.current().nextInt(1000, 9999)
            val stem = "${ts}_$rand"
            val fullFile = File(dir, "img_$stem.jpg")
            val thumbFile = File(dir, "thumb_$stem.jpg")

            val full = decodeWithBounds(context, uri, MAX_FULL_PX, MAX_FULL_PX)
            if (full == null) {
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

    fun imageCount(context: Context): Int {
        val dir = imagesDir(context)
        return dir.listFiles { f -> f.name.startsWith("img_") }?.size ?: 0
    }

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
        var count = full.size
        for (old in full.asReversed()) {
            if (count <= MAX_IMAGES) break
            if (old.absolutePath in protectedPaths) continue
            File(dir, "thumb_" + old.name.removePrefix("img_")).delete()
            if (old.delete()) count--
        }
    }

    fun loadThumb(context: Context, fullPath: String): Bitmap? {
        thumbCache.get(fullPath)?.let { return it }
        val bmp = decodeSampledFromFile(thumbOf(fullPath), THUMB_SIZE, THUMB_SIZE)
        if (bmp != null) thumbCache.put(fullPath, bmp)
        return bmp
    }

    fun loadFull(context: Context, fullPath: String, reqW: Int, reqH: Int): Bitmap? =
        decodeSampledFromFile(fullPath, reqW, reqH)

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

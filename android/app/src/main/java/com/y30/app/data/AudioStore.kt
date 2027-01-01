package com.y30.app.data

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ThreadLocalRandom

/**
 * 聊天语音消息（AI 单方输出）的本地存取。
 *
 * - 语音统一落在 filesDir/audio：`tts_<ts>_<rand>.wav`。
 * - 文件是 mono / 16-bit 小端 PCM 外补 RIFF/WAV 头的标准 wav，可直接用 MediaPlayer 播放。
 * - 最多保留 [MAX_AUDIO] 个，超出自动删除最旧的。
 * - 模式对齐 [ImageStore]（含 cap 语义）：被 cap 删掉的文件对应的历史消息点开为空，不额外跨表清理。
 */
object AudioStore {
    // 用户指定：历史语音最多保留 100 条
    private const val MAX_AUDIO = 100

    private fun audioDir(context: Context): File =
        File(context.filesDir, "audio").apply { mkdirs() }

    /**
     * 保存一段 mono/16bit 小端 PCM 为标准 wav。
     * @return 完整 wav 文件绝对路径；失败返回 null。
     */
    fun savePcmWav(context: Context, pcmBytes: ByteArray, sampleRate: Int): String? {
        if (pcmBytes.isEmpty()) return null
        return try {
            val dir = audioDir(context)
            val ts = System.currentTimeMillis()
            val rand = ThreadLocalRandom.current().nextInt(1000, 9999)
            val file = File(dir, "tts_${ts}_$rand.wav")
            writeWav(file, pcmBytes, sampleRate, 1)
            enforceCap(dir)
            file.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    /** 写入 WAV（RIFF）文件：mono/16bit 小端 + 可选 header text(comment)。 */
    private fun writeWav(file: File, pcm: ByteArray, sampleRate: Int, channels: Int, comment: String? = null) {
        val bytesPerSample = 2
        val byteRate = sampleRate * channels * bytesPerSample
        val blockAlign = channels * bytesPerSample
        val dataLen = pcm.size

        // 预留 comment chunk（若提供），用于旁注，播放器忽略即可
        val commentBytes = comment?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val extra = if (commentBytes.isNotEmpty()) 8 + (commentBytes.size + 1 + 1) else 0

        RandomAccessFile(file, "rw").use { raf ->
            raf.write("RIFF".toByteArray(Charsets.US_ASCII))
            raf.write(intLE(4 + (8 + 16 + extra) + dataLen))
            raf.write("WAVE".toByteArray(Charsets.US_ASCII))
            raf.write("fmt ".toByteArray(Charsets.US_ASCII))
            raf.write(intLE(16))                                  // fmt chunk size
            raf.write(shortLE(1))                                 // PCM
            raf.write(shortLE(channels))
            raf.write(intLE(sampleRate))
            raf.write(intLE(byteRate))
            raf.write(shortLE(blockAlign))
            raf.write(shortLE(16))                                // bits per sample

            if (commentBytes.isNotEmpty()) {
                raf.write("list".toByteArray(Charsets.US_ASCII))
                raf.write(intLE(4 + commentBytes.size + 1 + 1))   // "INFO" + text + null + padding
                raf.write("INFO".toByteArray(Charsets.US_ASCII))
                raf.write("IART".toByteArray(Charsets.US_ASCII))
                raf.write(intLE(commentBytes.size + 1))
                raf.write(commentBytes)
                raf.write(0)
                if (commentBytes.size % 2 == 0) raf.write(0)      // pad to even
            }

            raf.write("data".toByteArray(Charsets.US_ASCII))
            raf.write(intLE(dataLen))
            val remainder = dataLen % 2
            raf.write(pcm)
            if (remainder != 0) raf.write(0)
        }
    }

    private fun enforceCap(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("tts_") }
            ?.sortedByDescending { it.lastModified() } ?: return
        if (files.size <= MAX_AUDIO) return
        for (old in files.drop(MAX_AUDIO)) old.delete()
    }

    fun deleteAudio(path: String) {
        if (path.isBlank()) return
        File(path).delete()
    }

    /** 当前已保存的语音条数。 */
    fun audioCount(context: Context): Int {
        val dir = audioDir(context)
        return dir.listFiles { f -> f.name.startsWith("tts_") }?.size ?: 0
    }

    /** 清空全部语音文件，返回删除的文件数。 */
    fun clearAudio(context: Context): Int {
        val dir = audioDir(context)
        val files = dir.listFiles() ?: return 0
        var removed = 0
        for (f in files) {
            if (f.isFile && f.name.startsWith("tts_")) {
                f.delete()
                removed++
            }
        }
        return removed
    }

    // ===== 小端整型写 helper =====
    private fun intLE(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun shortLE(v: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
}
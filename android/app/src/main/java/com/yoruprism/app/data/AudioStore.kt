package com.yoruprism.app.data

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ThreadLocalRandom

object AudioStore {
    private const val MAX_AUDIO = 100

    private fun audioDir(context: Context): File =
        File(context.filesDir, "audio").apply { mkdirs() }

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

    private fun writeWav(file: File, pcm: ByteArray, sampleRate: Int, channels: Int, comment: String? = null) {
        val bytesPerSample = 2
        val byteRate = sampleRate * channels * bytesPerSample
        val blockAlign = channels * bytesPerSample
        val dataLen = pcm.size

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

    fun audioCount(context: Context): Int {
        val dir = audioDir(context)
        return dir.listFiles { f -> f.name.startsWith("tts_") }?.size ?: 0
    }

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

    private fun intLE(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun shortLE(v: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
}

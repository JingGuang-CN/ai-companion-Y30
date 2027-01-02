package com.yoruprism.vmem.data

import androidx.room.TypeConverter
import java.nio.ByteBuffer
import java.nio.FloatBuffer

class Converters {

    @TypeConverter
    fun floatArrayToBlob(v: FloatArray?): ByteArray? {
        if (v == null || v.isEmpty()) return null
        val bb = ByteBuffer.allocate(v.size * 4)
        val fb = bb.asFloatBuffer()
        fb.put(v)
        return bb.array()
    }

    @TypeConverter
    fun blobToFloatArray(b: ByteArray?): FloatArray? {
        if (b == null || b.size % 4 != 0) return null
        val fb: FloatBuffer = ByteBuffer.wrap(b).asFloatBuffer()
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out
    }
}

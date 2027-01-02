package com.yoruprism.vmem.nlp

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Loads local BGE weights; mean-pools and L2-normalizes output. Failures return null. */
class Embedder(private val appCtx: Context) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var tokenizer: BertTokenizer? = null

    @Volatile private var loaded = false
    private val lock = ReentrantLock()

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        lock.withLock {
            if (loaded) return true
            return try {
                val tokJson = appCtx.assets.open("vmem/tokenizer.json")
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                val tok = BertTokenizer.fromJson(tokJson)

                val opts = OrtSession.SessionOptions()
                val model = modelFile()
                if (!model.exists()) {
                    appCtx.assets.open("vmem/onnx/model.onnx").use { stream ->
                        model.outputStream().use { out -> stream.copyTo(out) }
                    }
                }
                session = env.createSession(model.absolutePath, opts)
                tokenizer = tok
                loaded = session?.outputNames?.isNotEmpty() == true
                Log.d(TAG, "embedder load ok=$loaded")
                loaded
            } catch (e: Throwable) {
                Log.e(TAG, "embedder load failed: ${e.message}", e)
                session = null
                tokenizer = null
                false
            }
        }
    }

    private fun modelFile(): File {
        val dir = File(appCtx.cacheDir, "vmem")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "bge-small-zh-v1.5.onnx")
    }

    fun embed(text: String): FloatArray? {
        if (!ensureLoaded()) return null
        val t = text.trim()
        if (t.isEmpty()) return null
        val tok = tokenizer ?: return null
        val sess = session ?: return null
        return try {
            val ids = tok.tokenize(t)            // IntArray，[CLS]…[SEP]
            val n = ids.size
            val idsBuf = LongBuffer.wrap(LongArray(n) { ids[it].toLong() })
            val maskBuf = LongBuffer.wrap(LongArray(n) { 1L })
            val typeBuf = LongBuffer.wrap(LongArray(n) { 0L })
            val shape = longArrayOf(1L, n.toLong())

            OnnxTensor.createTensor(env, idsBuf, shape).use { tIds ->
                OnnxTensor.createTensor(env, maskBuf, shape).use { tMask ->
                    OnnxTensor.createTensor(env, typeBuf, shape).use { tType ->
                        sess.run(
                            mapOf(
                                "input_ids" to tIds,
                                "attention_mask" to tMask,
                                "token_type_ids" to tType
                            )
                        ).use { result ->
                            val entry = result.iterator().next()
                            val tensor = entry.value as? OnnxTensor ?: return null
                            @Suppress("UNCHECKED_CAST")
                            val batch0 = tensor.value as Array<Array<FloatArray>> // [1, seq, 512]
                            meanPoolL2(batch0[0])
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "embed failed: ${e.message}", e)
            null
        }
    }

    private fun meanPoolL2(rows: Array<FloatArray>): FloatArray? {
        if (rows.isEmpty()) return null
        val dim = rows[0].size
        val v = FloatArray(dim)
        for (r in rows) {
            for (d in 0 until dim) v[d] += r[d]
        }
        for (d in 0 until dim) v[d] /= rows.size
        var norm = 0f
        for (x in v) norm += x * x
        norm = kotlin.math.sqrt(norm)
        if (norm <= 1e-8f) return null
        for (d in 0 until dim) v[d] /= norm
        return v
    }

    private companion object {
        const val TAG = "VmemEmbedder"
    }
}

package com.y30.vmem.nlp

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 文本向量化（bge-small-zh-v1.5，512 维）。
 *
 * 模型 IO（已在 PC 端用 onnxruntime 实测确认）：
 *   inputs : input_ids / attention_mask / token_type_ids（皆为 int64，[batch, seq]）
 *   output : last_hidden_state（float，[batch, seq, 512]）
 *
 * onnxruntime-android 1.24.3 实测 API 约束：
 *   - createSession 仅支持 String 路径 / byte[] / ByteBuffer（无 InputStream 重载）→ 先把模型拷到缓存文件。
 *   - OnnxTensor.createTensor 无 `(env, long[], long[])` 重载 → 用 LongBuffer.wrap(ids)。
 *   - OrtSession.Result 实现 Iterable<Entry<String,OnnxValue>> → 用 iterator() 取首个输出。
 *
 * 推理后自行 mean-pool（对全 seq 平均，单句无 padding，attention 全 1）再 L2 归一化，
 * 得到可做余弦相似度的 512 维向量。加载失败/空文本一律返回 null，绝不抛给调用方。
 */
class Embedder(private val appCtx: Context) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var tokenizer: BertTokenizer? = null

    @Volatile private var loaded = false
    private val lock = ReentrantLock()

    /** 加载 tokenizer + ONNX 模型，仅一次；返回是否就绪。 */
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

    /** 模型落地为缓存文件（assets 无 mmap，createSession 需路径）。 */
    private fun modelFile(): File {
        val dir = File(appCtx.cacheDir, "vmem")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "bge-small-zh-v1.5.onnx")
    }

    /** 返回 512 维 L2 归一化向量；失败或空文本返回 null。 */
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
            val typeBuf = LongBuffer.wrap(LongArray(n) { 0L }) // 单句 token_type 全 0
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

    /** 对 [seq, dim] 行向量取平均后 L2 归一化；异常返回 null。 */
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
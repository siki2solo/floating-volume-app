package com.example.floatingvolume.data.engine

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.example.floatingvolume.LogScrubber
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Dedicated Slot 2 RAG Embedder powered by Google MediaPipe Tasks Retrieval UniversalEmbedder
 * (com.google.mediapipe:tasks-retrieval:latest.release).
 *
 * Strictly isolates EmbeddingGemma 2 models (embeddinggemma-2-text-270m.litertlm and
 * embeddinggemma-2-text-vision-440m.litertlm) from LiteRT-LM's chat Conversation API.
 * Computes L2-normalized text and image embeddings for cosine-similarity local RAG,
 * falling back cleanly to BM25 when no embedder model is downloaded.
 */
class EmbeddingGemmaEngineImpl(private val appContext: Context) : Closeable {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EmbeddingGemmaThread").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)

    @Volatile
    private var embedderInstance: Any? = null

    @Volatile
    private var loadedModelFile: File? = null

    @Volatile
    var supportsImageEmbedding: Boolean = false
        private set

    @Volatile
    var activeModelName: String? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun isReady(): Boolean = embedderInstance != null && loadedModelFile != null

    fun loadModelBlocking(modelFile: File): Result<Unit> {
        return executor.submit<Result<Unit>> {
            runCatching {
                require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    "EmbeddingGemma UniversalEmbedder requires Android 9+ (API 28); using offline BM25 fallback."
                }
                require(modelFile.exists() && modelFile.length() > 1024L) {
                    "EmbeddingGemma model missing or incomplete: ${modelFile.name}"
                }
                closeInternal()
                closed.set(false)

                val baseOptionsClass = Class.forName("com.google.mediapipe.tasks.core.BaseOptions")
                val baseBuilder = baseOptionsClass.getMethod("builder").invoke(null)

                // Try absolute model path first; fall back to read-only MappedByteBuffer if BaseOptions expects asset/buffer
                val instance = runCatching {
                    val setPath = baseBuilder.javaClass.getMethod("setModelAssetPath", String::class.java)
                    setPath.invoke(baseBuilder, modelFile.absolutePath)
                    val baseOptions = baseBuilder.javaClass.getMethod("build").invoke(baseBuilder)
                        ?: error("BaseOptions.build() returned null")
                    createUniversalEmbedder(baseOptions)
                }.getOrElse {
                    val bufBuilder = baseOptionsClass.getMethod("builder").invoke(null)
                    val mappedBuf = mapFileReadOnly(modelFile)
                    val setBuf = bufBuilder.javaClass.getMethod("setModelAssetBuffer", ByteBuffer::class.java)
                    setBuf.invoke(bufBuilder, mappedBuf)
                    val baseOptions = bufBuilder.javaClass.getMethod("build").invoke(bufBuilder)
                        ?: error("BaseOptions.build() returned null")
                    createUniversalEmbedder(baseOptions)
                }

                embedderInstance = instance
                loadedModelFile = modelFile
                activeModelName = modelFile.name
                supportsImageEmbedding = modelFile.name.contains("vision", ignoreCase = true) ||
                    modelFile.name.contains("440m", ignoreCase = true)
                lastError = null
            }.onFailure { err ->
                lastError = err.message ?: "UniversalEmbedder init failed (BM25 fallback active)"
                Log.w(TAG, LogScrubber.scrub("EmbeddingGemma init notice: $lastError (${err.javaClass.simpleName})"))
            }
        }.get()
    }

    fun embedTextBlocking(text: String): FloatArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val inst = embedderInstance ?: return null
        return executor.submit<FloatArray?> {
            runCatching {
                val method = inst.javaClass.methods.firstOrNull {
                    (it.name == "embedText" || it.name == "embed") &&
                        it.parameterTypes.size == 1 &&
                        it.parameterTypes[0] == String::class.java
                } ?: return@runCatching null
                val resultObj = method.invoke(inst, clean) ?: return@runCatching null
                extractNormalizedFloatVector(resultObj)
            }.onFailure {
                Log.w(TAG, LogScrubber.scrub("embedText failed: ${it.javaClass.simpleName}"))
            }.getOrNull()
        }.get()
    }

    fun embedImageBlocking(bitmap: Bitmap): FloatArray? {
        if (bitmap.isRecycled || !supportsImageEmbedding) return null
        val inst = embedderInstance ?: return null
        return executor.submit<FloatArray?> {
            runCatching {
                val mpImageClass = Class.forName("com.google.mediapipe.framework.image.MPImage")
                val builderClass = Class.forName("com.google.mediapipe.framework.image.BitmapImageBuilder")
                val builder = builderClass.getConstructor(Bitmap::class.java).newInstance(bitmap)
                val mpImage = builderClass.getMethod("build").invoke(builder)

                val method = inst.javaClass.methods.firstOrNull {
                    (it.name == "embedImage" || it.name == "embed") &&
                        it.parameterTypes.size == 1 &&
                        mpImageClass.isAssignableFrom(it.parameterTypes[0])
                } ?: return@runCatching null

                val resultObj = method.invoke(inst, mpImage) ?: return@runCatching null
                extractNormalizedFloatVector(resultObj)
            }.onFailure {
                Log.w(TAG, LogScrubber.scrub("embedImage failed: ${it.javaClass.simpleName}"))
            }.getOrNull()
        }.get()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { executor.submit { closeInternal() } }
            executor.shutdown()
        }
    }

    private fun closeInternal() {
        val inst = embedderInstance
        embedderInstance = null
        loadedModelFile = null
        activeModelName = null
        supportsImageEmbedding = false
        if (inst != null) {
            runCatching {
                inst.javaClass.methods.firstOrNull { it.name == "close" && it.parameterTypes.isEmpty() }?.invoke(inst)
            }
        }
    }

    private fun createUniversalEmbedder(baseOptions: Any): Any {
        val embedderClass = Class.forName("com.google.mediapipe.tasks.retrieval.universalembedder.UniversalEmbedder")
        val optionsClass = runCatching {
            Class.forName("com.google.mediapipe.tasks.retrieval.universalembedder.UniversalEmbedderOptions")
        }.getOrElse {
            Class.forName("com.google.mediapipe.tasks.retrieval.universalembedder.UniversalEmbedder\$UniversalEmbedderOptions")
        }

        val optBuilder = optionsClass.getMethod("builder").invoke(null)
        optBuilder.javaClass.methods.firstOrNull { it.name == "setBaseOptions" && it.parameterTypes.size == 1 }
            ?.invoke(optBuilder, baseOptions)
        optBuilder.javaClass.methods.firstOrNull { it.name == "setL2Normalize" && it.parameterTypes.size == 1 }
            ?.invoke(optBuilder, true)
        val options = optBuilder.javaClass.getMethod("build").invoke(optBuilder)

        val factory = embedderClass.methods.firstOrNull {
            it.name == "createFromOptions" && it.parameterTypes.size == 2
        } ?: throw IllegalStateException("UniversalEmbedder.createFromOptions not found")
        return factory.invoke(null, appContext, options)
            ?: throw IllegalStateException("UniversalEmbedder.createFromOptions returned null")
    }

    private fun extractNormalizedFloatVector(resultObj: Any): FloatArray? {
        // Supports EmbeddingResult -> embeddingResult().embeddings().first().floatEmbedding()
        // or result.embedding().floatingPointEmbedding()
        val raw = runCatching {
            val directEmb = resultObj.javaClass.methods.firstOrNull {
                (it.name == "embedding" || it.name == "embeddingResult") && it.parameterTypes.isEmpty()
            }?.invoke(resultObj)

            val container = directEmb ?: resultObj
            val listMethod = container.javaClass.methods.firstOrNull {
                it.name == "embeddings" && it.parameterTypes.isEmpty()
            }
            val embObj = if (listMethod != null) {
                val list = listMethod.invoke(container) as? List<*>
                list?.firstOrNull() ?: container
            } else {
                container
            }

            val vecMethod = embObj.javaClass.methods.firstOrNull {
                (it.name == "floatEmbedding" || it.name == "floatingPointEmbedding") && it.parameterTypes.isEmpty()
            }
            vecMethod?.invoke(embObj) as? FloatArray
        }.getOrNull() ?: return null

        return l2Normalize(raw)
    }

    private fun mapFileReadOnly(file: File): ByteBuffer {
        RandomAccessFile(file, "r").use { raf ->
            raf.channel.use { channel ->
                return channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
            }
        }
    }

    companion object {
        private const val TAG = "EmbeddingGemmaEngine"

        fun l2Normalize(vec: FloatArray): FloatArray {
            if (vec.isEmpty()) return vec
            var sumSq = 0.0
            for (v in vec) sumSq += (v * v).toDouble()
            val norm = sqrt(sumSq).toFloat()
            if (norm <= 1e-8f) return vec
            return FloatArray(vec.size) { i -> vec[i] / norm }
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
            if (a.isEmpty() || a.size != b.size) return 0.0
            var dot = 0.0
            var normASq = 0.0
            var normBSq = 0.0
            for (i in a.indices) {
                val av = a[i].toDouble()
                val bv = b[i].toDouble()
                dot += av * bv
                normASq += av * av
                normBSq += bv * bv
            }
            val denom = sqrt(normASq) * sqrt(normBSq)
            return if (denom <= 1e-12) 0.0 else dot / denom
        }
    }
}

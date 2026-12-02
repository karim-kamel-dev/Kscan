package com.example.capture

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import com.example.model.packArgb
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.LiteRtException
import com.google.ai.edge.litert.TensorBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

data class MonocularDepthPrediction(
    val width: Int,
    val height: Int,
    val relativeInverseDepth: FloatArray,
    val colorRgb: IntArray,
    val acceleratorUsed: String
)

/**
 * On-device monocular depth estimator powered by MiDaS v2.1 small (`midas_small_256_fp16.tflite`)
 * via LiteRT CompiledModel.
 * - Model is bundled in `assets/` for 100% offline execution.
 * - Loaded once and executed exclusively on a single dedicated background thread.
 * - Input is downscaled on low-RAM phones before preprocessing; TensorBuffers are reused.
 */
class MonocularDepthEstimator(private val context: Context) : AutoCloseable {

    private val singleThreadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MiDaS-LiteRT-Worker").apply { isDaemon = true }
    }
    private val modelDispatcher = singleThreadExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + modelDispatcher)

    private var model: CompiledModel? = null
    private val inputs = mutableListOf<TensorBuffer>()
    private val outputs = mutableListOf<TensorBuffer>()
    private var activeAccelerator = "CPU"
    private var isLoaded = false
    private val inputFloatBuffer = FloatArray(MODEL_W * MODEL_H * 3)

    private fun stageModelAsset(): File {
        val target = File(context.noBackupFilesDir, "$MODEL_VERSION-$MODEL_ASSET")
        if (!target.isFile) {
            context.noBackupFilesDir.listFiles()?.forEach {
                if (it.name.endsWith("-$MODEL_ASSET")) it.delete()
            }
            val tmp = File("${target.path}.tmp")
            context.assets.open(MODEL_ASSET).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            check(tmp.renameTo(target)) { "Failed to stage $MODEL_ASSET" }
        }
        return target
    }

    private fun buildOptions(accelerator: Accelerator): CompiledModel.Options =
        CompiledModel.Options(accelerator).apply {
            if (accelerator == Accelerator.CPU) {
                val prefix = "$MODEL_ASSET-"
                val cache = File(context.codeCacheDir, "$prefix$MODEL_VERSION.xnnpack_cache")
                context.codeCacheDir.listFiles()?.forEach {
                    if (it.name.startsWith(prefix) && it.name.endsWith(".xnnpack_cache") && it != cache) {
                        it.delete()
                    }
                }
                cpuOptions = CompiledModel.CpuOptions(
                    numThreads = 4,
                    xnnPackFlags = 0x23,
                    xnnPackWeightCachePath = cache.path
                )
            }
        }

    private fun ensureLoadedOnWorker() {
        if (isLoaded) return
        val stagedFile = stageModelAsset()
        val env = sharedEnvironment
        var loadedModel: CompiledModel? = null
        var used = "GPU"
        try {
            loadedModel = CompiledModel.create(
                stagedFile.path,
                buildOptions(Accelerator.GPU),
                env
            )
        } catch (_: LiteRtException) {
            used = "CPU"
            loadedModel = CompiledModel.create(
                stagedFile.path,
                buildOptions(Accelerator.CPU),
                env
            )
        }

        try {
            inputs += loadedModel.createInputBuffers()
            outputs += loadedModel.createOutputBuffers()
            // Warm-up inference so first capture does not stall
            inputs[0].writeFloat(FloatArray(MODEL_W * MODEL_H * 3))
            loadedModel.run(inputs, outputs)
            outputs[0].readFloat()
            model = loadedModel
            activeAccelerator = used
            isLoaded = true
        } catch (e: Exception) {
            (inputs + outputs).forEach { runCatching { it.close() } }
            inputs.clear()
            outputs.clear()
            runCatching { loadedModel.close() }
            throw e
        }
    }

    suspend fun preload(): String = withContext(modelDispatcher) {
        ensureLoadedOnWorker()
        activeAccelerator
    }

    /**
     * Runs MiDaS small off the main thread. Downscales source bitmap first if [lowRamMode] is true,
     * and returns a [outWidth] x [outHeight] relative inverse depth grid + colors.
     */
    suspend fun estimateRelativeInverseDepth(
        bitmap: Bitmap,
        outWidth: Int,
        outHeight: Int,
        lowRamMode: Boolean
    ): MonocularDepthPrediction = withContext(modelDispatcher) {
        ensureLoadedOnWorker()
        val activeModel = checkNotNull(model) { "MiDaS CompiledModel not initialized" }

        // On low-RAM phones, pre-shrink large camera frames to 128x128 before upsampling to 256x256 tensor
        val preScale = if (lowRamMode) 128 else MODEL_W
        val shrunk = Bitmap.createScaledBitmap(bitmap, preScale, preScale, true)
        val modelBitmap = if (preScale == MODEL_W) shrunk else Bitmap.createScaledBitmap(shrunk, MODEL_W, MODEL_H, true)
        if (shrunk !== bitmap && shrunk !== modelBitmap) shrunk.recycle()

        val softwareBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            modelBitmap.config == Bitmap.Config.HARDWARE
        ) {
            modelBitmap.copy(Bitmap.Config.ARGB_8888, false).also {
                if (modelBitmap !== bitmap) modelBitmap.recycle()
            }
        } else {
            modelBitmap
        }

        val pixels = IntArray(MODEL_W * MODEL_H)
        softwareBitmap.getPixels(pixels, 0, MODEL_W, 0, 0, MODEL_W, MODEL_H)
        if (softwareBitmap !== bitmap) softwareBitmap.recycle()

        // ImageNet NHWC normalization: mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225]
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = ((p ushr 16) and 0xFF) / 255f
            val g = ((p ushr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f
            inputFloatBuffer[i * 3] = (r - 0.485f) / 0.229f
            inputFloatBuffer[i * 3 + 1] = (g - 0.456f) / 0.224f
            inputFloatBuffer[i * 3 + 2] = (b - 0.406f) / 0.225f
        }

        inputs[0].writeFloat(inputFloatBuffer)
        activeModel.run(inputs, outputs)
        val rawInvDepth = outputs[0].readFloat()

        // Downsample 256x256 model output and RGB colors to target reconstruction depth grid
        val relDepth = FloatArray(outWidth * outHeight)
        val outColors = IntArray(outWidth * outHeight)
        for (y in 0 until outHeight) {
            val sy = ((y + 0.5f) * MODEL_H / outHeight).toInt().coerceIn(0, MODEL_H - 1)
            for (x in 0 until outWidth) {
                val sx = ((x + 0.5f) * MODEL_W / outWidth).toInt().coerceIn(0, MODEL_W - 1)
                val sIdx = sy * MODEL_W + sx
                val dIdx = y * outWidth + x
                val v = rawInvDepth[sIdx]
                relDepth[dIdx] = if (v.isFinite()) v else 0f
                val px = pixels[sIdx]
                outColors[dIdx] = packArgb(
                    (px ushr 16) and 0xFF,
                    (px ushr 8) and 0xFF,
                    px and 0xFF
                )
            }
        }

        MonocularDepthPrediction(
            width = outWidth,
            height = outHeight,
            relativeInverseDepth = relDepth,
            colorRgb = outColors,
            acceleratorUsed = activeAccelerator
        )
    }

    override fun close() {
        singleThreadExecutor.execute {
            (inputs + outputs).forEach { runCatching { it.close() } }
            inputs.clear()
            outputs.clear()
            runCatching { model?.close() }
            model = null
            isLoaded = false
        }
        scope.cancel()
        singleThreadExecutor.shutdown()
    }

    companion object {
        private const val MODEL_ASSET = "midas_small_256_fp16.tflite"
        private const val MODEL_VERSION = "v1"
        const val MODEL_W = 256
        const val MODEL_H = 256
        private val sharedEnvironment by lazy { Environment.create() }
    }
}

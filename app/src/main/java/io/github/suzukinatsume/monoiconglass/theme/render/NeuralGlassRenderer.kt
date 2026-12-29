package io.github.suzukinatsume.monoiconglass.theme.render

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.Semaphore
import kotlin.math.roundToInt

/**
 * On-device ONNX Runtime renderer for GuidedGlassNetV2 (v1).
 *
 * Initialized only inside the SukaIcon app process ([MonoIconApplication]); inside Xposed-hooked
 * system processes (e.g. SystemUI), [isAvailable] stays false and [GlassDrawable.from] falls back
 * transparently to the legacy [GlassMask]/[GlassTile] pipeline.
 */
internal object NeuralGlassRenderer {
    private const val TAG = "MonoIcon.NeuralGlass"
    private const val ASSET_PATH = "models/guided_glass_v1.onnx"
    private const val MODEL_FILE_NAME = "guided_glass_v1.onnx"
    private const val MODEL_SIZE = 384
    private const val PIXELS = MODEL_SIZE * MODEL_SIZE

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var initFailed = false

    private val initLock = Any()
    private val concurrencyGate = Semaphore(2)

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun isAvailable(): Boolean = appContext != null && !initFailed

    private fun getOrCreateSession(): OrtSession? {
        session?.let { return it }
        if (initFailed) return null
        val ctx = appContext ?: return null
        synchronized(initLock) {
            session?.let { return it }
            if (initFailed) return null
            return try {
                val modelFile = ensureModelExtracted(ctx)
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val created = env.createSession(modelFile.absolutePath, opts)
                session = created
                Log.i(TAG, "Loaded GuidedGlassNetV2 v1 ONNX (${modelFile.length() / 1024} KB)")
                created
            } catch (t: Throwable) {
                initFailed = true
                Log.e(TAG, "Failed to initialize ONNX Runtime session; falling back to legacy renderer", t)
                null
            }
        }
    }

    private fun ensureModelExtracted(context: Context): File {
        val dir = File(context.noBackupFilesDir, "models").apply { mkdirs() }
        val target = File(dir, MODEL_FILE_NAME)
        val expectedSize = context.assets.openFd(ASSET_PATH).use { it.length }
        if (target.isFile && target.length() == expectedSize) return target
        val tmp = File(dir, "$MODEL_FILE_NAME.tmp")
        context.assets.open(ASSET_PATH).use { input ->
            tmp.outputStream().buffered().use { output -> input.copyTo(output) }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    /**
     * Renders [raw] into a 384x384 ARGB_8888 bitmap for the requested [mode] (with optional [tint]).
     * Returns null if neural inference is unavailable or fails, allowing [GlassDrawable] to fall back.
     */
    fun render(raw: Drawable, mode: GlassMode, tint: IconTintFilter?): Bitmap? {
        val ortSession = getOrCreateSession() ?: return null
        val inputPixels = rasterizeFullBleed384(raw) ?: return null
        val inputBuffer = FloatBuffer.allocate(3 * PIXELS)
        for (i in 0 until PIXELS) {
            val c = inputPixels[i]
            inputBuffer.put(i, ((c ushr 16) and 0xff) / 255f)
            inputBuffer.put(PIXELS + i, ((c ushr 8) and 0xff) / 255f)
            inputBuffer.put(2 * PIXELS + i, (c and 0xff) / 255f)
        }
        inputBuffer.rewind()

        val outputName = when (mode) {
            GlassMode.COLOR_DARK -> "dark_rgba"
            GlassMode.LIGHT -> "clear_light_rgba"
            GlassMode.DARK -> "clear_dark_rgba"
            GlassMode.AUTO -> "clear_light_rgba"
        }

        concurrencyGate.acquire()
        return try {
            val env = OrtEnvironment.getEnvironment()
            val shape = longArrayOf(1, 3, MODEL_SIZE.toLong(), MODEL_SIZE.toLong())
            OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
                ortSession.run(mapOf("orig" to tensor), setOf(outputName)).use { result ->
                    val outTensor = result.get(outputName).orElse(null) as? OnnxTensor ?: return null
                    val fb = outTensor.floatBuffer
                    val outPixels = IntArray(PIXELS)
                    for (i in 0 until PIXELS) {
                        val r = (fb.get(i).coerceIn(0f, 1f) * 255f).roundToInt()
                        val g = (fb.get(PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
                        val b = (fb.get(2 * PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
                        val a = (fb.get(3 * PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
                        outPixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    tint?.apply(outPixels)
                    Bitmap.createBitmap(outPixels, MODEL_SIZE, MODEL_SIZE, Bitmap.Config.ARGB_8888)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Neural inference failed for mode=$mode; falling back", t)
            null
        } finally {
            concurrencyGate.release()
        }
    }

    /**
     * Rasterizes [raw] into a full-bleed 384x384 opaque ARGB pixel array, matching the training
     * geometry (canonical 72dp launcher viewport for [AdaptiveIconDrawable] and edge-extended
     * fill for icons with pre-masked transparent squircle corners).
     */
    private fun rasterizeFullBleed384(raw: Drawable): IntArray? {
        val bitmap = Bitmap.createBitmap(MODEL_SIZE, MODEL_SIZE, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            bitmap.eraseColor(Color.TRANSPARENT)
            if (raw is AdaptiveIconDrawable) {
                val viewport = maxOf(raw.intrinsicWidth, raw.intrinsicHeight).takeIf { it > 0 } ?: MODEL_SIZE
                val extra = (viewport * AdaptiveIconDrawable.getExtraInsetFraction()).toInt()
                val scale = MODEL_SIZE.toFloat() / viewport
                val saved = canvas.save()
                try {
                    canvas.scale(scale, scale)
                    raw.background?.let { drawLayer(canvas, it, -extra, viewport + extra) }
                    raw.foreground?.let { drawLayer(canvas, it, -extra, viewport + extra) }
                } finally {
                    canvas.restoreToCount(saved)
                }
            } else {
                drawLayer(canvas, raw, 0, MODEL_SIZE)
            }
            val pixels = IntArray(PIXELS)
            bitmap.getPixels(pixels, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)
            if (hasTransparentCorners(pixels)) {
                extendOpaqueBorder(pixels, MODEL_SIZE)
            }
            pixels
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to rasterize drawable for neural input", t)
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun drawLayer(canvas: Canvas, layer: Drawable, minBound: Int, maxBound: Int) {
        val previous = layer.copyBounds()
        try {
            layer.setBounds(minBound, minBound, maxBound, maxBound)
            if (layer is BitmapDrawable) {
                val filtering = layer.paint.isFilterBitmap
                try {
                    layer.paint.isFilterBitmap = true
                    layer.draw(canvas)
                } finally {
                    layer.paint.isFilterBitmap = filtering
                }
            } else {
                layer.draw(canvas)
            }
        } finally {
            layer.bounds = previous
        }
    }

    private fun hasTransparentCorners(pixels: IntArray): Boolean {
        var transparent = 0
        for (i in 0 until PIXELS step 16) {
            if ((pixels[i] ushr 24) < 245) transparent++
        }
        return transparent * 200 > PIXELS / 16
    }

    /** Fast 2-pass nearest-opaque color propagation into transparent squircle corners. */
    private fun extendOpaqueBorder(pixels: IntArray, side: Int) {
        val dist = IntArray(side * side) { if ((pixels[it] ushr 24) >= 245) 0 else 1_000_000 }
        val filled = IntArray(side * side) { pixels[it] or (0xff shl 24) }
        // Forward pass (top-left -> bottom-right)
        for (y in 0 until side) {
            val row = y * side
            for (x in 0 until side) {
                val i = row + x
                var d = dist[i]
                if (d == 0) continue
                if (x > 0 && dist[i - 1] + 1 < d) {
                    d = dist[i - 1] + 1; dist[i] = d; filled[i] = filled[i - 1]
                }
                if (y > 0 && dist[i - side] + 1 < d) {
                    d = dist[i - side] + 1; dist[i] = d; filled[i] = filled[i - side]
                }
            }
        }
        // Backward pass (bottom-right -> top-left)
        for (y in side - 1 downTo 0) {
            val row = y * side
            for (x in side - 1 downTo 0) {
                val i = row + x
                var d = dist[i]
                if (d == 0) continue
                if (x + 1 < side && dist[i + 1] + 1 < d) {
                    d = dist[i + 1] + 1; dist[i] = d; filled[i] = filled[i + 1]
                }
                if (y + 1 < side && dist[i + side] + 1 < d) {
                    d = dist[i + side] + 1; dist[i] = d; filled[i] = filled[i + side]
                }
            }
        }
        // Alpha-blend original pixels over nearest opaque border fill
        for (i in pixels.indices) {
            val a = pixels[i] ushr 24
            if (a >= 250) continue
            val src = pixels[i]
            val bg = filled[i]
            val inv = 255 - a
            val r = (((src ushr 16) and 0xff) * a + ((bg ushr 16) and 0xff) * inv + 127) / 255
            val g = (((src ushr 8) and 0xff) * a + ((bg ushr 8) and 0xff) * inv + 127) / 255
            val b = ((src and 0xff) * a + (bg and 0xff) * inv + 127) / 255
            pixels[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}

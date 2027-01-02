package io.github.suzukinatsume.monoiconglass.theme.render

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * On-device ONNX Runtime renderer for GuidedGlassNetV2 (v1) with post-model SukaIcon 3.5.3
 * [GlassTile.Plate] + [GlassTile.Rim] Liquid Glass material compositing.
 *
 * The neural model handles background removal, brand recoloring, banner preservation, and
 * full-bleed detection; the 3.5.3 glass layer then wraps the neural foreground onto the authentic
 * iPadOS 27 / HyperOS 4 translucent glass plate, specular edge refraction rim, drop shadow,
 * and foreground bevel highlight.
 */
internal object NeuralGlassRenderer {
    private const val TAG = "MonoIcon.NeuralGlass"
    private const val ASSET_PATH = "models/guided_glass_v1.onnx"
    private const val MODEL_FILE_NAME = "guided_glass_v12_2_bgfield_layers.onnx"
    private const val MODEL_SIZE = 384
    private const val PIXELS = MODEL_SIZE * MODEL_SIZE
    private const val UNIT = 136f / MODEL_SIZE
    private const val SHADOW_SHIFT = MODEL_SIZE / 68 // 5 px
    private const val STEP = MODEL_SIZE / 136 // 2 px

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var initFailed = false

    private val initLock = Any()
    private val concurrencyGate = Semaphore(2)
    private val plateCache = ConcurrentHashMap<GlassMode, GlassTile.Plate>()

    private class RasterInput(
        val rgbPixels: IntArray,
        val cutoutAlpha: FloatArray?,
    )

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun isAvailable(): Boolean = appContext != null && !initFailed

    private fun plateFor(mode: GlassMode): GlassTile.Plate =
        plateCache.computeIfAbsent(mode) { GlassTile.Plate(it, MODEL_SIZE) }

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
                Log.i(TAG, "Loaded GuidedGlassNetV2 v1 layers ONNX (${modelFile.length() / 1024} KB)")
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
     * When [removeBottomBanner] is true, strips detected promotional bottom banners and shifts the
     * main subject downward cleanly (floating logos to optical center; bottom-cropped mascots docked
     * flush to the bottom edge) before compositing onto the 3.5.3 [GlassTile.Plate].
     */
    fun render(
        raw: Drawable,
        mode: GlassMode,
        tint: IconTintFilter?,
        removeBottomBanner: Boolean = false,
    ): Bitmap? {
        val resolvedMode = if (mode == GlassMode.AUTO) GlassMode.LIGHT else mode
        val ortSession = getOrCreateSession() ?: return null
        val rasterInput = rasterizeFullBleed384(raw) ?: return null
        val inputPixels = rasterInput.rgbPixels
        val inputBuffer = FloatBuffer.allocate(3 * PIXELS)
        for (i in 0 until PIXELS) {
            val c = inputPixels[i]
            inputBuffer.put(i, ((c ushr 16) and 0xff) / 255f)
            inputBuffer.put(PIXELS + i, ((c ushr 8) and 0xff) / 255f)
            inputBuffer.put(2 * PIXELS + i, (c and 0xff) / 255f)
        }
        inputBuffer.rewind()

        val outputName = if (resolvedMode == GlassMode.COLOR_DARK) "dark_layers" else "clear_layers"
        val requestedOutputs = buildSet {
            add(outputName)
            if (removeBottomBanner && ortSession.outputNames.contains("bottom_banner")) add("bottom_banner")
        }

        concurrencyGate.acquire()
        return try {
            val env = OrtEnvironment.getEnvironment()
            val shape = longArrayOf(1, 3, MODEL_SIZE.toLong(), MODEL_SIZE.toLong())
            OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
                ortSession.run(mapOf("orig" to tensor), requestedOutputs).use { result ->
                    val fb = (result.get(outputName).orElse(null) as? OnnxTensor)?.floatBuffer ?: return null
                    val bannerFb = if (requestedOutputs.contains("bottom_banner")) {
                        (result.get("bottom_banner").orElse(null) as? OnnxTensor)?.floatBuffer
                    } else null
                    val outPixels = if (resolvedMode == GlassMode.COLOR_DARK) {
                        compositeDarkGlass(fb, inputPixels, rasterInput.cutoutAlpha, bannerFb)
                    } else {
                        compositeClearGlass(fb, inputPixels, resolvedMode, rasterInput.cutoutAlpha, bannerFb)
                    } ?: return null
                    tint?.apply(outPixels)
                    Bitmap.createBitmap(outPixels, MODEL_SIZE, MODEL_SIZE, Bitmap.Config.ARGB_8888)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Neural inference failed for mode=$resolvedMode; falling back", t)
            null
        } finally {
            concurrencyGate.release()
        }
    }

    /**
     * Post-model 3.5.3 Dark Liquid Glass background plate ONLY:
     * - Baseplate & outer squircle rim: exact 3.5.3 `GlassTile.Plate(GlassMode.COLOR_DARK)`.
     * - Foreground: model's raw `(fg_rgb, alpha)` composited directly with ZERO foreground color tampering.
     */
    private fun compositeDarkGlass(
        fb: FloatBuffer,
        inputPixels: IntArray,
        cutoutAlpha: FloatArray?,
        bannerFb: FloatBuffer?,
    ): IntArray? {
        var alphaMap = FloatArray(PIXELS)
        var fgColor = IntArray(PIXELS)
        var alphaSum = 0.0
        for (i in 0 until PIXELS) {
            val r = (fb.get(i).coerceIn(0f, 1f) * 255f).roundToInt()
            val g = (fb.get(PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
            val b = (fb.get(2 * PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
            var a = smoothstep(0.08f, 0.32f, fb.get(3 * PIXELS + i).coerceIn(0f, 1f))
            if (cutoutAlpha != null) {
                val srcA = cutoutAlpha[i]
                a = if (srcA < 0.02f) 0f else max(a, srcA)
            }
            alphaMap[i] = a
            fgColor[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            alphaSum += a
        }
        if (alphaSum / PIXELS < 0.012) return null
        if (isComplexTexturedFullBleed(inputPixels, alphaMap, cutoutAlpha)) {
            Log.d(TAG, "Complex textured full-bleed icon detected (dark); falling back to 3.5.3 renderer")
            return null
        }

        if (bannerFb != null) {
            val bannerTop = eraseBannerIfPresent(bannerFb, alphaMap)
            if (bannerTop != null) {
                val shiftY = computeDownwardShift(alphaMap, bannerTop)
                if (shiftY >= 4) {
                    alphaMap = shiftFloatDown(alphaMap, shiftY)
                    fgColor = shiftIntDown(fgColor, shiftY)
                }
            }
        }

        if (cutoutAlpha == null && detectSplitHeaderGradient(inputPixels)) {
            applySplitHeaderGradientRecovery(inputPixels, fgColor)
        }
        val isMapBg = cutoutAlpha == null && detectMapStyleBackground(inputPixels)

        val plate = plateFor(GlassMode.COLOR_DARK)
        val out = IntArray(PIXELS)
        // Separable 3px min-erosion of alphaMap for a crisp hairline Liquid Glass silhouette rim
        // strictly on jet-black / near-black foregrounds touching the dark plate (0px effect on colored/bright icons).
        val minAlpha = erodeMinSeparable(alphaMap, 3)

        for (y in 0 until MODEL_SIZE) {
            val dy = (min(y, MODEL_SIZE - 1 - y) + 0.5f) * UNIT
            val t = (y + 0.5f) / MODEL_SIZE
            val row = y * MODEL_SIZE
            for (x in 0 until MODEL_SIZE) {
                val i = row + x
                val e = plate.distance[i]
                if (e < -UNIT * 0.5f) continue

                var pixel = plate.pixels[i]
                if (isMapBg) {
                    pixel = over(pixel, darkenMapPixel(inputPixels[i]), 0.42f)
                }
                val a = alphaMap[i]
                if (a > 0.003f) {
                    val fg = fgColor[i]
                    pixel = over(pixel, fg, a)
                    if (a > 0.35f) {
                        val rimEdge = (a - minAlpha[i]).coerceIn(0f, 1f)
                        if (rimEdge > 0.02f) {
                            val fr = ((fg ushr 16) and 0xff) / 255f
                            val fgCh = ((fg ushr 8) and 0xff) / 255f
                            val fbCh = (fg and 0xff) / 255f
                            val fgLuma = 0.299f * fr + 0.587f * fgCh + 0.114f * fbCh
                            val fgChroma = maxOf(fr, fgCh, fbCh) - minOf(fr, fgCh, fbCh)
                            val darkness = ((0.20f - fgLuma) / 0.12f).coerceIn(0f, 1f) *
                                ((0.22f - fgChroma) / 0.12f).coerceIn(0f, 1f)
                            if (darkness > 0.01f) {
                                val sheen = 0.78f + 0.22f * (1f - (x.toFloat() / MODEL_SIZE * 0.5f + y.toFloat() / MODEL_SIZE * 0.5f))
                                val rimW = (rimEdge * darkness * 0.54f * sheen).coerceIn(0f, 0.80f)
                                if (rimW > 0.004f) {
                                    pixel = over(pixel, 0xb9c2d0, rimW)
                                }
                            }
                        }
                    }
                    if (e <= 6f) {
                        val dx = (min(x, MODEL_SIZE - 1 - x) + 0.5f) * UNIT
                        val vertical = ((dx - dy) / 28f + 0.5f).coerceIn(0f, 1f)
                        val cornerFactor = (1f - abs(dx - dy) / 26f).coerceIn(0f, 1f) *
                            (1f - min(dx, dy) / 24f).coerceIn(0f, 1f)
                        val line = (1.28f - e).coerceIn(0f, 1f)
                        val glow = (1f - e / 5.5f).coerceIn(0f, 1f)
                        val topBot = 0.38f - 0.10f * t
                        val rimWhite = (topBot * vertical + 0.14f * cornerFactor) * line +
                            0.08f * glow * glow * (vertical + 0.30f * cornerFactor)
                        val sideShade = (1f - vertical) * (1f - cornerFactor) *
                            (1.1f - e).coerceIn(0f, 1f) * 0.42f
                        if (sideShade > 0f) pixel = over(pixel, 0x000000, sideShade * a)
                        if (rimWhite > 0f) pixel = over(pixel, 0xffffff, rimWhite * a)
                    }
                }
                out[i] = withAlpha(pixel, (pixel ushr 24) * plate.clip[i])
            }
        }
        return out
    }

    /**
     * Post-model 3.5.3 Clear Light / Clear Dark background plate ONLY:
     * - Baseplate & outer squircle rim: exact 3.5.3 `GlassTile.Plate` (`0x26ffffff` / `0x7604060a`).
     * - Foreground: model's raw `clear_layers` composited directly with ZERO foreground re-shading hacks.
     */
    private fun compositeClearGlass(
        clearFb: FloatBuffer,
        inputPixels: IntArray,
        mode: GlassMode,
        cutoutAlpha: FloatArray?,
        bannerFb: FloatBuffer?,
    ): IntArray? {
        var fgCov = FloatArray(PIXELS)
        var bandCov = FloatArray(PIXELS)
        var bandInk = FloatArray(PIXELS)
        var crispRelief = FloatArray(PIXELS)
        var rimGlow = FloatArray(PIXELS)

        var covSum = 0.0
        for (i in 0 until PIXELS) {
            var fc = smoothstep(0.14f, 0.44f, clearFb.get(i).coerceIn(0f, 1f))
            var bc = smoothstep(0.22f, 0.52f, clearFb.get(PIXELS + i).coerceIn(0f, 1f))
            var bi = smoothstep(0.18f, 0.48f, clearFb.get(2 * PIXELS + i).coerceIn(0f, 1f))
            if (bc <= 0.05f && bi <= 0.35f) bi = 0f
            val cr = clearFb.get(3 * PIXELS + i).coerceIn(0f, 1f)
            var rg = smoothstep(0.22f, 0.58f, clearFb.get(4 * PIXELS + i).coerceIn(0f, 1f)) * max(fc, bi)
            if (cutoutAlpha != null) {
                val srcA = cutoutAlpha[i]
                if (srcA < 0.02f) {
                    fc = 0f; bc = 0f; bi = 0f; rg = 0f
                } else {
                    fc = max(fc, srcA)
                }
            }
            fgCov[i] = fc
            bandCov[i] = bc
            bandInk[i] = bi
            crispRelief[i] = cr
            rimGlow[i] = rg
            covSum += max(fc, bc)
        }
        if (covSum / PIXELS < 0.012) return null
        if (isComplexTexturedFullBleed(inputPixels, fgCov, cutoutAlpha)) {
            Log.d(TAG, "Complex textured full-bleed icon detected (clear); falling back to 3.5.3 renderer")
            return null
        }

        var shiftedInput = inputPixels
        if (bannerFb != null) {
            val bannerTop = eraseBannerIfPresent(bannerFb, fgCov, bandCov, bandInk, rimGlow)
            if (bannerTop != null) {
                val shiftY = computeDownwardShift(fgCov, bannerTop)
                if (shiftY >= 4) {
                    fgCov = shiftFloatDown(fgCov, shiftY)
                    bandCov = shiftFloatDown(bandCov, shiftY)
                    bandInk = shiftFloatDown(bandInk, shiftY)
                    crispRelief = shiftFloatDown(crispRelief, shiftY)
                    rimGlow = shiftFloatDown(rimGlow, shiftY)
                    shiftedInput = shiftIntDown(shiftedInput, shiftY)
                }
            }
        }

        // Compute perceptual internal tone & crisp internal seam creases from orig RGB
        // so multi-tone icons (e.g. black headphones + white face, yellow sun + white cloud)
        // gain layered smoked-glass depth instead of flattening into a single white blob.
        val percep = FloatArray(PIXELS)
        val hist = IntArray(256)
        var fgToneCount = 0
        for (i in 0 until PIXELS) {
            val c = shiftedInput[i]
            val r = ((c ushr 16) and 0xff) / 255f
            val g = ((c ushr 8) and 0xff) / 255f
            val b = (c and 0xff) / 255f
            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            val chroma = maxOf(r, g, b) - minOf(r, g, b)
            val p = (luma - 0.30f * chroma).coerceIn(0f, 1f)
            percep[i] = p
            if (fgCov[i] > 0.55f && bandCov[i] < 0.25f) {
                hist[(p * 255f).roundToInt().coerceIn(0, 255)]++
                fgToneCount++
            }
        }
        var p05 = 0f
        var p92 = 0f
        var wSpan = 0f
        if (fgToneCount > 200) {
            val t05 = (fgToneCount * 0.05f).toInt()
            val t92 = (fgToneCount * 0.92f).toInt()
            var acc = 0
            var found05 = false
            for (k in 0..255) {
                acc += hist[k]
                if (!found05 && acc >= t05) {
                    p05 = k / 255f
                    found05 = true
                }
                if (acc >= t92) {
                    p92 = k / 255f
                    break
                }
            }
            val span = p92 - p05
            if (span > 0.22f) {
                wSpan = ((span - 0.22f) / 0.30f).coerceIn(0f, 1f)
            }
        }
        val spanDenom = max(p92 - p05, 0.25f)
        val bandDilated = dilateMaxSeparable(bandCov, 4)
        val fgInner = erodeMinSeparable(fgCov, 3)

        val plate = plateFor(mode)
        val out = IntArray(PIXELS)
        val light = mode == GlassMode.LIGHT
        val isMapBg = cutoutAlpha == null && detectMapStyleBackground(shiftedInput)
        val bandTint = if (light) 0x10141a else 0x04060a
        val smokedTint = if (light) 0x2c3442 else 0x141a24
        val seamTint = if (light) 0x1a2230 else 0x0b0f18
        val bandAlphaScale = if (light) 0.34f else 0.48f
        val rimPeak = if (light) 0.28f else 0.24f

        for (y in 0 until MODEL_SIZE) {
            val dy = (min(y, MODEL_SIZE - 1 - y) + 0.5f) * UNIT
            val t = (y + 0.5f) / MODEL_SIZE
            val ink = plate.inks[y]
            val opacity = plate.opacities[y]
            val row = y * MODEL_SIZE
            for (x in 0 until MODEL_SIZE) {
                val i = row + x
                val e = plate.distance[i]
                if (e < -UNIT * 0.5f) continue

                var pixel = plate.pixels[i]
                if (isMapBg) {
                    val c = shiftedInput[i]
                    val cr = ((c ushr 16) and 0xff) / 255f
                    val cg = ((c ushr 8) and 0xff) / 255f
                    val cb = (c and 0xff) / 255f
                    val cLuma = 0.299f * cr + 0.587f * cg + 0.114f * cb
                    val cChroma = maxOf(cr, cg, cb) - minOf(cr, cg, cb)
                    val blockShade = ((cChroma - 0.05f) * 0.9f).coerceIn(0f, 0.22f)
                    if (blockShade > 0.01f) {
                        pixel = over(pixel, if (light) 0x303846 else 0x10151e, blockShade)
                    }
                    val roadLift = ((cLuma - 0.92f) * 1.5f).coerceIn(0f, 0.12f)
                    if (roadLift > 0.01f) {
                        pixel = over(pixel, 0xffffff, roadLift)
                    }
                }
                val fc = fgCov[i]
                val bc = bandCov[i]
                var bi = bandInk[i]
                val inBand = (bandDilated[i] * 4f).coerceIn(0f, 1f)

                var darkFactor = 0f
                if (wSpan > 0.01f && fc > 0.05f && inBand < 0.99f) {
                    val rel = ((percep[i] - p05) / spanDenom).coerceIn(0f, 1f)
                    darkFactor = (wSpan * (1f - rel) * (1f - inBand)).coerceIn(0f, 1f)
                    // Gate spurious band_ink outside real bands so dark multi-tone parts aren't washed flat white
                    bi *= max(inBand, 1f - darkFactor)
                }

                if (bc > 0.005f) {
                    pixel = over(pixel, bandTint, bc * bandAlphaScale)
                }
                if (fc > 0.003f) {
                    val baseDensity = (0.76f + 0.24f * crispRelief[i]).coerceIn(0f, 1f)
                    val density = (baseDensity * (1f - darkFactor * 0.44f)).coerceIn(0f, 1f)
                    pixel = over(pixel, ink, fc * density * opacity)
                    if (darkFactor > 0.03f) {
                        pixel = over(pixel, smokedTint, fc * darkFactor * 0.36f)
                    }
                    // Crisp internal glass seam crease along RGB boundaries strictly inside foreground
                    if (fgInner[i] > 0.60f && inBand < 0.20f && x > 0 && y > 0) {
                        val c0 = shiftedInput[i]
                        val cL = shiftedInput[i - 1]
                        val cT = shiftedInput[i - MODEL_SIZE]
                        val gx = maxOf(
                            abs(((c0 ushr 16) and 0xff) - ((cL ushr 16) and 0xff)),
                            abs(((c0 ushr 8) and 0xff) - ((cL ushr 8) and 0xff)),
                            abs((c0 and 0xff) - (cL and 0xff)),
                        ) / 255f
                        val gy = maxOf(
                            abs(((c0 ushr 16) and 0xff) - ((cT ushr 16) and 0xff)),
                            abs(((c0 ushr 8) and 0xff) - ((cT ushr 8) and 0xff)),
                            abs((c0 and 0xff) - (cT and 0xff)),
                        ) / 255f
                        val seam = ((max(gx, gy) - 0.12f) / 0.22f).coerceIn(0f, 1f)
                        if (seam > 0.04f) {
                            pixel = over(pixel, seamTint, seam * 0.22f * (1f - inBand))
                        }
                    }
                }
                if (bi > 0.003f) {
                    pixel = over(pixel, ink, bi * opacity)
                }
                if (rimGlow[i] > 0.004f) {
                    val rimDamp = (1f - darkFactor * 0.85f).coerceIn(0.15f, 1f)
                    pixel = over(pixel, 0xffffff, rimGlow[i] * 0.20f * rimDamp)
                }

                val edgeCover = max(fc, bc)
                if (e <= 6f && edgeCover > 0.05f) {
                    val dx = (min(x, MODEL_SIZE - 1 - x) + 0.5f) * UNIT
                    val vertical = ((dx - dy) / 28f + 0.5f).coerceIn(0f, 1f)
                    val cornerFactor = (1f - abs(dx - dy) / 26f).coerceIn(0f, 1f) *
                        (1f - min(dx, dy) / 24f).coerceIn(0f, 1f)
                    val line = (1.28f - e).coerceIn(0f, 1f)
                    val glow = (1f - e / 5.5f).coerceIn(0f, 1f)
                    val outerRim = (0.06f + (rimPeak - 0.06f) * max(vertical, cornerFactor * 0.80f)) *
                        (0.88f + 0.24f * t) * line +
                        0.11f * max(vertical, cornerFactor * 0.55f) * glow * glow
                    if (outerRim > 0f) {
                        pixel = over(pixel, 0xffffff, outerRim * edgeCover * 0.85f)
                    }
                }
                out[i] = withAlpha(pixel, (pixel ushr 24) * plate.clip[i])
            }
        }
        return out
    }

    /**
     * Detects complex, heavily textured / glittery / photographic full-bleed icons (such as
     * temporary festive icon updates like gold-glitter McDonald's) where neural background removal
     * can punch mottled Swiss-cheese holes into the texture. Returning true lets [GlassDrawable.from]
     * fall back cleanly to the 3.5.3 full-bleed Liquid Glass renderer, preserving the full texture.
     */
    private fun isComplexTexturedFullBleed(
        inputPixels: IntArray,
        coverageMap: FloatArray,
        cutoutAlpha: FloatArray?,
    ): Boolean {
        if (cutoutAlpha != null) return false
        var ringCount = 0
        var ringHf = 0
        var ringCovSum = 0.0
        var allCount = 0
        var allTv = 0

        val padLo = 24
        val padHi = MODEL_SIZE - 24
        val ctrLo = 100
        val ctrHi = MODEL_SIZE - 100

        for (y in padLo until padHi - 3 step 2) {
            val row = y * MODEL_SIZE
            val row2 = (y + 2) * MODEL_SIZE
            val row3 = (y + 3) * MODEL_SIZE
            val yInCenter = y in ctrLo until ctrHi
            for (x in padLo until padHi - 3 step 2) {
                val i = row + x
                val a0 = coverageMap[i]
                val tv = abs(a0 - coverageMap[i + 3]) + abs(a0 - coverageMap[row3 + x])
                allCount++
                if (tv > 0.35f) allTv++

                if (!(yInCenter && x in ctrLo until ctrHi)) {
                    ringCount++
                    ringCovSum += a0
                    val l0 = fastLuma(inputPixels[i])
                    val lx = fastLuma(inputPixels[i + 2])
                    val ly = fastLuma(inputPixels[row2 + x])
                    if (abs(l0 - lx) + abs(l0 - ly) > 0.14f) ringHf++
                }
            }
        }
        if (ringCount == 0 || allCount == 0) return false
        val inputRingHf = ringHf.toFloat() / ringCount
        val ringCovMean = (ringCovSum / ringCount).toFloat()
        val alphaAllTv = allTv.toFloat() / allCount
        return (inputRingHf > 0.16f && ringCovMean > 0.30f) ||
            (inputRingHf > 0.12f && alphaAllTv > 0.095f && ringCovMean > 0.45f)
    }

    private fun fastLuma(c: Int): Float =
        (0.299f * ((c ushr 16) and 0xff) + 0.587f * ((c ushr 8) and 0xff) + 0.114f * (c and 0xff)) / 255f

    private fun fastChroma(c: Int): Float {
        val r = (c ushr 16) and 0xff
        val g = (c ushr 8) and 0xff
        val b = c and 0xff
        return (maxOf(r, g, b) - minOf(r, g, b)) / 255f
    }

    /**
     * Detects split white-header + vivid chromatic-body icons (such as AlipayHK) where the white
     * top header causes the neural model's border prior to keep the white glyph uncolored.
     */
    private fun detectSplitHeaderGradient(pixels: IntArray): Boolean {
        var topSatSum = 0.0
        var topLumaSum = 0.0
        var topN = 0
        for (y in 4 until 24 step 2) {
            val row = y * MODEL_SIZE
            for (x in 32 until MODEL_SIZE - 32 step 4) {
                val c = pixels[row + x]
                topSatSum += fastChroma(c)
                topLumaSum += fastLuma(c)
                topN++
            }
        }
        if (topN == 0 || topSatSum / topN >= 0.12 || topLumaSum / topN <= 0.85) return false

        var lrSatSum = 0.0
        var lrN = 0
        for (y in 130 until 360 step 3) {
            val row = y * MODEL_SIZE
            for (x in 4 until 16 step 3) {
                lrSatSum += fastChroma(pixels[row + x])
                lrN++
            }
            for (x in MODEL_SIZE - 16 until MODEL_SIZE - 4 step 3) {
                lrSatSum += fastChroma(pixels[row + x])
                lrN++
            }
        }
        return lrN > 0 && lrSatSum / lrN > 0.45
    }

    /**
     * Restores the local left-to-right body gradient onto uncolored pure-white glyph strokes in
     * split white-header + chromatic-body icons (e.g. AlipayHK '支'). When one side edge is touched
     * by the white glyph stroke itself, seamlessly falls back to the opposite chromatic edge.
     */
    private fun applySplitHeaderGradientRecovery(inputPixels: IntArray, fgColor: IntArray) {
        val leftR = FloatArray(MODEL_SIZE)
        val leftG = FloatArray(MODEL_SIZE)
        val leftB = FloatArray(MODEL_SIZE)
        val rightR = FloatArray(MODEL_SIZE)
        val rightG = FloatArray(MODEL_SIZE)
        val rightB = FloatArray(MODEL_SIZE)

        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            var lr = 0f; var lg = 0f; var lb = 0f
            var rr = 0f; var rg = 0f; var rb = 0f
            for (x in 4 until 14) {
                val c = inputPixels[row + x]
                lr += ((c ushr 16) and 0xff) / 255f
                lg += ((c ushr 8) and 0xff) / 255f
                lb += (c and 0xff) / 255f
            }
            for (x in MODEL_SIZE - 14 until MODEL_SIZE - 4) {
                val c = inputPixels[row + x]
                rr += ((c ushr 16) and 0xff) / 255f
                rg += ((c ushr 8) and 0xff) / 255f
                rb += (c and 0xff) / 255f
            }
            lr /= 10f; lg /= 10f; lb /= 10f
            rr /= 10f; rg /= 10f; rb /= 10f
            val lSat = maxOf(lr, lg, lb) - minOf(lr, lg, lb)
            val rSat = maxOf(rr, rg, rb) - minOf(rr, rg, rb)
            if (rSat < 0.22f && lSat >= 0.30f) {
                rr = lr; rg = lg; rb = lb
            } else if (lSat < 0.22f && rSat >= 0.30f) {
                lr = rr; lg = rg; lb = rb
            }
            leftR[y] = lr; leftG[y] = lg; leftB[y] = lb
            rightR[y] = rr; rightG[y] = rg; rightB[y] = rb
        }

        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            val lr = leftR[y]; val lg = leftG[y]; val lb = leftB[y]
            val rr = rightR[y]; val rg = rightG[y]; val rb = rightB[y]
            for (x in 0 until MODEL_SIZE) {
                val tx = x.toFloat() / (MODEL_SIZE - 1)
                val br = lr * (1f - tx) + rr * tx
                val bg = lg * (1f - tx) + rg * tx
                val bb = lb * (1f - tx) + rb * tx
                val rowSat = maxOf(br, bg, bb) - minOf(br, bg, bb)
                if (rowSat <= 0.30f) continue

                val i = row + x
                val fg = fgColor[i]
                val fgSat = fastChroma(fg)
                val fgLuma = fastLuma(fg)
                if (fgSat >= 0.20f || fgLuma <= 0.70f) continue

                val orig = inputPixels[i]
                val origSat = fastChroma(orig)
                val origLuma = fastLuma(orig)
                val w = smoothstep(0.30f, 0.50f, rowSat) *
                    (1f - smoothstep(0.08f, 0.20f, fgSat)) *
                    smoothstep(0.70f, 0.88f, fgLuma) *
                    (1f - smoothstep(0.08f, 0.22f, origSat)) *
                    smoothstep(0.75f, 0.90f, origLuma)
                if (w > 0.01f) {
                    val fr = ((fg ushr 16) and 0xff) / 255f
                    val fgC = ((fg ushr 8) and 0xff) / 255f
                    val fbC = (fg and 0xff) / 255f
                    val nr = ((fr * (1f - w) + br * w).coerceIn(0f, 1f) * 255f).roundToInt()
                    val ng = ((fgC * (1f - w) + bg * w).coerceIn(0f, 1f) * 255f).roundToInt()
                    val nb = ((fbC * (1f - w) + bb * w).coerceIn(0f, 1f) * 255f).roundToInt()
                    fgColor[i] = (0xff shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }
    }

    /**
     * Detects light-pastel multi-quadrant map backgrounds (e.g. Amap 高德地图, Baidu Maps,
     * Amap Taokin) so their subtle road/park/water map blocks are preserved under the crisp
     * neural foreground instead of being flattened to a blank plate.
     */
    private fun detectMapStyleBackground(pixels: IntArray): Boolean {
        val xs = intArrayOf(16, 336, 16, 336)
        val ys = intArrayOf(16, 16, 336, 336)
        val mr = FloatArray(4)
        val mg = FloatArray(4)
        val mb = FloatArray(4)
        var nPastel = 0
        for (k in 0 until 4) {
            var sr = 0f; var sg = 0f; var sb = 0f; var cnt = 0
            for (y in ys[k] until ys[k] + 32 step 2) {
                val row = y * MODEL_SIZE
                for (x in xs[k] until xs[k] + 32 step 2) {
                    val c = pixels[row + x]
                    sr += ((c ushr 16) and 0xff) / 255f
                    sg += ((c ushr 8) and 0xff) / 255f
                    sb += (c and 0xff) / 255f
                    cnt++
                }
            }
            mr[k] = sr / cnt; mg[k] = sg / cnt; mb[k] = sb / cnt
            val luma = 0.299f * mr[k] + 0.587f * mg[k] + 0.114f * mb[k]
            val sat = maxOf(mr[k], mg[k], mb[k]) - minOf(mr[k], mg[k], mb[k])
            if (luma < 0.72f || sat > 0.62f) return false
            if (sat > 0.06f) nPastel++
        }
        val topSame = maxOf(abs(mr[0] - mr[1]), abs(mg[0] - mg[1]), abs(mb[0] - mb[1])) < 0.06f
        val botSame = maxOf(abs(mr[2] - mr[3]), abs(mg[2] - mg[3]), abs(mb[2] - mb[3])) < 0.06f
        if (topSame && botSame) return false
        var maxDiff = 0f
        for (i in 0 until 4) {
            for (j in i + 1 until 4) {
                val d = maxOf(abs(mr[i] - mr[j]), abs(mg[i] - mg[j]), abs(mb[i] - mb[j]))
                if (d > maxDiff) maxDiff = d
            }
        }
        return maxDiff > 0.10f && nPastel >= 2
    }

    private fun darkenMapPixel(c: Int): Int {
        val r = ((c ushr 16) and 0xff) / 255f
        val g = ((c ushr 8) and 0xff) / 255f
        val b = (c and 0xff) / 255f
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        val sr = (luma + (r - luma) * 1.45f).coerceIn(0f, 1f)
        val sg = (luma + (g - luma) * 1.45f).coerceIn(0f, 1f)
        val sb = (luma + (b - luma) * 1.45f).coerceIn(0f, 1f)
        val nr = ((sr * 0.32f).coerceIn(0f, 1f) * 255f).roundToInt()
        val ng = ((sg * 0.32f).coerceIn(0f, 1f) * 255f).roundToInt()
        val nb = ((sb * 0.32f).coerceIn(0f, 1f) * 255f).roundToInt()
        return (0xff shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    private fun medianBorderRgb(pixels: IntArray): Int {
        val rs = IntArray(512)
        val gs = IntArray(512)
        val bs = IntArray(512)
        var n = 0
        fun sample(x: Int, y: Int) {
            if (n >= 512) return
            val c = pixels[y * MODEL_SIZE + x]
            rs[n] = (c ushr 16) and 0xff
            gs[n] = (c ushr 8) and 0xff
            bs[n] = c and 0xff
            n++
        }
        // Top strip + upper left/right strips (matches model border prior, avoids bottom banners)
        for (x in 24 until MODEL_SIZE - 24 step 6) {
            sample(x, 8)
            sample(x, 16)
        }
        for (y in 24 until (MODEL_SIZE * 0.60f).toInt() step 6) {
            sample(8, y)
            sample(MODEL_SIZE - 9, y)
        }
        if (n == 0) return 0
        rs.sort(0, n)
        gs.sort(0, n)
        bs.sort(0, n)
        val mid = n / 2
        return (0xff shl 24) or (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
    }

    private fun colorDiff(a: Int, b: Int): Int =
        maxOf(abs(a.r() - b.r()), abs(a.g() - b.g()), abs(a.b() - b.b()))

    /**
     * Rasterizes [raw] into a full-bleed 384x384 opaque ARGB pixel array matching the training
     * geometry. Distinguishes between:
     * 1. Pre-masked squircle icons (opaque edge midpoints, transparent corners) -> edge-extended fill.
     * 2. Transparent-background cutout icons (transparent edge midpoints, e.g. 心赏 `me.gkd.xs.ps`)
     *    -> composited onto a clean high-contrast neutral canvas with [RasterInput.cutoutAlpha] saved
     *    so the cutout can never be erased or flood-filled with its own foreground color.
     */
    private fun rasterizeFullBleed384(raw: Drawable): RasterInput? {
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

            if (!hasTransparentPixels(pixels)) {
                return RasterInput(pixels, null)
            }

            val metrics = measureArtworkMetrics(pixels, MODEL_SIZE) ?: return RasterInput(pixels, null)

            if (!metrics.isTile) {
                // Free-form transparent cutout icon (e.g. 心赏, circles, triangles, folded docs):
                // normalize optical visual weight (0.63 / sqrt(fill)) and nudge toward alpha center of mass.
                val reframed = reframeCutoutOptically(bitmap, metrics)
                try {
                    reframed.getPixels(pixels, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)
                } finally {
                    reframed.recycle()
                }
                val cutoutAlpha = FloatArray(PIXELS) { (pixels[it] ushr 24) / 255f }
                val backdrop = chooseCutoutBackdrop(pixels)
                compositeOverSolid(pixels, backdrop)
                return RasterInput(pixels, cutoutAlpha)
            }

            // Solid pre-masked squircle tile: if padded inside transparent margins, crop to tile bounds first.
            if (metrics.width < MODEL_SIZE - 4 || metrics.height < MODEL_SIZE - 4) {
                val cropped = Bitmap.createBitmap(MODEL_SIZE, MODEL_SIZE, Bitmap.Config.ARGB_8888)
                try {
                    val c = Canvas(cropped)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                    val srcRect = Rect(metrics.left, metrics.top, metrics.right + 1, metrics.bottom + 1)
                    val dstRect = RectF(0f, 0f, MODEL_SIZE.toFloat(), MODEL_SIZE.toFloat())
                    c.drawBitmap(bitmap, srcRect, dstRect, paint)
                    cropped.getPixels(pixels, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)
                } finally {
                    cropped.recycle()
                }
            }

            // Pre-masked squircle with opaque edges and transparent corners
            extendOpaqueBorder(pixels, MODEL_SIZE)
            RasterInput(pixels, null)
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

    private fun hasTransparentPixels(pixels: IntArray): Boolean {
        var transparent = 0
        for (i in 0 until PIXELS step 16) {
            if ((pixels[i] ushr 24) < 245) transparent++
        }
        return transparent * 200 > PIXELS / 16
    }

    private class ArtworkMetrics(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val cx: Float,
        val cy: Float,
        val fill: Float,
        val isTile: Boolean,
    ) {
        val width: Int get() = right - left + 1
        val height: Int get() = bottom - top + 1
    }

    /**
     * Measures alpha-weighted bounds (ignoring low-opacity drop shadows < 0.32), visual center of
     * mass, fill ratio, and whether the artwork is a full-bleed square/squircle tile (dense fill > 0.90,
     * near-square aspect ratio, and >= 24/32 solid pixels along all 4 inset edges) vs a free-form logo.
     */
    private fun measureArtworkMetrics(pixels: IntArray, side: Int): ArtworkMetrics? {
        var left = side
        var top = side
        var right = -1
        var bottom = -1
        var mass = 0.0
        var mx = 0.0
        var my = 0.0
        for (y in 0 until side) {
            val row = y * side
            for (x in 0 until side) {
                val w = (pixels[row + x] ushr 24) / 255.0
                if (w < 0.32) continue
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                bottom = y
                mass += w
                mx += (x + 0.5) * w
                my += (y + 0.5) * w
            }
        }
        if (mass <= 0.0 || right < left || bottom < top) return null
        val bw = right - left + 1
        val bh = bottom - top + 1
        val fill = (mass / (bw.toDouble() * bh.toDouble())).toFloat()
        var isTile = fill > 0.90f && abs(ln(bw.toDouble() / bh.toDouble())) < 0.08
        for (s in 0 until 4) {
            if (!isTile) break
            var solid = 0
            for (i in 0 until 32) {
                val a = (i + 0.5) / 32.0
                val b = if (s < 2) 0.05 else 0.95
                val px = (left + ((if (s % 2 == 1) a else b) * bw).toInt()).coerceIn(0, side - 1)
                val py = (top + ((if (s % 2 == 1) b else a) * bh).toInt()).coerceIn(0, side - 1)
                if ((pixels[py * side + px] ushr 24) > 180) solid++
            }
            if (solid < 24) isTile = false
        }
        return ArtworkMetrics(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            cx = (mx / mass).toFloat(),
            cy = (my / mass).toFloat(),
            fill = fill,
            isTile = isTile,
        )
    }

    /**
     * Reframes a free-form transparent cutout onto a [MODEL_SIZE]x[MODEL_SIZE] canvas using
     * area-normalized optical scaling (`0.63 / sqrt(fill)`) and subtle center-of-mass nudging.
     */
    private fun reframeCutoutOptically(source: Bitmap, m: ArtworkMetrics): Bitmap {
        val out = Bitmap.createBitmap(MODEL_SIZE, MODEL_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val span = max(m.width, m.height).toFloat().coerceAtLeast(1f)
        val fit = 0.94f * (0.63f / sqrt(m.fill.coerceAtLeast(0.08f))).coerceIn(0.69f, 0.79f)
        val scale = (MODEL_SIZE * 0.875f * fit) / span
        val midX = (m.left + m.right + 1) * 0.5f
        val midY = (m.top + m.bottom + 1) * 0.5f
        val maxNudge = MODEL_SIZE * 0.025f
        val offX = ((midX - m.cx) * scale * 0.45f).coerceIn(-maxNudge, maxNudge)
        val offY = ((midY - m.cy) * scale * 0.45f).coerceIn(-maxNudge, maxNudge)
        val matrix = Matrix().apply {
            postTranslate(-midX, -midY)
            postScale(scale, scale)
            postTranslate(MODEL_SIZE * 0.5f + offX, MODEL_SIZE * 0.5f + offY)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, matrix, paint)
        return out
    }

    private fun chooseCutoutBackdrop(pixels: IntArray): Int {
        var lumaSum = 0.0
        var chromaSum = 0.0
        var count = 0
        for (i in 0 until PIXELS step 4) {
            val c = pixels[i]
            if ((c ushr 24) < 128) continue
            lumaSum += c.y()
            chromaSum += c.chroma()
            count++
        }
        if (count == 0) return 0xffffff
        val meanLuma = lumaSum / count
        val meanChroma = chromaSum / count
        // Bright white/silver cutout -> dark backdrop; colored/dark cutout -> white backdrop
        return if (meanLuma >= 195.0 && meanChroma < 40.0) 0x181a1f else 0xffffff
    }

    private fun compositeOverSolid(pixels: IntArray, bg: Int) {
        val br = (bg ushr 16) and 0xff
        val bgG = (bg ushr 8) and 0xff
        val bb = bg and 0xff
        for (i in pixels.indices) {
            val src = pixels[i]
            val a = src ushr 24
            if (a >= 255) continue
            val inv = 255 - a
            val r = (((src ushr 16) and 0xff) * a + br * inv + 127) / 255
            val g = (((src ushr 8) and 0xff) * a + bgG * inv + 127) / 255
            val b = ((src and 0xff) * a + bb * inv + 127) / 255
            pixels[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /** Fast 2-pass nearest-opaque color propagation into transparent squircle corners. */
    private fun extendOpaqueBorder(pixels: IntArray, side: Int) {
        val dist = IntArray(side * side) { if ((pixels[it] ushr 24) >= 245) 0 else 1_000_000 }
        val filled = IntArray(side * side) { pixels[it] or (0xff shl 24) }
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

    /**
     * Checks whether [bannerFb] contains a genuine promotional bottom banner (area >= 4.5% and
     * vertical centroid in the lower third). If present, smoothly erases the banner across all
     * supplied [layers] and returns the banner's top Y coordinate; otherwise returns null.
     */
    private fun eraseBannerIfPresent(bannerFb: FloatBuffer, vararg layers: FloatArray): Int? {
        var count = 0
        var ySum = 0.0
        var minY = MODEL_SIZE
        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            for (x in 0 until MODEL_SIZE) {
                val p = bannerFb.get(row + x).coerceIn(0f, 1f)
                if (p > 0.40f) {
                    count++
                    ySum += y
                    if (y < minY) minY = y
                }
            }
        }
        if (count < PIXELS * 0.045f) return null
        val meanY = ySum / count
        if (meanY < MODEL_SIZE * 0.62) return null

        // Estimate robust top edge of banner using 15th-percentile row of banner pixels
        val rowHits = IntArray(MODEL_SIZE)
        for (y in minY until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            var hits = 0
            for (x in 0 until MODEL_SIZE) {
                if (bannerFb.get(row + x) > 0.40f) hits++
            }
            rowHits[y] = hits
        }
        var bannerTop = minY
        for (y in minY until MODEL_SIZE) {
            if (rowHits[y] >= MODEL_SIZE / 4) {
                bannerTop = y
                break
            }
        }

        for (i in 0 until PIXELS) {
            val p = bannerFb.get(i).coerceIn(0f, 1f)
            if (p <= 0.25f) continue
            val keep = (1f - (p - 0.25f) / 0.25f).coerceIn(0f, 1f)
            for (layer in layers) layer[i] *= keep
        }
        return bannerTop
    }

    /**
     * Computes the exact downward pixel shift for the remaining main subject after banner removal:
     * - Bottom-cropped mascot/subject (bottom edge touches [bannerTop]): docks flush to the bottom
     *   edge of the tile so the subject itself cleanly covers the former banner zone.
     * - Floating logo (clear gap above [bannerTop]): centers optically around vertical midpoint.
     */
    private fun computeDownwardShift(mask: FloatArray, bannerTop: Int): Int {
        var yTop = MODEL_SIZE
        var yBot = -1
        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            var active = 0
            for (x in 0 until MODEL_SIZE) {
                if (mask[row + x] > 0.30f) active++
            }
            if (active >= 6) {
                if (y < yTop) yTop = y
                if (y > yBot) yBot = y
            }
        }
        if (yBot <= yTop) return 0

        // Case 2: subject bottom was directly cut/occluded by the banner -> dock flush to bottom edge
        if (yBot >= bannerTop - 14) {
            return (MODEL_SIZE - 1 - yBot).coerceIn(0, (MODEL_SIZE * 0.32f).roundToInt())
        }
        // Case 1: floating logo pushed upward by banner -> shift down to optical center
        val centerY = (yTop + yBot) * 0.5f
        if (centerY >= MODEL_SIZE * 0.48f) return 0
        val maxSafe = ((MODEL_SIZE * 0.88f).roundToInt() - yBot).coerceAtLeast(0)
        return (MODEL_SIZE * 0.50f - centerY).roundToInt().coerceIn(0, maxSafe)
    }

    private fun shiftFloatDown(src: FloatArray, dy: Int): FloatArray {
        val dst = FloatArray(PIXELS)
        val count = (MODEL_SIZE - dy) * MODEL_SIZE
        if (count > 0) System.arraycopy(src, 0, dst, dy * MODEL_SIZE, count)
        return dst
    }

    private fun shiftIntDown(src: IntArray, dy: Int): IntArray {
        val dst = IntArray(PIXELS)
        val count = (MODEL_SIZE - dy) * MODEL_SIZE
        if (count > 0) System.arraycopy(src, 0, dst, dy * MODEL_SIZE, count)
        return dst
    }

    private fun erodeMinSeparable(src: FloatArray, radius: Int): FloatArray {
        val tmp = FloatArray(PIXELS)
        val out = FloatArray(PIXELS)
        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            for (x in 0 until MODEL_SIZE) {
                var m = 1f
                val x0 = max(0, x - radius)
                val x1 = min(MODEL_SIZE - 1, x + radius)
                for (xx in x0..x1) {
                    val v = src[row + xx]
                    if (v < m) m = v
                }
                tmp[row + x] = m
            }
        }
        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            val y0 = max(0, y - radius)
            val y1 = min(MODEL_SIZE - 1, y + radius)
            for (x in 0 until MODEL_SIZE) {
                var m = 1f
                for (yy in y0..y1) {
                    val v = tmp[yy * MODEL_SIZE + x]
                    if (v < m) m = v
                }
                out[row + x] = m
            }
        }
        return out
    }

    private fun dilateMaxSeparable(src: FloatArray, radius: Int): FloatArray {
        val tmp = FloatArray(PIXELS)
        val out = FloatArray(PIXELS)
        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            for (x in 0 until MODEL_SIZE) {
                var m = 0f
                val x0 = max(0, x - radius)
                val x1 = min(MODEL_SIZE - 1, x + radius)
                for (xx in x0..x1) {
                    val v = src[row + xx]
                    if (v > m) m = v
                }
                tmp[row + x] = m
            }
        }
        for (y in 0 until MODEL_SIZE) {
            val row = y * MODEL_SIZE
            val y0 = max(0, y - radius)
            val y1 = min(MODEL_SIZE - 1, y + radius)
            for (x in 0 until MODEL_SIZE) {
                var m = 0f
                for (yy in y0..y1) {
                    val v = tmp[yy * MODEL_SIZE + x]
                    if (v > m) m = v
                }
                out[row + x] = m
            }
        }
        return out
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun withAlpha(c: Int, a: Float): Int =
        (c and 0xffffff) or (a.roundToInt().coerceIn(0, 255) shl 24)

    private fun over(base: Int, ink: Int, amount: Float): Int {
        val a = amount.coerceIn(0f, 1f)
        if (a <= 0f) return base
        val sum = a + (base ushr 24) * (1f - a) / 255f
        if (sum <= 0f) return 0
        return withAlpha(mix(base, ink, a / sum), sum * 255f)
    }
}

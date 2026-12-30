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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
    private const val MODEL_FILE_NAME = "guided_glass_v3_pure_layers.onnx"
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

        val requestedOutputs = buildSet {
            add("dark_layers")
            if (resolvedMode != GlassMode.COLOR_DARK) add("clear_layers")
            if (removeBottomBanner && ortSession.outputNames.contains("bottom_banner")) add("bottom_banner")
        }

        concurrencyGate.acquire()
        return try {
            val env = OrtEnvironment.getEnvironment()
            val shape = longArrayOf(1, 3, MODEL_SIZE.toLong(), MODEL_SIZE.toLong())
            OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
                ortSession.run(mapOf("orig" to tensor), requestedOutputs).use { result ->
                    val darkFb = (result.get("dark_layers").orElse(null) as? OnnxTensor)?.floatBuffer ?: return null
                    val clearFb = if (resolvedMode != GlassMode.COLOR_DARK) {
                        (result.get("clear_layers").orElse(null) as? OnnxTensor)?.floatBuffer ?: return null
                    } else null
                    val bannerFb = if (requestedOutputs.contains("bottom_banner")) {
                        (result.get("bottom_banner").orElse(null) as? OnnxTensor)?.floatBuffer
                    } else null
                    val outPixels = if (resolvedMode == GlassMode.COLOR_DARK) {
                        compositeDarkGlass(darkFb, inputPixels, rasterInput.cutoutAlpha, bannerFb)
                    } else {
                        compositeClearGlass(darkFb, clearFb!!, resolvedMode, rasterInput.cutoutAlpha, bannerFb)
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
     * Post-model 3.5.3 Dark Liquid Glass layer:
     * - Baseplate: exact 3.5.3 iPadOS 27 graphite gradient `mix(0x212122, 0x0e0e0f, t)` + crisp
     *   top/bottom specular refraction rim + dark side-wall refraction shade ([GlassTile.Plate]).
     * - Soft drop shadow behind neural foreground.
     * - Neural recolored foreground with subtle top-edge catchlight.
     * - Post-foreground outer glass specular rim & side-wall shade over full-bleed / banner edges.
     */
    private fun compositeDarkGlass(
        fb: FloatBuffer,
        inputPixels: IntArray,
        cutoutAlpha: FloatArray?,
        bannerFb: FloatBuffer?,
    ): IntArray? {
        var alphaMap = FloatArray(PIXELS)
        var fgColor = IntArray(PIXELS)
        val bgRgb = medianBorderRgb(inputPixels)
        val bgHsv = FloatArray(3)
        Color.RGBToHSV((bgRgb ushr 16) and 0xff, (bgRgb ushr 8) and 0xff, bgRgb and 0xff, bgHsv)
        val hasVividBg = bgHsv[1] >= 0.35f && bgHsv[2] >= 0.28f
        val origHsv = FloatArray(3)
        val predHsv = FloatArray(3)

        var alphaSum = 0.0
        var fgTotal = 0
        var neutralFg = 0
        for (i in 0 until PIXELS) {
            val r = (fb.get(i).coerceIn(0f, 1f) * 255f).roundToInt()
            val g = (fb.get(PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
            val b = (fb.get(2 * PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
            var a = ((fb.get(3 * PIXELS + i).coerceIn(0f, 1f) - 0.08f) / 0.92f).coerceIn(0f, 1f)
            if (cutoutAlpha != null) {
                val srcA = cutoutAlpha[i]
                a = if (srcA < 0.02f) 0f else max(a, srcA)
            }
            alphaMap[i] = a
            fgColor[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            alphaSum += a
            if (a > 0.35f) {
                fgTotal++
                val orig = inputPixels[i]
                val oMax = maxOf((orig ushr 16) and 0xff, (orig ushr 8) and 0xff, orig and 0xff)
                val oMin = minOf((orig ushr 16) and 0xff, (orig ushr 8) and 0xff, orig and 0xff)
                if (oMax - oMin < 52) neutralFg++
            }
        }
        // Safety net: if neural mask is nearly empty, let legacy renderer handle it.
        if (alphaSum / PIXELS < 0.012) return null

        // True when the original icon is a 2-tone monochrome logo/text on a vivid brand background
        // (e.g. WeChat green, WhatsApp green, PSBC green, Alipay blue, Meituan yellow, YouTube red).
        val isMonoOnVividBg = hasVividBg && fgTotal > 64 && (neutralFg.toFloat() / fgTotal) >= 0.78f

        // Exact Brand-Hue Lock: eliminates neural hue drift (e.g. green -> cyan-blue) and ensures
        // 2-tone monochrome logos on vivid backgrounds always inherit the exact brand hue.
        for (i in 0 until PIXELS) {
            if (alphaMap[i] <= 0.05f) continue
            val orig = inputPixels[i]
            val pred = fgColor[i]
            Color.RGBToHSV((orig ushr 16) and 0xff, (orig ushr 8) and 0xff, orig and 0xff, origHsv)
            Color.RGBToHSV((pred ushr 16) and 0xff, (pred ushr 8) and 0xff, pred and 0xff, predHsv)
            if (origHsv[1] >= 0.25f && origHsv[2] >= 0.18f && predHsv[1] >= 0.18f) {
                // Case 1: Original foreground pixel was already vivid -> lock exact original hue
                predHsv[0] = origHsv[0]
                fgColor[i] = Color.HSVToColor(0xff, predHsv)
            } else if (hasVividBg && origHsv[1] < 0.22f) {
                if (isMonoOnVividBg || predHsv[1] >= 0.10f) {
                    // Case 2: Monochrome brand glyph on vivid bg (or recolored by model) -> lock exact bg brand hue
                    predHsv[0] = bgHsv[0]
                    predHsv[1] = max(predHsv[1], bgHsv[1] * 0.88f).coerceIn(0f, 1f)
                    predHsv[2] = max(predHsv[2], max(bgHsv[2], 0.80f)).coerceIn(0f, 1f)
                    fgColor[i] = Color.HSVToColor(0xff, predHsv)
                }
            }
        }

        // Optional bottom-banner removal + zero-blur downward subject recentering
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

        val plate = plateFor(GlassMode.COLOR_DARK)
        val out = IntArray(PIXELS)

        fun alphaAt(x: Int, y: Int): Float =
            if (x in 0 until MODEL_SIZE && y in 0 until MODEL_SIZE) alphaMap[y * MODEL_SIZE + x] else 0f

        for (y in 0 until MODEL_SIZE) {
            val dy = (min(y, MODEL_SIZE - 1 - y) + 0.5f) * UNIT
            val t = (y + 0.5f) / MODEL_SIZE
            val row = y * MODEL_SIZE
            for (x in 0 until MODEL_SIZE) {
                val i = row + x
                val e = plate.distance[i]
                if (e < -UNIT * 0.5f) continue

                var pixel = plate.pixels[i]
                val a = alphaMap[i]

                // 3.5.3 soft drop shadow behind floating foreground
                if (a < 0.99f) {
                    val shadow = (alphaAt(x, y - SHADOW_SHIFT) +
                        alphaAt(x - SHADOW_SHIFT, y - SHADOW_SHIFT) +
                        alphaAt(x + SHADOW_SHIFT, y - SHADOW_SHIFT) +
                        alphaAt(x, y - SHADOW_SHIFT * 2)) * 0.25f
                    if (shadow > 0.005f) {
                        pixel = over(pixel, 0x000000, shadow * 0.14f * (1f - a))
                    }
                }

                // Neural foreground with subtle top-edge specular catchlight (matching 3.5.3)
                if (a > 0.003f) {
                    val topRim = (1f - alphaAt(x, y - STEP)) * a
                    val lit = mix(fgColor[i], 0xffffff, topRim * 0.06f)
                    pixel = over(pixel, lit, a)

                    // Re-apply 3.5.3 outer Liquid Glass lens rim & dark side-wall refraction
                    // proportionally to foreground coverage so full-bleed / banner edges stay
                    // wrapped inside the exact same physical glass lens.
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
     * Post-model 3.5.3 Clear Light / Clear Dark Liquid Glass layer:
     * - Uses `dark_layers` (`alpha`, `fg_rgb`) as the authoritative, non-entangled foreground matte
     *   and color source (eliminating Clear-head dropouts on mascots/portraits like 豆包/闲鱼 and
     *   full-white background leaks on dark-gradient icons like Manage passwords / Find device).
     * - Uses `clear_layers` (`band_cov`, `band_ink`) solely for frosted calendar/banner strips.
     * - Applies 3.5.3's exact translucent `GlassTile.Plate` (`0x26ffffff` / `0x7604060a`),
     *   luminous frosted glass ink (`clearInk` / `clearOpacity`) with 3.5.3 perceptual lifting,
     *   `GlassTile.Rim` bevel (`0.84f`) + narrow-stroke ridge boost + internal color-boundary specular.
     */
    private fun compositeClearGlass(
        darkFb: FloatBuffer,
        clearFb: FloatBuffer,
        mode: GlassMode,
        cutoutAlpha: FloatArray?,
        bannerFb: FloatBuffer?,
    ): IntArray? {
        var fgCov = FloatArray(PIXELS)
        var fgColor = IntArray(PIXELS)
        var bandCov = FloatArray(PIXELS)
        var bandInk = FloatArray(PIXELS)
        val fgWeights = IntArray(PIXELS)

        var covSum = 0.0
        for (i in 0 until PIXELS) {
            val dr = (darkFb.get(i).coerceIn(0f, 1f) * 255f).roundToInt()
            val dg = (darkFb.get(PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
            val db = (darkFb.get(2 * PIXELS + i).coerceIn(0f, 1f) * 255f).roundToInt()
            var dAlpha = ((darkFb.get(3 * PIXELS + i).coerceIn(0f, 1f) - 0.08f) / 0.92f).coerceIn(0f, 1f)

            var bc = ((clearFb.get(PIXELS + i).coerceIn(0f, 1f) - 0.35f) / 0.65f).coerceIn(0f, 1f)
            var bi = ((clearFb.get(2 * PIXELS + i).coerceIn(0f, 1f) - 0.22f) / 0.78f).coerceIn(0f, 1f)
            if (bc <= 0.05f) bi = 0f

            if (cutoutAlpha != null) {
                val srcA = cutoutAlpha[i]
                if (srcA < 0.02f) {
                    dAlpha = 0f; bc = 0f; bi = 0f
                } else {
                    dAlpha = max(dAlpha, srcA)
                }
            }

            // Inside a real frosted band, let crisp white bandInk sit on top of the frosted strip;
            // outside bands, dark_layers.alpha is the crisp, non-entangled foreground mask.
            val fc = if (bc > 0.35f) bi else dAlpha
            fgCov[i] = fc
            fgColor[i] = (0xff shl 24) or (dr shl 16) or (dg shl 8) or db
            bandCov[i] = bc
            bandInk[i] = bi
            covSum += max(fc, bc)
        }
        if (covSum / PIXELS < 0.012) return null

        // Optional bottom-banner removal + zero-blur downward subject recentering
        if (bannerFb != null) {
            val bannerTop = eraseBannerIfPresent(bannerFb, fgCov, bandCov, bandInk)
            if (bannerTop != null) {
                val shiftY = computeDownwardShift(fgCov, bannerTop)
                if (shiftY >= 4) {
                    fgCov = shiftFloatDown(fgCov, shiftY)
                    fgColor = shiftIntDown(fgColor, shiftY)
                    bandCov = shiftFloatDown(bandCov, shiftY)
                    bandInk = shiftFloatDown(bandInk, shiftY)
                }
            }
        }
        for (i in 0 until PIXELS) {
            fgWeights[i] = (fgCov[i] * 255f).roundToInt().coerceIn(0, 255)
        }

        val plate = plateFor(mode)
        val rim = GlassTile.Rim(fgWeights, MODEL_SIZE)
        val out = IntArray(PIXELS)
        val light = mode == GlassMode.LIGHT
        val bandTint = if (light) 0x18202c else 0x04060a
        val bandAlphaScale = if (light) 0.26f else 0.38f
        val rimPeak = if (light) 0.28f else 0.24f

        fun fgAt(x: Int, y: Int): Float =
            if (x in 0 until MODEL_SIZE && y in 0 until MODEL_SIZE) fgCov[y * MODEL_SIZE + x] else 0f

        fun colAt(x: Int, y: Int): Int =
            if (x in 0 until MODEL_SIZE && y in 0 until MODEL_SIZE) fgColor[y * MODEL_SIZE + x] else 0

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
                val fc = fgCov[i]
                val bc = bandCov[i]
                val bi = bandInk[i]

                // Frosted translucent glass band (calendar headers / bottom banners)
                if (bc > 0.005f) {
                    pixel = over(pixel, bandTint, bc * bandAlphaScale)
                }

                // 3.5.3 drop shadow behind foreground silhouette
                if (fc < 0.99f && bc < 0.95f) {
                    val shadow = (fgAt(x, y - SHADOW_SHIFT) +
                        fgAt(x - SHADOW_SHIFT, y - SHADOW_SHIFT) +
                        fgAt(x + SHADOW_SHIFT, y - SHADOW_SHIFT) +
                        fgAt(x, y - SHADOW_SHIFT * 2)) * 0.25f
                    if (shadow > 0.005f) {
                        pixel = over(pixel, 0x000000, shadow * 0.36f * (1f - fc) * (1f - bc * 0.7f))
                    }
                }

                // Luminous 3.5.3 frosted white glass ink with perceptual color lifting
                if (fc > 0.003f) {
                    val c = fgColor[i]
                    val yNorm = c.y() / 255f
                    val maxCh = maxOf(c.r(), c.g(), c.b()) / 255f
                    val chroma = c.chroma() / 255f
                    val perceptual = 0.45f * yNorm + 0.55f * maxCh
                    // Keep dark neutral details (eyes/pupils/outlines) distinct while lifting
                    // brand colors and white glyphs to crisp luminous 3.5.3 frosted white glass.
                    val density = if (maxCh < 0.24f && chroma < 0.12f) {
                        (0.24f + 1.4f * maxCh).coerceIn(0.24f, 0.58f)
                    } else {
                        (0.68f + 0.32f * perceptual).coerceIn(0.68f, 1.0f)
                    }
                    pixel = over(pixel, ink, fc * density * opacity)

                    // Subtle lower dark bevel edge (3.5.3 GlassTile.raster line 424)
                    val lower = (1f - fgAt(x, y + 3 * STEP)) * fc
                    if (lower > 0.01f) {
                        pixel = over(pixel, 0x101820, lower * 0.08f)
                    }

                    // 3.5.3 GlassTile.Rim outer bevel + narrow-stroke ridge + internal facet specular
                    var highlight = rim.light(x, y) * 0.84f * fc
                    if (fc > 0.08f && x >= STEP && y >= STEP && x < MODEL_SIZE - STEP && y < MODEL_SIZE - STEP) {
                        val across = max(fgWeights[i - STEP], fgWeights[i + STEP])
                        val down = max(fgWeights[i - STEP * MODEL_SIZE], fgWeights[i + STEP * MODEL_SIZE])
                        val ridge = max(0, fgWeights[i] - min(across, down)) / 255f
                        highlight = max(highlight, ridge * 0.84f * 0.65f)
                    }
                    if (fc > 0.40f) {
                        val wUp = min(fc, fgAt(x, y - STEP))
                        val wDn = min(fc, fgAt(x, y + STEP))
                        val wLt = min(fc, fgAt(x - STEP, y))
                        val wRt = min(fc, fgAt(x + STEP, y))
                        val dUp = colorDiff(c, colAt(x, y - STEP)) * wUp
                        val dDn = colorDiff(c, colAt(x, y + STEP)) * wDn
                        val dLt = colorDiff(c, colAt(x - STEP, y)) * wLt
                        val dRt = colorDiff(c, colAt(x + STEP, y)) * wRt
                        val peakDiff = maxOf(dUp, dDn, dLt, dRt)
                        if (peakDiff > 22f) {
                            val edgeStrength = ((peakDiff - 22f) / 96f).coerceIn(0f, 1f)
                            val upperBias = if (dUp >= dDn || dLt >= dRt) 1f else 0.70f
                            highlight = max(highlight, edgeStrength * upperBias * fc * 0.46f)
                        }
                    }
                    if (highlight > 0.004f) {
                        pixel = over(pixel, 0xffffff, highlight)
                    }
                }

                // Crisp white text/graphics on frosted bands
                if (bi > 0.003f && bc > 0.05f) {
                    pixel = over(pixel, ink, bi * opacity)
                }

                // Keep 3.5.3 outer glass lens specular rim crisp over edge-touching bands/artwork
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

            if (isTransparentBackgroundCutout(pixels, MODEL_SIZE)) {
                val cutoutAlpha = FloatArray(PIXELS) { (pixels[it] ushr 24) / 255f }
                val backdrop = chooseCutoutBackdrop(pixels)
                compositeOverSolid(pixels, backdrop)
                return RasterInput(pixels, cutoutAlpha)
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

    /**
     * Returns true when the icon has transparent edge midpoints (a free-floating cutout logo on a
     * transparent canvas) rather than an opaque rounded-rect/squircle with only transparent corners.
     */
    private fun isTransparentBackgroundCutout(pixels: IntArray, side: Int): Boolean {
        val inset = max(4, side / 32) // ~12 px inside from edge
        val mid = side / 2
        val probes = arrayOf(
            mid to inset,
            mid to (side - 1 - inset),
            inset to mid,
            (side - 1 - inset) to mid,
        )
        var transparentSides = 0
        for ((px, py) in probes) {
            var alphaSum = 0
            var count = 0
            for (dy in -2..2) {
                val y = (py + dy).coerceIn(0, side - 1)
                for (dx in -2..2) {
                    val x = (px + dx).coerceIn(0, side - 1)
                    alphaSum += pixels[y * side + x] ushr 24
                    count++
                }
            }
            if (alphaSum / count < 200) transparentSides++
        }
        return transparentSides >= 2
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

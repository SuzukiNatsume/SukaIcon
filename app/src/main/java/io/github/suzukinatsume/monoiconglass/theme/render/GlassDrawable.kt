package io.github.suzukinatsume.monoiconglass.theme.render

import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.VectorDrawable

internal class GlassDrawable private constructor(
    private val source: GlassMask?,
    private val mode: GlassMode,
    private val tint: IconTintFilter?,
    private val preRendered: Bitmap?,
) : Drawable() {
    constructor(source: GlassMask, mode: GlassMode, tint: IconTintFilter? = null) :
        this(source, mode, tint, null)

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var cached: Bitmap? = null
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Android drawable API")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val direct = preRendered
        if (direct != null) {
            canvas.drawBitmap(direct, null, bounds, paint)
            return
        }
        val w = bounds.width()
        val h = bounds.height()
        val mask = checkNotNull(source)
        val image = cached?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(
            GlassTile.render(mask, mode, w, h).also { tint?.apply(it) }, w, h, Bitmap.Config.ARGB_8888
        ).also { cached = it }
        canvas.drawBitmap(image, null, bounds, paint)
    }

    companion object {
        const val ICON_SIZE = 384

        private fun hasVector(layer: Drawable?): Boolean = when (layer) {
            is VectorDrawable -> true
            is DrawableWrapper -> hasVector(layer.drawable)
            is LayerDrawable -> (0 until layer.numberOfLayers).any { hasVector(layer.getDrawable(it)) }
            else -> false
        }

        // Classification and framing thresholds were calibrated on the original 2x192 grid.
        private const val ANALYSIS_SIZE = 384

        fun fallback(size: Int, mode: GlassMode, tint: IconTintFilter? = null): GlassDrawable =
            requireNotNull(from(AndroidFallback.drawable(), size, mode, tint))

        fun from(
            raw: Drawable,
            outputSize: Int,
            mode: GlassMode,
            tint: IconTintFilter? = null,
            useNeuralRenderer: Boolean = false,
            removeBottomBanner: Boolean = false,
        ): GlassDrawable? {
            if (useNeuralRenderer && NeuralGlassRenderer.isAvailable()) {
                NeuralGlassRenderer.render(raw, mode, tint, removeBottomBanner)?.let { bitmap ->
                    return GlassDrawable(null, mode, tint, bitmap)
                }
            }
            val size = ANALYSIS_SIZE
            val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            // Gravity and absolute insets use the adaptive drawable's intrinsic viewport.
            // Supersample through the canvas so fixed-size layers scale with that viewport.
            val viewport = if (raw is AdaptiveIconDrawable) {
                maxOf(raw.intrinsicWidth, raw.intrinsicHeight).takeIf { it > 0 } ?: size
            } else size
            val vectorSize = (outputSize * 4).coerceIn(size, 1024)
            var vectorImage: Bitmap? = null
            fun read(layer: Drawable, inset: Int, detail: Boolean = false): IntArray {
                val previous = layer.copyBounds()
                val target = if (detail) {
                    vectorImage ?: Bitmap.createBitmap(vectorSize, vectorSize, Bitmap.Config.ARGB_8888)
                        .also { vectorImage = it }
                } else image
                val canvas = Canvas(target)
                val sampleScale = target.width.toFloat() / viewport
                target.eraseColor(Color.TRANSPARENT)
                val saved = canvas.save()
                try {
                    canvas.scale(sampleScale, sampleScale)
                    layer.setBounds(-inset, -inset, viewport + inset, viewport + inset)
                    if (layer is BitmapDrawable) {
                        val filtering = layer.paint.isFilterBitmap
                        try {
                            layer.paint.isFilterBitmap = true
                            layer.draw(canvas)
                        } finally {
                            layer.paint.isFilterBitmap = filtering
                        }
                    } else layer.draw(canvas)
                    val side = target.width
                    val pixels = IntArray(side * side)
                    target.getPixels(pixels, 0, side, 0, 0, side, side)
                    return pixels
                } finally {
                    canvas.restoreToCount(saved)
                    layer.bounds = previous
                }
            }
            fun render(layer: Drawable, inset: Int, pixels: IntArray, mask: GlassMask): GlassDrawable {
                val framed = mask.framed(mode)
                val detailSize = (outputSize * 2).coerceIn(size, vectorSize)
                // Only replace raw, untransformed vector coverage. Segmented artwork and
                // reframed glyphs must keep their analyzed edges and optical bounds.
                if (detailSize > size && !framed.relief && framed.sparseSource && framed.coverage === mask.coverage &&
                    framed.color === pixels && hasVector(layer) &&
                    pixels.indices.all { framed.coverage[it] == pixels[it] ushr 24 }) {
                    val high = read(layer, inset, detail = true)
                    val colors = if (vectorSize == detailSize) high else Sampling.reduce(high, vectorSize, detailSize)
                    val detailed = Sampling.fit(framed, detailSize).copy(
                        color = colors, coverage = IntArray(colors.size) { colors[it] ushr 24 },
                    )
                    return GlassDrawable(detailed, mode, tint)
                }
                return GlassDrawable(framed, mode, tint)
            }
            try {
                if (raw is AdaptiveIconDrawable) {
                    val extra = (viewport * AdaptiveIconDrawable.getExtraInsetFraction()).toInt()
                    val background = raw.background?.let { read(it, extra) }
                    raw.foreground?.let {
                        // Always read foreground and background in the canonical 72dp launcher viewport
                        // so both layers stay pixel-aligned and hidden 108dp bleed strips never leak in.
                        val foreground = read(it, extra)
                        if (background != null) LegacyPlate.splitLayer(foreground, background, size)?.let { mask ->
                            return render(it, extra, foreground, mask)
                        }
                        GlassMask.analyze(foreground, size, background)?.let { mask ->
                            return render(it, extra, foreground, mask)
                        }
                    }
                }
                val pixels = read(raw, 0)
                if (raw is BitmapDrawable && maxOf(raw.bitmap.width, raw.bitmap.height) <= 192) {
                    LegacyPlate.inset(pixels, size)?.let { return render(raw, 0, pixels, it) }
                }
                GlassMask.analyze(pixels, size)?.let { return render(raw, 0, pixels, it) }
                if (raw is AdaptiveIconDrawable) raw.monochrome?.let { mono ->
                    val extra = (viewport * AdaptiveIconDrawable.getExtraInsetFraction()).toInt()
                    val glyph = read(mono, extra)
                    GlassMask.analyze(glyph, size)?.let { return render(mono, extra, glyph, it) }
                }
                return GlassMask.contained(pixels, size)?.let { GlassDrawable(it.framed(mode), mode, tint) }
            } finally {
                vectorImage?.recycle()
                image.recycle()
            }
        }
    }
}

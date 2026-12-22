package app.clapchat.server.backend

import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.TextAlign
import app.clapchat.shared.model.TextColors
import app.clapchat.shared.model.TextFonts
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TextMetrics
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.Rectangle
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.awt.image.ConvolveOp
import java.awt.image.Kernel
import java.text.AttributedString
import java.text.BreakIterator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt

internal object TextRaster {
    private val fonts = ConcurrentHashMap<String, Font>()
    private val shadow = Regex("""(-?[\d.]+)(?:px)? (-?[\d.]+)(?:px)? ([\d.]+)(?:px)? rgba\((\d+),(\d+),(\d+),([\d.]+)\)""")

    fun draw(item: TextItem, format: AspectFormat, width: Int, height: Int, mapping: OccMapping): BufferedImage {
        val style = item.style
        val fontSize = mapping.fontSize(style, item.transform.scale)
        val face = TextFonts.resolve(style.fontFamily)
        val family = face.family.lowercase(Locale.ROOT).replace(' ', '_')
        val name = family + if (style.bold && face.bold) "_bold.ttf" else "_regular.ttf"
        val font = fonts.computeIfAbsent(name) {
            requireNotNull(javaClass.getResourceAsStream("/clapchat/fonts/$name")) { "Missing export font $name" }
                .use { Font.createFont(Font.TRUETYPE_FONT, it) }
        }.let { if (style.bold && !face.bold) it.deriveFont(Font.BOLD, fontSize.toFloat()) else it.deriveFont(fontSize.toFloat()) }
            // On the font itself: TextLayout ignores ligatures asked for on the string.
            .deriveFont(mapOf(TextAttribute.KERNING to TextAttribute.KERNING_ON, TextAttribute.LIGATURES to TextAttribute.LIGATURES_ON))
        val text = (if (style.uppercase) item.text.uppercase() else item.text).trim()
        require(font.canDisplayUpTo(text.filterNot { it == '\n' || it == '\r' || it == '\t' }) < 0) { "Export font does not cover the text" }
        val props = buildJsonObject { mapping.textProps(this, style, item.transform.scale) }
        fun prop(key: String) = props.getValue(key).jsonPrimitive.double
        val box = style.background
        val padX = if (box != null) prop("bgPaddingX") else 0.0
        val padY = if (box != null) prop("bgPaddingY") else 0.0
        val available = width * TextMetrics.wrapWidth(format, false)
        val wrap = if (box == null) available else minOf(width * TextMetrics.wrapWidth(format, true), available - 2 * padX)
        require(wrap > 0) { "Text box padding fills the canvas" }

        val layer = image(width, height)
        val g = layer.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            val context = g.fontRenderContext
            val lines: List<TextLayout?> = text.replace("\r\n", "\n").split('\n').flatMap { paragraph ->
                if (paragraph.isEmpty()) listOf<TextLayout?>(null)
                else {
                    val attributed = AttributedString(paragraph).apply { addAttribute(TextAttribute.FONT, font) }
                    val iterator = attributed.iterator
                    val measurer = LineBreakMeasurer(iterator, context)
                    val breaks = BreakIterator.getLineInstance(Locale.ROOT).apply { setText(paragraph) }
                    buildList<TextLayout> {
                        while (measurer.position < iterator.endIndex) {
                            val line = measurer.nextLayout(wrap.toFloat(), iterator.endIndex, true)
                            val next = line ?: measurer.nextLayout(Float.MAX_VALUE, breaks.following(measurer.position), false)
                            add(requireNotNull(next))
                        }
                    }
                }
            }
            // A browser measures lines and sets their baselines in whole pixels.
            val (ascent, descent) = font.getLineMetrics("Ag", context).let { it.ascent.roundToInt() to it.descent.roundToInt() }
            val lineHeight = fontSize * prop("lineHeight")
            val blockHeight = lines.size * lineHeight
            val content = if (box == null) available else lines.maxOf { it?.visibleAdvance?.toDouble() ?: 0.0 }
            val blockWidth = content + 2 * padX
            val left = (width - available) / 2 + aligned(style.align, available - blockWidth)
            val top = (height - blockHeight) / 2
            val glyphs = lines.mapIndexedNotNull { index, layout: TextLayout? ->
                if (layout == null) return@mapIndexedNotNull null
                val x = left + padX + aligned(style.align, content - layout.visibleAdvance)
                val y = (top + index * lineHeight + (lineHeight - ascent - descent) / 2 + ascent).roundToInt().toDouble()
                layout.getOutline(AffineTransform.getTranslateInstance(x, y))
            }
            if (box != null) {
                val arc = 2 * prop("bgRadius")
                g.color = color(box)
                g.fill(RoundRectangle2D.Double(left, top - padY, blockWidth, blockHeight + 2 * padY, arc, arc))
            }
            shadow.findAll(props["textShadow"]?.jsonPrimitive?.contentOrNull.orEmpty()).toList().asReversed().forEach { match ->
                val (x, y, blur, r, green, b, a) = match.destructured
                val ink = Color(r.toInt(), green.toInt(), b.toInt(), (255 * a.toDouble()).roundToInt())
                val shift = AffineTransform.getTranslateInstance(x.toDouble(), y.toDouble())
                val shifted = glyphs.map(shift::createTransformedShape)
                if (blur.toDouble() == 0.0) {
                    g.color = ink
                    shifted.forEach(g::fill)
                } else {
                    val sigma = blur.toDouble() / 2
                    val radius = ceil(3 * sigma).toInt().coerceAtLeast(1)
                    val shadowBounds = shifted.map { it.bounds }.reduceOrNull(Rectangle::union)
                    if (shadowBounds != null) {
                        shadowBounds.grow(radius, radius)
                        val local = AffineTransform.getTranslateInstance(-shadowBounds.x.toDouble(), -shadowBounds.y.toDouble())
                        val raster = softShadow(shadowBounds.width, shadowBounds.height, shifted.map(local::createTransformedShape), ink, sigma, radius)
                        g.drawImage(raster, shadowBounds.x, shadowBounds.y, null)
                    }
                }
            }
            g.color = color(style.color)
            glyphs.forEach(g::fill)
        } finally {
            g.dispose()
        }
        val t = item.transform
        if (t.x == 0.5 && t.y == 0.5 && t.rotation == 0.0 && t.opacity == 1.0) return layer
        return image(width, height).also { transformed ->
            val canvas = transformed.createGraphics()
            try {
                canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                canvas.composite = AlphaComposite.SrcOver.derive(t.opacity.toFloat())
                canvas.translate((t.x - 0.5) * width, (t.y - 0.5) * height)
                canvas.rotate(Math.toRadians(t.rotation), width / 2.0, height / 2.0)
                canvas.drawImage(layer, 0, 0, null)
            } finally {
                canvas.dispose()
            }
        }
    }

    private fun aligned(align: TextAlign, free: Double) = when (align) {
        TextAlign.Start -> 0.0
        TextAlign.Center -> free / 2
        TextAlign.End -> free
    }

    private fun color(hex: String): Color {
        val (r, g, b) = TextColors.rgb(hex)
        return Color(r, g, b, if (hex.length == 9) hex.takeLast(2).toInt(16) else 255)
    }

    private fun image(w: Int, h: Int) = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE)

    private fun softShadow(w: Int, h: Int, glyphs: List<Shape>, ink: Color, sigma: Double, radius: Int): BufferedImage {
        val mask = image(w, h)
        val g = mask.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = ink
            glyphs.forEach(g::fill)
        } finally {
            g.dispose()
        }
        val weights = FloatArray(2 * radius + 1) {
            val x = (it - radius) / sigma
            exp(-x * x / 2).toFloat()
        }
        val total = weights.sum()
        weights.indices.forEach { weights[it] /= total }
        val horizontal = ConvolveOp(Kernel(weights.size, 1, weights), ConvolveOp.EDGE_ZERO_FILL, null).filter(mask, null)
        return ConvolveOp(Kernel(1, weights.size, weights), ConvolveOp.EDGE_ZERO_FILL, null).filter(horizontal, null)
    }
}

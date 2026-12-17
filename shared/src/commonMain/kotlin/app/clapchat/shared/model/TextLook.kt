package app.clapchat.shared.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The fonts a text can use. Every family ships in the app (composeResources/font) and is in
 * OpenChatCut's Google Fonts catalog, so the phone and the export draw the same face. A family
 * this list does not know (an older or newer document, an agent's typo) falls back to [DEFAULT].
 */
object TextFonts {
    enum class Kind { Sans, Display, Rounded, Handwritten, Serif, Mono }

    /** [bold] says whether a real bold face exists; without one, both sides synthesise it. */
    data class Font(val family: String, val kind: Kind, val bold: Boolean)

    val all: List<Font> = listOf(
        Font("Montserrat", Kind.Sans, true),
        Font("DM Sans", Kind.Sans, true),
        Font("Anton", Kind.Display, false),
        Font("Oswald", Kind.Display, true),
        Font("Barlow Condensed", Kind.Display, true),
        Font("Archivo Black", Kind.Display, false),
        Font("Bowlby One", Kind.Display, false),
        Font("Unbounded", Kind.Display, true),
        Font("Bangers", Kind.Display, false),
        Font("Fredoka", Kind.Rounded, true),
        Font("Nunito", Kind.Rounded, true),
        Font("Caveat", Kind.Handwritten, true),
        Font("Dancing Script", Kind.Handwritten, true),
        Font("Pinyon Script", Kind.Handwritten, false),
        Font("Playfair Display", Kind.Serif, true),
        Font("Libre Baskerville", Kind.Serif, true),
        Font("Space Mono", Kind.Mono, true),
        Font("Special Elite", Kind.Mono, false),
        Font("VT323", Kind.Mono, false),
    )

    const val DEFAULT = "Montserrat"

    /** The font [family] names, or [DEFAULT] when it is null or unknown. */
    fun resolve(family: String?): Font =
        family?.let { f -> all.firstOrNull { it.family.equals(f.trim(), ignoreCase = true) } } ?: all.first { it.family == DEFAULT }
}

/** Colours for text: the palette, the project's recent ones, a free picker, and readable pairs. */
object TextColors {
    /** Rows of the palette: neutrals, then warm to cool, then soft tones. */
    val palette: List<String> = listOf(
        "#FFFFFF", "#D9D9D9", "#8C8C8C", "#3A3A3A", "#000000",
        "#FFE082", "#FFD600", "#FF9100", "#FF5252", "#E53935",
        "#FF4081", "#D500F9", "#7C4DFF", "#304FFE", "#2979FF",
        "#4FC3F7", "#00E5FF", "#1DE9B6", "#00C853", "#76FF03",
        "#FFCDD2", "#F8BBD0", "#E1BEE7", "#C5E1A5", "#FFF3C4",
    )

    /** Colours already used by the project's texts (fill, outline, box), the newest first. */
    fun recent(p: Project, limit: Int = 8): List<String> =
        TimelineOps.textItems(p).asReversed().flatMap { t -> listOfNotNull(t.style.color, t.style.outline, t.style.background) }
            .map { opaque(it).uppercase() }.distinct().take(limit)

    /** Which part of a text a colour is for. */
    enum class Part { Fill, Outline, Box }

    /** The lowest contrast the text keeps against its outline or box, as WCAG measures it. */
    const val MIN_CONTRAST = 3.0

    /**
     * [style] with [hex] on [part], then the other parts fixed so the letters stay readable: a fill
     * too close to its outline or box turns that outline or box black or white; an outline or box
     * too close to the fill turns the fill black or white. A box keeps its own transparency.
     */
    fun pick(style: TextStyle, part: Part, hex: String): TextStyle {
        val c = opaque(hex).uppercase()
        return when (part) {
            Part.Fill -> style.copy(
                color = c,
                outline = style.outline?.let { if (contrast(it, c) < MIN_CONTRAST) against(c) else it },
                background = style.background?.let { if (contrast(it, c) < MIN_CONTRAST) against(c) + alphaOf(it) else it },
            )
            Part.Outline -> style.copy(outline = c, color = if (contrast(style.color, c) < MIN_CONTRAST) against(c) else style.color)
            Part.Box -> style.copy(
                background = c + (style.background?.let(::alphaOf) ?: DEFAULT_BOX_ALPHA),
                color = if (contrast(style.color, c) < MIN_CONTRAST) against(c) else style.color,
            )
        }
    }

    const val DEFAULT_BOX_ALPHA = "B3"

    /** Black or white, whichever reads better on [hex]. */
    fun against(hex: String): String = if (contrast(hex, "#000000") >= contrast(hex, "#FFFFFF")) "#000000" else "#FFFFFF"

    /** WCAG contrast ratio of two colours, 1 to 21; transparency is ignored. */
    fun contrast(a: String, b: String): Double {
        val la = luminance(a); val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun luminance(hex: String): Double {
        val (r, g, b) = rgb(hex)
        fun lin(c: Int): Double = (c / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
    }

    /** "#RRGGBB" of a "#RRGGBB" or "#RRGGBBAA" colour. */
    fun opaque(hex: String): String = if (hex.length == 9) hex.substring(0, 7) else hex

    private fun alphaOf(hex: String): String = if (hex.length == 9) hex.substring(7) else "FF"

    fun rgb(hex: String): Triple<Int, Int, Int> {
        val h = opaque(hex).removePrefix("#")
        return Triple(h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
    }

    /** Hue 0..360, saturation and value 0..1. */
    data class Hsv(val h: Double, val s: Double, val v: Double)

    fun toHsv(hex: String): Hsv {
        val (r8, g8, b8) = rgb(hex)
        val r = r8 / 255.0; val g = g8 / 255.0; val b = b8 / 255.0
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val d = mx - mn
        val h = when {
            d == 0.0 -> 0.0
            mx == r -> 60 * (((g - b) / d) % 6)
            mx == g -> 60 * ((b - r) / d + 2)
            else -> 60 * ((r - g) / d + 4)
        }.let { if (it < 0) it + 360 else it }
        return Hsv(h, if (mx == 0.0) 0.0 else d / mx, mx)
    }

    fun fromHsv(c: Hsv): String {
        val h = ((c.h % 360) + 360) % 360; val s = c.s.coerceIn(0.0, 1.0); val v = c.v.coerceIn(0.0, 1.0)
        val k = v * s; val x = k * (1 - abs((h / 60) % 2 - 1)); val m = v - k
        val (r, g, b) = when ((h / 60).toInt()) {
            0 -> Triple(k, x, 0.0); 1 -> Triple(x, k, 0.0); 2 -> Triple(0.0, k, x)
            3 -> Triple(0.0, x, k); 4 -> Triple(x, 0.0, k); else -> Triple(k, 0.0, x)
        }
        fun hex2(f: Double) = ((f + m) * 255).roundToInt().coerceIn(0, 255).toString(16).padStart(2, '0').uppercase()
        return "#${hex2(r)}${hex2(g)}${hex2(b)}"
    }
}

/**
 * Ready-made text looks built from a font, colours, an outline and a box; applying one keeps the
 * text's size. No animation: a look is only a [TextStyle].
 */
enum class TextPreset(val style: TextStyle) {
    Classic(TextStyle(fontFamily = "Montserrat", color = "#FFFFFF", bold = true)),
    Poster(TextStyle(fontFamily = "Anton", color = "#FFFFFF", bold = false, outline = "#000000", uppercase = true)),
    Label(TextStyle(fontFamily = "DM Sans", color = "#000000", bold = true, background = "#FFFFFFFF")),
    Comic(TextStyle(fontFamily = "Bangers", color = "#FFD600", bold = false, outline = "#000000")),
    Note(TextStyle(fontFamily = "Caveat", color = "#FFFFFF", bold = true)),
    Elegant(TextStyle(fontFamily = "Playfair Display", color = "#FFF3C4", bold = false)),
    Sign(TextStyle(fontFamily = "Archivo Black", color = "#FFFFFF", bold = false, background = "#E53935FF", uppercase = true)),
    Soft(TextStyle(fontFamily = "Fredoka", color = "#FF4081", bold = true, outline = "#FFFFFF")),
    Typewriter(TextStyle(fontFamily = "Special Elite", color = "#000000", bold = false, background = "#FFF3C4E6")),
    Retro(TextStyle(fontFamily = "VT323", color = "#76FF03", bold = false, background = "#000000CC")),
    ;

    fun applyTo(current: TextStyle): TextStyle = style.copy(size = current.size, align = current.align)

    /** The preset [s] matches, ignoring size and alignment, or null. */
    companion object {
        fun of(s: TextStyle): TextPreset? = entries.firstOrNull { it.applyTo(s) == s.copy(fontFamily = TextFonts.resolve(s.fontFamily).family) }
    }
}

/**
 * How a text is drawn around its letters, in fractions of its font size, so the phone and the export
 * agree at every resolution: the export turns these into CSS (text-shadow rings for the outline, a
 * padded box), the preview into a stroke and a padded background.
 */
object TextMetrics {
    const val LINE_HEIGHT = 1.2
    /** How far the outline reaches past the letters. */
    const val OUTLINE = 0.07
    /** The soft shadow under text without a box. */
    const val SHADOW_Y = 0.03
    const val SHADOW_BLUR = 0.16
    const val SHADOW_ALPHA = 0.55
    const val BOX_PAD_X = 0.4
    const val BOX_PAD_Y = 0.12
    const val BOX_RADIUS = 0.22
    /** A box wraps its text at this share of the room text has. */
    const val BOX_MAX_WIDTH = 0.88
    /** Text keeps this far from the frame's sides, in pixels of a frame whose short side is 1080. */
    const val SIDE_INSET_AT_1080 = 96.0

    /** The width text wraps at, as a share of the frame width. */
    fun wrapWidth(format: AspectFormat, box: Boolean): Double {
        val w = format.size(1080).first.toDouble()
        return (1 - 2 * SIDE_INSET_AT_1080 / w) * if (box) BOX_MAX_WIDTH else 1.0
    }
}

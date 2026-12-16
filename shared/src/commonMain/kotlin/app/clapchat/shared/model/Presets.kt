package app.clapchat.shared.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What each [FilterLook] means, in the basic adjustments every backend and the preview understand,
 * plus the few stylised touches (sepia, vignette, grain) a backend may add when it can.
 */
object Looks {
    data class Look(val color: ColorEffect, val sepia: Double = 0.0, val vignette: Double = 0.0, val grain: Double = 0.0)

    fun of(look: FilterLook): Look = when (look) {
        FilterLook.Vivid -> Look(ColorEffect(brightness = 1.03, contrast = 1.12, saturation = 1.35))
        FilterLook.Warm -> Look(ColorEffect(brightness = 1.03, contrast = 1.04, saturation = 1.08, temperature = 0.45))
        FilterLook.Cool -> Look(ColorEffect(contrast = 1.04, saturation = 0.95, temperature = -0.45))
        FilterLook.Mono -> Look(ColorEffect(contrast = 1.15, saturation = 0.0))
        FilterLook.Vintage -> Look(ColorEffect(brightness = 1.04, contrast = 0.9, saturation = 0.75, temperature = 0.25), sepia = 0.45, vignette = 0.35)
        FilterLook.Fade -> Look(ColorEffect(brightness = 1.08, contrast = 0.82, saturation = 0.85))
        FilterLook.Film -> Look(ColorEffect(contrast = 1.08, saturation = 0.9, temperature = 0.1), vignette = 0.25, grain = 0.35)
    }

    /** The adjustments of [look] blended towards neutral by [intensity]. */
    fun scaled(look: FilterLook, intensity: Double): Look {
        val l = of(look)
        fun mix(v: Double, neutral: Double) = neutral + (v - neutral) * intensity
        return Look(
            ColorEffect(mix(l.color.brightness, 1.0), mix(l.color.contrast, 1.0), mix(l.color.saturation, 1.0), mix(l.color.temperature, 0.0)),
            l.sepia * intensity, l.vignette * intensity, l.grain * intensity,
        )
    }

    /** The adjustments an item shows: its filter look combined with its own colour settings. */
    fun combined(effects: List<Effect>): Look {
        val filter = effects.filterIsInstance<FilterEffect>().firstOrNull()
        val base = filter?.let { scaled(it.look, it.intensity) } ?: Look(ColorEffect())
        val own = effects.filterIsInstance<ColorEffect>().firstOrNull() ?: return base
        return base.copy(color = ColorEffect(
            brightness = (base.color.brightness * own.brightness).coerceIn(0.0, 2.0),
            contrast = (base.color.contrast * own.contrast).coerceIn(0.0, 2.0),
            saturation = (base.color.saturation * own.saturation).coerceIn(0.0, 2.0),
            temperature = (base.color.temperature + own.temperature).coerceIn(-1.0, 1.0),
        ))
    }
}

/** Ready-made looks for automatic captions. */
@Serializable
enum class CaptionPreset(val style: TextStyle) {
    @SerialName("classic") Classic(TextStyle(size = 0.05, color = "#FFFFFF", bold = true, outline = "#000000")),
    @SerialName("bold") Bold(TextStyle(size = 0.065, color = "#FFE082", bold = true, outline = "#000000", uppercase = true)),
    @SerialName("box") Box(TextStyle(size = 0.045, color = "#FFFFFF", bold = true, background = "#000000B3")),
    @SerialName("minimal") Minimal(TextStyle(size = 0.038, color = "#FFFFFF", bold = false, outline = "#00000080")),
}

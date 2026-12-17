package app.clapchat.app.ui

import androidx.compose.foundation.background
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import app.clapchat.shared.model.TextMetrics
import app.clapchat.shared.model.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.model.TextFonts
import org.jetbrains.compose.resources.Font
import org.jetbrains.compose.resources.FontResource

/** The bundled files of each [TextFonts] family: regular, and bold when the family has one. */
internal val TEXT_FACES: Map<String, Pair<FontResource, FontResource?>> = mapOf(
    "Montserrat" to (Res.font.montserrat_regular to Res.font.montserrat_bold),
    "DM Sans" to (Res.font.dm_sans_regular to Res.font.dm_sans_bold),
    "Anton" to (Res.font.anton_regular to null),
    "Oswald" to (Res.font.oswald_regular to Res.font.oswald_bold),
    "Barlow Condensed" to (Res.font.barlow_condensed_regular to Res.font.barlow_condensed_bold),
    "Archivo Black" to (Res.font.archivo_black_regular to null),
    "Bowlby One" to (Res.font.bowlby_one_regular to null),
    "Unbounded" to (Res.font.unbounded_regular to Res.font.unbounded_bold),
    "Bangers" to (Res.font.bangers_regular to null),
    "Fredoka" to (Res.font.fredoka_regular to Res.font.fredoka_bold),
    "Nunito" to (Res.font.nunito_regular to Res.font.nunito_bold),
    "Caveat" to (Res.font.caveat_regular to Res.font.caveat_bold),
    "Dancing Script" to (Res.font.dancing_script_regular to Res.font.dancing_script_bold),
    "Pinyon Script" to (Res.font.pinyon_script_regular to null),
    "Playfair Display" to (Res.font.playfair_display_regular to Res.font.playfair_display_bold),
    "Libre Baskerville" to (Res.font.libre_baskerville_regular to Res.font.libre_baskerville_bold),
    "Space Mono" to (Res.font.space_mono_regular to Res.font.space_mono_bold),
    "Special Elite" to (Res.font.special_elite_regular to null),
    "VT323" to (Res.font.vt323_regular to null),
)

/** The face a text draws with; an unknown family draws [TextFonts.DEFAULT], as the export does. */
@Composable
fun textFontFamily(family: String?): FontFamily {
    val (regular, bold) = TEXT_FACES.getValue(TextFonts.resolve(family).family)
    return FontFamily(listOfNotNull(Font(regular, FontWeight.Normal), bold?.let { Font(it, FontWeight.Bold) }))
}

/**
 * A text drawn with its look, [px] pixels per font size, the way the export draws it (see
 * [TextMetrics]): the box with its padding and corners, the outline as a stroke under the letters,
 * the soft shadow when there is no box, the line height.
 */
@Composable
fun StyledText(words: String, style: TextStyle, px: Double, modifier: Modifier = Modifier, selected: Boolean = false, maxLines: Int = Int.MAX_VALUE) {
    val density = LocalDensity.current
    fun dp(v: Double) = with(density) { v.toFloat().toDp() }
    val bg = style.background?.let { parseColor(it) }
    val base = Type.body.copy(
        fontSize = with(density) { px.toFloat().toSp() },
        fontFamily = textFontFamily(style.fontFamily),
        fontWeight = if (style.bold) FontWeight.Bold else FontWeight.Normal,
        textAlign = TextAlign.Center,
        lineHeight = TextMetrics.LINE_HEIGHT.em,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )
    // CSS blurs a text-shadow with sigma = radius / 2; Android's shadow radius r blurs with 0.577 r + 0.5.
    val shadow = if (bg == null) Shadow(Color.Black.copy(alpha = TextMetrics.SHADOW_ALPHA.toFloat()), Offset(0f, (px * TextMetrics.SHADOW_Y).toFloat()),
        (px * TextMetrics.SHADOW_BLUR * 0.866).toFloat()) else null
    Box(
        modifier
            .then(if (bg != null) Modifier.background(bg, RoundedCornerShape(dp(px * TextMetrics.BOX_RADIUS))) else Modifier)
            .then(if (selected) Modifier.drawWithContent {
                drawContent()
                // A frame a little outside the letters, so it never touches them.
                val m = 6.dp.toPx()
                drawRoundRect(Color.White.copy(alpha = 0.8f), Offset(-m, -m), Size(size.width + 2 * m, size.height + 2 * m),
                    CornerRadius(8.dp.toPx()), style = Stroke(1.5.dp.toPx()))
            } else Modifier)
            .then(if (bg != null) Modifier.padding(horizontal = dp(px * TextMetrics.BOX_PAD_X), vertical = dp(px * TextMetrics.BOX_PAD_Y)) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        style.outline?.let { o ->
            // The outline is a stroke drawn under the letters; only the letters are read out.
            Text(words, Modifier.clearAndSetSemantics {}, maxLines = maxLines, style = base.copy(color = parseColor(o), shadow = shadow,
                drawStyle = Stroke(width = (2 * px * TextMetrics.OUTLINE).toFloat(), join = StrokeJoin.Round)))
        }
        Text(words, maxLines = maxLines, style = base.copy(color = parseColor(style.color), shadow = if (style.outline == null) shadow else null))
    }
}

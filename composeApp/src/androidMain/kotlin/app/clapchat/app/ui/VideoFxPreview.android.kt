package app.clapchat.app.ui

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import app.clapchat.shared.model.VideoFxLook.Shader
import kotlin.math.floor
import kotlin.math.sin

actual fun Modifier.videoFx(frame: FxFrame?): Modifier {
    if (frame == null || frame.passes.isEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return this
    return composed {
        val kinds = frame.passes.map { it.shader }
        val shaders = remember(kinds) { VideoFxShaders.compile(kinds) }
        graphicsLayer { renderEffect = VideoFxShaders.effect(shaders, frame, size.width, size.height)?.asComposeRenderEffect() }
    }
}

/**
 * The export renderer's effect shaders in AGSL: the same formulas and constants, run per pixel of the layer. Each one
 * maps the layer pixel to the staging canvas's texture coordinates (GL, y up), works there, and reads the layer back
 * where those coordinates land, so the picture moves exactly as it does in the export at any preview scale.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object VideoFxShaders {
    /** A uniform of the export shader: its default and the range the export clamps it to. */
    private class Param(val default: Double, val min: Double, val max: Double)

    private val params: Map<Shader, Map<String, Param>> = mapOf(
        Shader.Shake to mapOf("strength" to Param(1.2, 0.0, 5.0), "speed" to Param(1.8, 0.0, 10.0), "zoom" to Param(1.15, 1.0, 2.0),
            "rotation" to Param(0.9, 0.0, 5.0), "breathe" to Param(0.7, 0.0, 3.0)),
        Shader.Glitch to mapOf("intensity" to Param(0.7, 0.0, 2.0), "blockSize" to Param(28.0, 4.0, 80.0)),
        Shader.RgbSplit to mapOf("amount" to Param(0.008, 0.0, 0.05), "angle" to Param(0.0, 0.0, 6.2832)),
        Shader.SoftBlur to mapOf("amount" to Param(2.5, 0.0, 12.0)),
        Shader.Crt to mapOf("scanlineIntensity" to Param(0.4, 0.0, 1.0), "curvature" to Param(0.15, 0.0, 1.0),
            "noiseAmount" to Param(0.05, 0.0, 1.0), "rgbShift" to Param(0.002, 0.0, 0.05), "brightness" to Param(1.1, 0.0, 3.0)),
        Shader.LightLeak to mapOf("intensity" to Param(0.55, 0.0, 1.5), "angle" to Param(0.7, 0.0, 6.2832), "spread" to Param(0.35, 0.05, 1.0)),
    )
    private val tintDefault = listOf("tintR" to 1.0, "tintG" to 0.45, "tintB" to 0.2)
    private val usesTime = setOf(Shader.Glitch, Shader.Crt, Shader.LightLeak)

    /**
     * Compiling a shader takes longer than a frame, and effects start and stop as the video plays: each one is compiled
     * once and kept (the n-th pass of a kind in a chain gets the n-th copy, so two blur passes hold their own values).
     */
    private val compiled = mutableMapOf<Pair<Shader, Int>, RuntimeShader>()

    fun compile(kinds: List<Shader>): List<RuntimeShader> = synchronized(compiled) {
        kinds.mapIndexed { i, kind ->
            val nth = kinds.subList(0, i).count { it == kind }
            compiled.getOrPut(kind to nth) { RuntimeShader(COMMON + source(kind)) }
        }
    }

    /** The chain of [shaders] (one per pass of [frame]) over a layer of [layerW] x [layerH] px; null when it is empty. */
    fun effect(shaders: List<RuntimeShader>, frame: FxFrame, layerW: Float, layerH: Float): RenderEffect? {
        if (layerW <= 0f || layerH <= 0f || frame.width <= 0f || frame.height <= 0f) return null
        var chain: RenderEffect? = null
        frame.passes.zip(shaders).forEach { (pass, s) ->
            s.setFloatUniform("u_layer", layerW, layerH)
            s.setFloatUniform("u_rect", frame.left, frame.top, frame.width, frame.height)
            s.setFloatUniform("u_canvas", frame.canvasW, frame.canvasH)
            val value = { name: String -> params.getValue(pass.shader).getValue(name).let { p -> (pass.params[name] ?: p.default).coerceIn(p.min, p.max).toFloat() } }
            if (pass.shader == Shader.Shake) shake(s, frame.timeSec, value)
            else params.getValue(pass.shader).keys.forEach { s.setFloatUniform("u_$it", value(it)) }
            if (pass.shader == Shader.LightLeak) {
                val (r, g, b) = tintDefault.map { (k, d) -> (pass.params[k] ?: d).coerceIn(0.0, 1.0).toFloat() }
                s.setFloatUniform("u_tint", r, g, b)
            }
            if (pass.shader in usesTime) s.setFloatUniform("u_time", frame.timeSec)
            // The uniforms are copied into the effect here, so the same shader can take new values next frame.
            val step = RenderEffect.createRuntimeShaderEffect(s, "content")
            chain = chain?.let { RenderEffect.createChainEffect(step, it) } ?: step
        }
        return chain
    }

    /**
     * The shake's motion is the same for every pixel, so it is worked out here once per frame instead of per pixel:
     * the export shader's noise in 32-bit floats, as the GPU runs it.
     */
    private fun shake(s: RuntimeShader, time: Float, value: (String) -> Float) {
        val t = time * value("speed")
        val strength = value("strength")
        s.setFloatUniform("u_shift", (fbm(t, 0f) - 0.5f) * strength * 0.05f, (fbm(0f, t) - 0.5f) * strength * 0.05f)
        s.setFloatUniform("u_turn", (fbm(t * 0.5f, t * 0.5f) - 0.5f) * value("rotation") * 0.1f)
        s.setFloatUniform("u_scale", value("zoom") * (1f + sin(t * 0.5f) * 0.02f * value("breathe")))
    }

    private fun fbm(x: Float, y: Float): Float {
        var sum = 0f; var amp = 0.5f; var px = x; var py = y
        repeat(4) { sum += amp * valueNoise(px, py); px *= 2f; py *= 2f; amp *= 0.5f }
        return sum
    }

    private fun valueNoise(x: Float, y: Float): Float {
        val cx = floor(x); val cy = floor(y)
        val fx = smooth(x - cx); val fy = smooth(y - cy)
        val bottom = lerp(cellHash(cx, cy), cellHash(cx + 1f, cy), fx)
        val top = lerp(cellHash(cx, cy + 1f), cellHash(cx + 1f, cy + 1f), fx)
        return lerp(bottom, top, fy)
    }

    private fun smooth(f: Float) = f * f * (3f - 2f * f)
    private fun lerp(a: Float, b: Float, k: Float) = a + (b - a) * k
    private fun fract(v: Float) = v - floor(v)

    private fun cellHash(x: Float, y: Float): Float {
        var qx = fract(x * 123.34f); var qy = fract(y * 456.21f)
        val d = qx * (qx + 45.32f) + qy * (qy + 45.32f)
        qx += d; qy += d
        return fract(qx * qy)
    }

    private fun source(kind: Shader): String = when (kind) {
        Shader.Shake -> SHAKE
        Shader.Glitch -> GLITCH
        Shader.RgbSplit -> RGB_SPLIT
        Shader.SoftBlur -> SOFT_BLUR
        Shader.Crt -> CRT
        Shader.LightLeak -> LIGHT_LEAK
    }

    // The staging canvas is a canvas-sized texture sampled with CLAMP_TO_EDGE, holding nothing outside the layer.
    // Whatever falls outside the canvas does not exist in the export, so it is transparent here too.
    private const val COMMON = """
uniform shader content;
uniform float2 u_layer;
uniform float4 u_rect;
uniform float2 u_canvas;

float2 stagingUv(float2 p) {
    float2 c = u_rect.xy + p / u_layer * u_rect.zw;
    return float2(c.x / u_canvas.x, 1.0 - c.y / u_canvas.y);
}

bool offCanvas(float2 uv) { return uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0; }

half4 atCanvas(float2 c) {
    c = clamp(c, float2(0.5), u_canvas - 0.5);
    float2 p = (c - u_rect.xy) / u_rect.zw * u_layer;
    if (p.x < 0.0 || p.y < 0.0 || p.x > u_layer.x || p.y > u_layer.y) return half4(0.0);
    return content.eval(clamp(p, float2(0.5), u_layer - 0.5));
}

half4 tex(float2 uv) { return atCanvas(float2(uv.x, 1.0 - uv.y) * u_canvas); }
"""

    private const val SHAKE = """
uniform float2 u_shift;
uniform float u_turn;
uniform float u_scale;

half4 main(float2 p) {
    float2 v = stagingUv(p);
    if (offCanvas(v)) return half4(0.0);
    float2 d = v - 0.5;
    float ca = cos(u_turn);
    float sa = sin(u_turn);
    float2 uv = float2(ca * d.x + sa * d.y, ca * d.y - sa * d.x) / u_scale + 0.5 + u_shift;
    if (offCanvas(uv)) return half4(0.0);
    return tex(uv);
}
"""

    private const val GLITCH = """
uniform float u_time;
uniform float u_intensity;
uniform float u_blockSize;

float sineHash(float n) { return fract(sin(n) * 43758.5453); }

half4 main(float2 p) {
    float2 v = stagingUv(p);
    if (offCanvas(v)) return half4(0.0);
    float tick = floor(u_time * 12.0);
    float band = floor(v.y * max(u_blockSize, 2.0));
    float pick = sineHash(band + tick);
    float dx = pick > 0.72 ? (sineHash(band * 3.1 + tick) - 0.5) * 2.0 * u_intensity * 0.12 : 0.0;
    float2 uv = v + float2(dx, 0.0);
    half4 col = tex(clamp(uv, 0.0, 1.0));
    if (sineHash(band * 7.7 + tick) > 0.88) {
        float2 off = float2(u_intensity * 0.03, 0.0);
        col.r = tex(clamp(uv + off, 0.0, 1.0)).r;
        col.b = tex(clamp(uv - off, 0.0, 1.0)).b;
    }
    if (pick > 0.94) col.rgb = 1.0 - col.rgb;
    return col;
}
"""

    private const val RGB_SPLIT = """
uniform float u_amount;
uniform float u_angle;

half4 main(float2 p) {
    float2 v = stagingUv(p);
    if (offCanvas(v)) return half4(0.0);
    float2 off = float2(cos(u_angle), sin(u_angle)) * u_amount;
    half4 mid = tex(v);
    return half4(tex(v + off).r, mid.g, tex(v - off).b, mid.a);
}
"""

    // A step of u_amount / u_resolution in texture coordinates is u_amount canvas pixels.
    private const val SOFT_BLUR = """
uniform float u_amount;

half4 main(float2 p) {
    float2 v = stagingUv(p);
    if (offCanvas(v)) return half4(0.0);
    float2 c = u_rect.xy + p / u_layer * u_rect.zw;
    float2 s = u_amount / max(u_canvas, float2(1.0)) * u_canvas;
    return atCanvas(c) * 0.2
        + (atCanvas(c + float2(s.x, 0.0)) + atCanvas(c - float2(s.x, 0.0)) + atCanvas(c - float2(0.0, s.y)) + atCanvas(c + float2(0.0, s.y))) * 0.15
        + (atCanvas(c + float2(s.x, -s.y)) + atCanvas(c - float2(s.x, -s.y))) * 0.1;
}
"""

    private const val CRT = """
uniform float u_time;
uniform float u_scanlineIntensity;
uniform float u_curvature;
uniform float u_noiseAmount;
uniform float u_rgbShift;
uniform float u_brightness;

float grain(float2 q) { return fract(sin(dot(q, float2(12.9898, 78.233))) * 43758.5453); }

half4 main(float2 p) {
    float2 v = stagingUv(p);
    if (offCanvas(v)) return half4(0.0);
    float2 c = v - 0.5;
    float2 uv = c * (1.0 + u_curvature * dot(c, c)) + 0.5;
    if (offCanvas(uv)) return half4(0.0);
    float2 w = uv + float2(sin(uv.y * 50.0 + u_time * 5.0) * 0.001, 0.0);
    half4 mid = tex(w);
    float3 col = float3(tex(w + float2(u_rgbShift, 0.0)).r, mid.g, tex(w - float2(u_rgbShift, 0.0)).b) * u_brightness;
    col -= (sin(uv.y * 800.0) * 0.5 + 0.5) * u_scanlineIntensity;
    col += (grain(uv + fract(u_time)) - 0.5) * u_noiseAmount;
    float fade = smoothstep(0.0, 0.2, 1.0 - length(v - 0.5) * 1.2);
    return half4(half3(col * fade), mid.a * fade);
}
"""

    private const val LIGHT_LEAK = """
uniform float u_time;
uniform float u_intensity;
uniform float u_angle;
uniform float u_spread;
uniform float3 u_tint;

half4 main(float2 p) {
    float2 v = stagingUv(p);
    if (offCanvas(v)) return half4(0.0);
    half4 col = tex(v);
    float2 c = v - 0.5;
    float along = c.x * cos(u_angle) + c.y * sin(u_angle);
    // Squared rather than pow(x, 2.0), which is undefined for a negative x on some GPUs; the export's renderer squares it.
    float r = along / max(u_spread, 0.05);
    float glow = exp(-r * r) * (0.85 + 0.15 * sin(u_time * 1.7));
    float3 leak = u_tint * glow * u_intensity;
    return half4(half3(clamp(1.0 - (1.0 - float3(col.rgb)) * (1.0 - leak), 0.0, 1.0)), col.a);
}
"""
}

package io.github.trickspert.ubuntudesk.ui

import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Real Liquid Glass on Android 13+: a GPU shader (AGSL) that treats the glass as a lens. Near the
 * rim it bends the blurred backdrop inward (refraction), splits colours slightly (dispersion) and
 * adds a specular highlight that follows the edge's curvature, lit from the top left.
 * Older Android, or a shader the GPU driver refuses, falls back to [GlassPainter]'s 2D path.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class LiquidShader private constructor(private val shader: RuntimeShader) {

    /** Sets up one surface; [backdrop] already carries its screen mapping as local matrix. */
    fun configure(backdrop: Shader, l: Float, t: Float, r: Float, b: Float, radius: Float,
                  bezel: Float, strength: Float, dispersion: Float, specular: Float): Shader {
        shader.setInputShader("backdrop", backdrop)
        shader.setFloatUniform("rect", l, t, r, b)
        shader.setFloatUniform("radius", radius)
        shader.setFloatUniform("bezel", bezel)
        shader.setFloatUniform("strength", strength)
        shader.setFloatUniform("dispersion", dispersion)
        shader.setFloatUniform("specular", specular)
        return shader
    }

    companion object {
        /** Same maths as the numpy preview used to tune it (tools: docs in the commit). */
        const val SRC = """
uniform shader backdrop;
uniform float4 rect;
uniform float radius;
uniform float bezel;
uniform float strength;
uniform float dispersion;
uniform float specular;

float sdRound(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r, r);
    return length(max(q, float2(0.0, 0.0))) + min(max(q.x, q.y), 0.0) - r;
}

half4 main(float2 xy) {
    float2 c = (rect.xy + rect.zw) * 0.5;
    float2 hb = (rect.zw - rect.xy) * 0.5;
    float2 p = xy - c;
    float d = sdRound(p, hb, radius);
    float2 g = float2(sdRound(p + float2(1.0, 0.0), hb, radius) - sdRound(p - float2(1.0, 0.0), hb, radius),
                      sdRound(p + float2(0.0, 1.0), hb, radius) - sdRound(p - float2(0.0, 1.0), hb, radius));
    float2 n = g / max(length(g), 0.0001);
    float t = clamp(1.0 + d / bezel, 0.0, 1.0);
    float lens = t * t * (3.0 - 2.0 * t);
    lens = pow(lens, 1.5);
    float2 off = n * (strength * lens);
    half4 cr = backdrop.eval(xy - off * (1.0 + dispersion));
    half4 cg = backdrop.eval(xy - off);
    half4 cb = backdrop.eval(xy - off * (1.0 - dispersion));
    half3 col = half3(cr.r, cg.g, cb.b);
    float rim = clamp(1.0 + d / (bezel * 0.35), 0.0, 1.0);
    rim = rim * rim * rim;
    float lit = dot(n, float2(-0.5433, -0.8396));
    float s = specular * rim * (max(lit, 0.0) * 0.9 + max(-lit, 0.0) * 0.35);
    col = col + half3(s, s, s);
    col = mix(col, half3(1.0, 1.0, 1.0), half(lens * 0.06));
    return half4(col, 1.0);
}
"""

        @Volatile private var failed = false
        private var instance: LiquidShader? = null

        /** The shared shader, or null where it is not supported (then the 2D glass is used). */
        fun get(): LiquidShader? {
            if (failed) return null
            instance?.let { return it }
            return try {
                LiquidShader(RuntimeShader(SRC)).also { instance = it }
            } catch (t: Throwable) {
                android.util.Log.w("LiquidShader", "falling back to 2D glass", t)
                failed = true
                null
            }
        }
    }
}

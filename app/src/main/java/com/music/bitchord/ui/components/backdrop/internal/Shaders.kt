/*
 * Vendored from Kyant0/backdrop v2.0.0 (io.github.kyant0:backdrop)
 * https://github.com/Kyant0/backdrop — Copyright 2025 Kyant0, Apache License 2.0
 *
 * Vendored so the library ships as source with this app (binary AARs compiled
 * against older Compose broke at runtime) and to add a backdrop resolution
 * scale for cheaper effect rendering. KMP expect/actual declarations were
 * merged into this single Android source set. Package renamed accordingly.
 */
/*
   Copyright 2025 Kyant

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
 */

package com.music.bitchord.ui.components.backdrop.internal

import org.intellij.lang.annotations.Language

@Language("AGSL")
private const val RoundedRectSDF = """
float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}"""

@Language("AGSL")
internal const val RoundedRectRefractionShaderString = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;

$RoundedRectSDF

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);
    
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));
    
    float2 refractedCoord = coord + d * grad;
    return content.eval(refractedCoord);
}"""

@Language("AGSL")
internal val RoundedRectRefractionWithDispersionShaderString = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;

$RoundedRectSDF

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);
    
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));
    
    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;
    
    half4 color = half4(0.0);
    
    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;
    
    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;
    
    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;
    
    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;
    
    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;
    
    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;
    
    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;
    
    return color;
}"""

@Language("AGSL")
internal const val DefaultHighlightShaderString = """
uniform float2 size;
uniform float4 cornerRadii;
layout(color) uniform half4 color;
uniform float angle;
uniform float falloff;

$RoundedRectSDF

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
    float2 normal = float2(cos(angle), sin(angle));
    float d = dot(grad, normal);
    float intensity = pow(abs(d), falloff);
    return color * intensity;
}"""

@Language("AGSL")
internal const val AmbientHighlightShaderString = """
uniform float2 size;
uniform float4 cornerRadii;
uniform float angle;
uniform float falloff;

$RoundedRectSDF

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
    float2 normal = float2(cos(angle), sin(angle));
    float d = dot(grad, normal);
    float intensity = pow(abs(d), falloff);
    float t = step(0.0, d);
    return half4(t, t, t, 1.0) * intensity;
}"""

@Language("AGSL")
private const val ContinuousSquircleSDF = """
float sdContinuousRoundedRect(float2 coord, float2 halfSize, float radius) {
    float r = clamp(radius, 0.0, min(halfSize.x, halfSize.y));
    float2 q = abs(coord) - (halfSize - float2(r));
    float2 qp = max(q, 0.0);
    float outside = pow(pow(qp.x, 2.25) + pow(qp.y, 2.25), 1.0 / 2.25) - r;
    float inside = min(max(q.x, q.y), 0.0);
    return outside + inside;
}

float2 gradContinuousRoundedRect(float2 coord, float2 halfSize, float radius) {
    float r = clamp(radius, 0.0, min(halfSize.x, halfSize.y));
    float2 q = abs(coord) - (halfSize - float2(r));
    float2 qp = max(q, 0.0);
    if (qp.x > 0.001 || qp.y > 0.001) {
        float2 g = float2(pow(qp.x, 1.25), pow(qp.y, 1.25)) * sign(coord);
        float len = max(length(g), 1e-5);
        return g / len;
    }
    float gradX = step(q.y, q.x);
    return sign(coord) * float2(gradX, 1.0 - gradX);
}"""

/**
 * Glass-HQ optical bevel shader inspired by https://github.com/Glass-HQ/liquid-glass:
 * - Apple continuous-curvature rounded rect SDF
 * - Quarter-circle bevel bend: amount * (1 - sqrt((2 - s) * s))
 * - Edge RGB chromatic bleed near the perimeter
 * - High-luma tone compression + Regular / Clear adaptation + tint mix
 * - 2-component specular inner bevel (1px crisp + 8px soft horizontal 2-lobe glow)
 * - Interactive pointer Flex radial highlight
 */
@Language("AGSL")
internal const val GlassHqRefractionShaderString = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float bevelAmount;
uniform float bevelHeight;
uniform float bleed;
uniform float bleedOpacity;
uniform float maxLuma;
uniform float isDark;
uniform float isClear;
layout(color) uniform half4 tintColor;
uniform float2 pointerPos;
uniform float pressAmount;

$RoundedRectSDF
$ContinuousSquircleSDF

float glassHqBend(float depth, float amount, float height) {
    float s = clamp(depth / max(height, 1.0), 0.0, 1.0);
    return amount * (1.0 - sqrt(max((2.0 - s) * s, 0.0)));
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 localCoord = coord + offset;
    float2 centeredCoord = localCoord - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);

    float sd = sdContinuousRoundedRect(centeredCoord, halfSize, radius);
    float depth = max(-sd, 0.0);
    float gradRadius = min(radius * 1.45, min(halfSize.x, halfSize.y));
    float2 centerNorm = length(centeredCoord) > 1e-3 ? normalize(centeredCoord) : float2(0.0, 0.0);
    float2 grad = normalize(gradContinuousRoundedRect(centeredCoord, halfSize, gradRadius) + 0.35 * centerNorm);

    float bend = glassHqBend(depth, bevelAmount, bevelHeight);
    float2 refractedCoord = coord + grad * bend;

    float edgeZone = 1.0 - smoothstep(0.0, max(bleed, 1.0), depth);
    float2 disp = grad * (bleed * 0.42 * edgeZone);
    half4 baseSample = content.eval(refractedCoord);
    half rCh = content.eval(refractedCoord + disp).r;
    half bCh = content.eval(refractedCoord - disp).b;
    float3 rgb = mix(
        float3(baseSample.rgb),
        float3(rCh, baseSample.g, bCh),
        clamp(bleedOpacity * 2.4 * edgeZone, 0.0, 1.0)
    );

    // High-luma tone compression so bright imagery stays velvety rather than clipping white
    float luma = dot(rgb, float3(0.2126, 0.7152, 0.0722));
    float compressedLuma = luma / (1.0 + luma / max(maxLuma, 0.25));
    float lumaScale = luma > 1e-4 ? compressedLuma / luma : 1.0;
    float toneStrength = mix(0.75, 0.38, isClear);
    rgb *= mix(1.0, lumaScale, toneStrength);

    // Subtle vibrancy / optical clarity lift matching Glass-HQ Regular & Clear presets
    float satBoost = mix(1.16, 1.32, isClear);
    float finalLuma = dot(rgb, float3(0.2126, 0.7152, 0.0722));
    rgb = clamp(mix(float3(finalLuma), rgb, satBoost), 0.0, 1.0);

    // Regular fill contrast veil vs Clear crystal depth
    float3 veilColor = isDark > 0.5 ? float3(0.08, 0.09, 0.11) : float3(0.97, 0.98, 1.0);
    float veilStrength = mix(isDark > 0.5 ? 0.32 : 0.38, isDark > 0.5 ? 0.10 : 0.12, isClear);
    rgb = mix(rgb, veilColor, veilStrength);

    // Optional Glass-HQ user tint color
    if (tintColor.a > 0.002) {
        rgb = mix(rgb, float3(tintColor.rgb), clamp(float(tintColor.a), 0.0, 0.85));
    }

    // 2-component specular inner bevel (1px crisp edge + 8px soft horizontal 2-lobe sheen)
    float sharpRim = 1.0 - smoothstep(0.0, 1.6, depth);
    float softBevel = 1.0 - smoothstep(0.0, 9.0, depth);
    float horizLobe = 0.28 + 0.72 * pow(abs(grad.y), 1.4);
    float specStrength = mix(0.24, 0.42, isClear) * (isDark > 0.5 ? 1.0 : 1.15);
    rgb += float3(1.0) * (sharpRim * 0.65 + softBevel * 0.35) * horizLobe * specStrength;

    // Interactive press/drag Flex pointer glow
    if (pressAmount > 0.001) {
        float distToPointer = length(localCoord - pointerPos);
        float spread = max(min(size.x, size.y) * 0.70, 28.0);
        float radial = exp(-distToPointer / spread) * clamp(pressAmount, 0.0, 1.25);
        rgb += float3(1.0) * radial * mix(0.16, 0.24, isClear);
    }

    return half4(clamp(half3(rgb), 0.0, 1.0), baseSample.a);
}"""

/**
 * Horizontal 2-lobe specular hairline highlight matching Glass-HQ's outer rim.
 */
@Language("AGSL")
internal const val GlassHqHighlightShaderString = """
uniform float2 size;
uniform float4 cornerRadii;
layout(color) uniform half4 color;
uniform float isClear;
uniform float2 pointerPos;
uniform float pressAmount;

$RoundedRectSDF
$ContinuousSquircleSDF

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);
    float gradRadius = min(radius * 1.45, min(halfSize.x, halfSize.y));
    float2 grad = gradContinuousRoundedRect(centeredCoord, halfSize, gradRadius);

    // 2-lobe horizontal reflection stronger on top and bottom edges, tapering gently on sides
    float topBias = clamp(0.65 - 0.35 * grad.y, 0.25, 1.15);
    float horzLobe = 0.22 + 0.78 * pow(abs(grad.y), 1.35);
    float diagAccent = 0.20 * pow(abs(dot(grad, float2(0.7071, 0.7071))), 2.5);
    float baseIntensity = (horzLobe * topBias + diagAccent) * mix(0.82, 1.22, isClear);

    if (pressAmount > 0.001) {
        float d = length(coord - pointerPos);
        float glow = exp(-d / max(min(size.x, size.y) * 0.55, 24.0)) * clamp(pressAmount, 0.0, 1.25);
        baseIntensity += glow * 0.55;
    }

    return color * clamp(baseIntensity, 0.0, 1.35);
}"""

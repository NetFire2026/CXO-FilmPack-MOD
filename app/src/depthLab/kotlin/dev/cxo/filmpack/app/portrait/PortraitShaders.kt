package dev.cxo.filmpack.app.portrait

/**
 * Faithful GLES 3.10 compute shader ports of all 5 kernels from `PortraitRetouch.metal`
 * (`cxoPortraitBlemish`, `cxoPortraitRetouch`, `cxoPortraitFaceWarp`,
 *  `cxoPortraitBgExtrapolate`, `cxoPortraitBodyWarp`), plus an SSBO readback helper.
 */
internal object PortraitShaders {

    private const val COMMON_HELPERS = """
float luma709(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

float skinChromaWeight(vec3 rgb) {
    vec3 c = clamp(rgb, 0.0, 1.0);
    float y  =  0.2990 * c.r + 0.5870 * c.g + 0.1140 * c.b;
    float cb = -0.1687 * c.r - 0.3313 * c.g + 0.5000 * c.b + 0.5;
    float cr =  0.5000 * c.r - 0.4187 * c.g - 0.0813 * c.b + 0.5;
    float wY  = smoothstep(0.025, 0.11, y) * (1.0 - smoothstep(0.99, 1.08, y));
    float wCb = smoothstep(0.30, 0.37, cb) * (1.0 - smoothstep(0.52, 0.58, cb));
    float wCr = smoothstep(0.49, 0.535, cr) * (1.0 - smoothstep(0.73, 0.80, cr));
    float specRelax = smoothstep(0.72, 0.92, y);
    float warmBias = mix(smoothstep(-0.05, 0.025, c.r - c.b), 1.0, specRelax);
    return clamp(wY * wCb * wCr * warmBias, 0.0, 1.0);
}
"""

    // ========================================================================
    // Pass 1: cxoPortraitBlemish
    // ========================================================================
    const val CXO_PORTRAIT_BLEMISH_SHADER = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;

struct PortraitBlemishSpot {
    vec2 center;
    float radius;
    float aspect;
};

uniform highp sampler2D srcTex;
uniform highp sampler2D maskATex;
uniform highp sampler2D maskCTex;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dstTex;
layout(std430, binding = 1) readonly buffer Spots {
    PortraitBlemishSpot spots[];
};

uniform int uTileWidth;
uniform int uFullWidth;
uniform int uFullHeight;
uniform int uSrcTop;
uniform int uSrcHeight;
uniform int uBlemishSpotCount;
uniform float uAcne;
uniform float uFreckles;
uniform float uDeShine;
uniform float uWrinkles;
uniform float uFilterRadiusPx;
""" + COMMON_HELPERS + """
void main() {
    ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
    if (gid.x >= uTileWidth || gid.y >= uSrcHeight) { return; }

    float globalX = float(gid.x) + 0.5;
    float globalY = float(uSrcTop + gid.y) + 0.5;
    vec2 uvFull = vec2(globalX / float(uFullWidth), globalY / float(uFullHeight));
    vec2 srcUV = vec2(globalX / float(uTileWidth), (float(gid.y) + 0.5) / float(uSrcHeight));

    vec3 orig = textureLod(srcTex, srcUV, 0.0).rgb;
    vec3 color = orig;

    float skinMask = textureLod(maskATex, uvFull, 0.0).r;
    float wrinkleMask = textureLod(maskCTex, uvFull, 0.0).r;

    bool doAutoBlemish = (skinMask > 0.002) && (uAcne > 0.001 || uFreckles > 0.001 || uDeShine > 0.001);
    bool doWrinkles = (wrinkleMask > 0.002) && (uWrinkles > 0.001);

    if (doAutoBlemish || doWrinkles) {
        float skinW = skinChromaWeight(orig);
        float effSkin = skinMask * mix(0.25, 1.0, skinW);
        vec2 texel = vec2(1.0 / float(uTileWidth), 1.0 / float(uSrcHeight));
        float rad = max(2.2, uFilterRadiusPx * 1.45);

        vec3 bgAcc = vec3(0.0);
        float bgWSum = 0.0;
        vec3 fineAcc = orig;
        float fineWSum = 1.0;

        float golden = 2.39996323;
        float origY = luma709(orig);
        for (int i = 0; i < 12; ++i) {
            float angle = float(i) * (6.2831853 / 12.0) + 0.25;
            vec2 dPx = vec2(cos(angle), sin(angle)) * rad;
            vec2 sUV = clamp(srcUV + dPx * texel, vec2(0.0), vec2(1.0));
            vec3 sCol = textureLod(srcTex, sUV, 0.0).rgb;
            float sSkin = skinChromaWeight(sCol);
            float sY = luma709(sCol);
            float sRed = max(0.0, (sCol.r - sCol.g) - 0.18);
            float notDarkOutlier = smoothstep(-0.18, 0.04, sY - origY + 0.06);
            float notSpecOutlier = 1.0 - smoothstep(0.84, 0.98, sY);
            float w = (0.15 + 0.85 * sSkin) * notDarkOutlier * mix(1.0, notSpecOutlier, uDeShine) * exp(-sRed * 4.0);
            bgAcc += sCol * w;
            bgWSum += w;
        }
        for (int i = 1; i <= 4; ++i) {
            float angle = float(i) * golden;
            vec2 dPx = vec2(cos(angle), sin(angle)) * max(1.0, rad * 0.32);
            vec2 sUV = clamp(srcUV + dPx * texel, vec2(0.0), vec2(1.0));
            vec3 sCol = textureLod(srcTex, sUV, 0.0).rgb;
            fineAcc += sCol;
            fineWSum += 1.0;
        }

        vec3 bg = (bgWSum > 1e-4) ? (bgAcc / bgWSum) : orig;
        vec3 microDetail = orig - (fineAcc / fineWSum);
        float bgY = luma709(bg);
        float darkDeficit = max(0.0, bgY - origY);

        // 1A. Auto Acne (redness + dark-red marks + 3D side-lit dipole closed-comedone bump detection)
        if (uAcne > 0.001 && effSkin > 0.002) {
            float origRG = orig.r - orig.g;
            float bgRG = bg.r - bg.g;
            float redExcess = max(0.0, origRG - bgRG);
            float acneScore = smoothstep(0.012, 0.075, redExcess + darkDeficit * 0.55)
                            * smoothstep(0.006, 0.032, redExcess);
            float darkRedScore = smoothstep(0.030, 0.11, darkDeficit)
                               * smoothstep(0.004, 0.025, origRG - bgRG + 0.01);

            float brightExcess = max(0.0, origY - bgY);
            float bumpScore = 0.0;
            if (brightExcess > 0.012 || darkDeficit > 0.014) {
                float maxOppDark = 0.0;
                float maxOppBright = 0.0;
                float sameBrightCount = 0.0;
                float sameDarkCount = 0.0;
                for (int d = 0; d < 8; ++d) {
                    float ang = float(d) * (6.2831853 / 8.0);
                    vec2 dir = vec2(cos(ang), sin(ang));
                    vec2 uvNear = clamp(srcUV + dir * (rad * 0.58) * texel, vec2(0.0), vec2(1.0));
                    vec2 uvFar  = clamp(srcUV + dir * (rad * 1.00) * texel, vec2(0.0), vec2(1.0));
                    float yNear = luma709(textureLod(srcTex, uvNear, 0.0).rgb);
                    float yFar  = luma709(textureLod(srcTex, uvFar, 0.0).rgb);
                    maxOppDark = max(maxOppDark, max(bgY - yNear, bgY - yFar));
                    maxOppBright = max(maxOppBright, max(yNear - bgY, yFar - bgY));
                    if (yNear - bgY > 0.015) { sameBrightCount += 1.0; }
                    if (bgY - yNear > 0.015) { sameDarkCount += 1.0; }
                }
                float litIsolated = 1.0 - smoothstep(4.0, 6.5, sameBrightCount);
                float litBump = smoothstep(0.014, 0.065, brightExcess)
                              * smoothstep(0.012, 0.055, maxOppDark)
                              * litIsolated
                              * (1.0 - smoothstep(0.26, 0.44, brightExcess));
                float darkIsolated = 1.0 - smoothstep(4.0, 6.5, sameDarkCount);
                float shadowBump = smoothstep(0.016, 0.072, darkDeficit)
                                 * smoothstep(0.012, 0.055, maxOppBright)
                                 * darkIsolated
                                 * (1.0 - smoothstep(0.26, 0.44, darkDeficit));
                bumpScore = max(litBump, shadowBump);
            }

            float baseAcne = max(acneScore, darkRedScore * 0.85);
            float bumpTerm = bumpScore * 0.92;
            float maskAcne = clamp(max(baseAcne, bumpTerm) * uAcne * effSkin, 0.0, 0.96);
            if (maskAcne > 0.001) {
                float detailKeep = (bumpTerm > baseAcne) ? 0.14 : 0.32;
                vec3 rebuilt = bg + microDetail * detailKeep;
                color = mix(color, rebuilt, maskAcne);
            }
        }

        // 1B. Auto Freckles
        if (uFreckles > 0.001 && effSkin > 0.002) {
            float curY = luma709(color);
            float brownDeficit = max(0.0, bgY - curY);
            float spotW = smoothstep(0.022, 0.095, brownDeficit) * (1.0 - smoothstep(0.28, 0.45, brownDeficit));
            float maskFreckle = clamp(spotW * uFreckles * effSkin * 0.92, 0.0, 0.92);
            if (maskFreckle > 0.001) {
                vec3 rebuilt = bg + microDetail * 0.38;
                color = mix(color, rebuilt, maskFreckle);
            }
        }

        // 1C. De-Shine
        if (uDeShine > 0.001 && skinMask > 0.002) {
            float curY = luma709(color);
            float maxC = max(color.r, max(color.g, color.b));
            float minC = min(color.r, min(color.g, color.b));
            float sat = (maxC > 1e-4) ? (maxC - minC) / maxC : 0.0;
            float specExcess = max(0.0, curY - bgY);
            float brightW = smoothstep(0.58, 0.86, curY);
            float lowSatW = 1.0 - smoothstep(0.18, 0.42, sat);
            float shineScore = brightW * max(lowSatW * 0.85, smoothstep(0.03, 0.14, specExcess));
            float amt = clamp(shineScore * uDeShine * skinMask, 0.0, 0.88);
            if (amt > 0.001) {
                float targetY = mix(curY, min(curY, bgY + 0.06), amt * 0.78);
                vec3 bgChroma = bg / max(bgY, 0.08);
                vec3 matteSkin = clamp(bgChroma * targetY, 0.0, 1.0);
                color = mix(color, matteSkin, amt * 0.85);
            }
        }

        // 1D. Forehead & Crow's-Feet Fine Wrinkles
        if (doWrinkles) {
            float curY = luma709(color);
            float groove = max(0.0, bgY - curY);
            float creaseW = smoothstep(0.008, 0.065, groove);
            float amt = clamp(creaseW * uWrinkles * wrinkleMask * mix(0.35, 1.0, skinW), 0.0, 0.88);
            if (amt > 0.001) {
                color = mix(color, bg + microDetail * 0.45, amt * 0.78);
            }
        }
    }

    // 1E. Manual Tap Blemish Spots
    if (uBlemishSpotCount > 0) {
        vec2 texelFull = vec2(1.0 / float(uFullWidth), 1.0 / float(uFullHeight));
        for (int i = 0; i < uBlemishSpotCount; ++i) {
            PortraitBlemishSpot sp = spots[i];
            vec2 diff = uvFull - sp.center;
            diff.y /= max(0.25, sp.aspect);
            float dist = length(diff);
            if (dist < sp.radius && sp.radius > 1e-4) {
                float t = dist / sp.radius;
                float feather = 1.0 - smoothstep(0.35, 1.0, t);

                vec3 ringAcc = vec3(0.0);
                float ringW = 0.0;
                for (int k = 0; k < 12; ++k) {
                    float a = float(k) * (6.2831853 / 12.0);
                    float rr = sp.radius * (((k & 1) == 0) ? 1.42 : 1.78);
                    vec2 offsetNorm = vec2(cos(a) * rr, sin(a) * rr * sp.aspect);
                    vec2 sampleFull = clamp(sp.center + offsetNorm, vec2(0.0), vec2(1.0));
                    float sy = sampleFull.y * float(uFullHeight) - float(uSrcTop);
                    vec2 sUV = vec2(sampleFull.x, clamp(sy / float(uSrcHeight), 0.0, 1.0));
                    ringAcc += textureLod(srcTex, sUV, 0.0).rgb;
                    ringW += 1.0;
                }
                vec3 patchBase = ringAcc / max(ringW, 1.0);
                vec2 texSrcFull = clamp(sp.center + vec2(sp.radius * 1.65, 0.0) + (uvFull - sp.center), vec2(0.0), vec2(1.0));
                float ty = texSrcFull.y * float(uFullHeight) - float(uSrcTop);
                vec2 tUV = vec2(texSrcFull.x, clamp(ty / float(uSrcHeight), 0.0, 1.0));
                vec3 tSample = textureLod(srcTex, tUV, 0.0).rgb;
                vec3 tBlur = (
                    textureLod(srcTex, clamp(tUV + vec2(texelFull.x * 2.0, 0.0), vec2(0.0), vec2(1.0)), 0.0).rgb +
                    textureLod(srcTex, clamp(tUV - vec2(texelFull.x * 2.0, 0.0), vec2(0.0), vec2(1.0)), 0.0).rgb
                ) * 0.5;
                vec3 borrowedGrain = (tSample - tBlur) * 0.65;
                color = mix(color, clamp(patchBase + borrowedGrain, 0.0, 1.0), feather);
            }
        }
    }

    imageStore(dstTex, gid, vec4(clamp(color, 0.0, 1.0), 1.0));
}
"""

    // ========================================================================
    // Pass 2: cxoPortraitRetouch
    // ========================================================================
    const val CXO_PORTRAIT_RETOUCH_SHADER = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;

uniform highp sampler2D srcTex;
uniform highp sampler2D maskATex;
uniform highp sampler2D maskBTex;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dstTex;

uniform int uTileWidth;
uniform int uTileHeight;
uniform int uFullWidth;
uniform int uFullHeight;
uniform int uTileTop;
uniform int uSrcTop;
uniform int uSrcHeight;
uniform int uSmoothMode;
uniform float uSmooth;
uniform float uTexture;
uniform float uSkinTone;
uniform float uSkinEven;
uniform float uSkinRosy;
uniform float uDarkCircles;
uniform float uSmileLines;
uniform float uEyeBrighten;
uniform float uTeethWhiten;
uniform float uLipTint;
uniform float uFilterRadiusPx;
uniform float uSigmaColor;
uniform vec4 uRefSkinChroma;
""" + COMMON_HELPERS + """
void main() {
    ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
    if (gid.x >= uTileWidth || gid.y >= uTileHeight) { return; }

    float globalX = float(gid.x) + 0.5;
    float globalY = float(uTileTop + gid.y) + 0.5;
    vec2 uvFull = vec2(globalX / float(uFullWidth), globalY / float(uFullHeight));

    float srcY = float((uTileTop - uSrcTop) + gid.y) + 0.5;
    vec2 srcUV = vec2(globalX / float(uTileWidth), srcY / float(uSrcHeight));

    vec3 orig = textureLod(srcTex, srcUV, 0.0).rgb;
    vec4 mA = textureLod(maskATex, uvFull, 0.0);
    vec4 mB = textureLod(maskBTex, uvFull, 0.0);

    float skinMask = mA.r;
    float darkMask = mA.g;
    float smileMask = mA.b;
    float irisMask = mA.a;
    float teethMask = mB.r;
    float scleraMask = mB.g;
    float lipMask = mB.a;

    float anyMask = max(max(skinMask, max(darkMask, smileMask)), max(max(irisMask, lipMask), max(teethMask, scleraMask)));
    if (anyMask <= 0.001) {
        imageStore(dstTex, gid, vec4(orig, 1.0));
        return;
    }

    float skinW = skinChromaWeight(orig);
    float effSkin = skinMask * skinW;
    float effDark = darkMask * mix(0.35, 1.0, skinW);
    float effSmile = smileMask * mix(0.35, 1.0, skinW);

    vec3 color = orig;
    vec2 texel = vec2(1.0 / float(uTileWidth), 1.0 / float(uSrcHeight));
    float rad = max(1.5, uFilterRadiusPx);

    bool needLowFreq = (effSkin * uSmooth > 0.001) || (effSkin * uSkinEven > 0.001) ||
                       (effDark * uDarkCircles > 0.001) || (effSmile * uSmileLines > 0.001);

    vec3 low = orig;
    vec3 macroLow = orig;

    if (needLowFreq) {
        float golden = 2.39996323;
        float invTwoSigmaSpace = 1.0 / (2.0 * rad * rad * 0.32);
        float invTwoSigmaColor = 1.0 / max(1e-4, 2.0 * uSigmaColor * uSigmaColor);

        vec3 acc = orig;
        float wSum = 1.0;
        for (int i = 1; i <= 16; ++i) {
            float fi = float(i);
            float rNorm = sqrt(fi / 16.0);
            float angle = fi * golden;
            vec2 dPx = vec2(cos(angle), sin(angle)) * (rNorm * rad);
            vec2 sampleUV = clamp(srcUV + dPx * texel, vec2(0.0), vec2(1.0));
            vec3 sCol = textureLod(srcTex, sampleUV, 0.0).rgb;
            vec3 diff = sCol - orig;
            float dist2 = dot(dPx, dPx);
            float colorDist2 = dot(diff, diff);
            float w = exp(-dist2 * invTwoSigmaSpace - colorDist2 * invTwoSigmaColor);
            acc += sCol * w;
            wSum += w;
        }
        low = acc / max(wSum, 1e-5);

        if ((uSmoothMode == 0 && effSkin * uSmooth > 0.001) || (effSkin * uSkinEven > 0.001)) {
            float macroRad = rad * 1.95;
            float invMacroSpace = 1.0 / (2.0 * macroRad * macroRad * 0.38);
            float invMacroColor = 1.0 / max(1e-4, 2.0 * (uSigmaColor * 1.75) * (uSigmaColor * 1.75));
            vec3 mAcc = orig;
            float mWSum = 1.0;
            for (int i = 1; i <= 16; ++i) {
                float fi = float(i);
                float rNorm = sqrt(fi / 16.0);
                float angle = fi * golden + 1.1;
                vec2 dPx = vec2(cos(angle), sin(angle)) * (rNorm * macroRad);
                vec2 sampleUV = clamp(srcUV + dPx * texel, vec2(0.0), vec2(1.0));
                vec3 sCol = textureLod(srcTex, sampleUV, 0.0).rgb;
                vec3 diff = sCol - orig;
                float dist2 = dot(dPx, dPx);
                float colorDist2 = dot(diff, diff);
                float w = exp(-dist2 * invMacroSpace - colorDist2 * invMacroColor);
                mAcc += sCol * w;
                mWSum += w;
            }
            macroLow = mAcc / max(mWSum, 1e-5);
        }
    }

    // 2A. Skin Smoothing: Neutral Gray (Dodge & Burn) vs Frequency Separation
    if (effSkin * uSmooth > 0.001) {
        float amt = clamp(effSkin * uSmooth, 0.0, 1.0);
        if (uSmoothMode == 0) {
            vec3 finePores = orig - low;
            vec3 midUneven = low - macroLow;
            float poreKeep = mix(0.62, 1.0, clamp(uTexture, 0.0, 1.0));
            vec3 dodgeBurn = macroLow + midUneven * (1.0 - amt * 0.78) + finePores * poreKeep;
            color = mix(color, clamp(dodgeBurn, 0.0, 1.0), amt);
        } else {
            vec3 high = orig - low;
            vec3 recomposed = low + high * clamp(uTexture, 0.0, 1.0);
            color = mix(color, clamp(recomposed, 0.0, 1.0), amt);
        }
    }

    // 2B. Skin Even
    if (effSkin * uSkinEven > 0.001) {
        float amt = clamp(effSkin * uSkinEven, 0.0, 1.0);
        float curY = max(0.05, luma709(color));
        vec3 targetRef = (uRefSkinChroma.w > 0.5) ? uRefSkinChroma.rgb : macroLow;
        float refY = max(0.05, luma709(targetRef));
        vec3 targetChroma = targetRef / refY;
        vec3 evened = clamp(targetChroma * curY, 0.0, 1.0);
        color = mix(color, evened, amt * 0.58);
    }

    // 2C. Skin Rosy
    if (effSkin * uSkinRosy > 0.001) {
        float amt = clamp(effSkin * uSkinRosy, 0.0, 1.0);
        float y = luma709(color);
        float midCurve = smoothstep(0.10, 0.35, y) * (1.0 - smoothstep(0.75, 0.98, y));
        vec3 rosyShift = vec3(0.058, -0.012, 0.008) * amt * (0.35 + 0.65 * midCurve);
        color = clamp(color + rosyShift, 0.0, 1.0);
    }

    // 2D. Under-eye dark circles softening
    if (effDark * uDarkCircles > 0.001) {
        float amt = clamp(effDark * uDarkCircles, 0.0, 1.0);
        vec3 high = orig - low;
        vec3 softened = low + high * 0.80;
        float y = luma709(softened);
        float lift = amt * 0.14 * (1.0 - y) * smoothstep(0.05, 0.25, y);
        vec3 lifted = softened + vec3(lift * 1.06, lift * 1.00, lift * 0.88);
        color = mix(color, lifted, amt * 0.82);
    }

    // 2E. Nasolabial smile lines softening
    if (effSmile * uSmileLines > 0.001) {
        float amt = clamp(effSmile * uSmileLines, 0.0, 1.0);
        vec3 high = orig - low;
        vec3 softened = low + high * 0.74;
        float y = luma709(softened);
        float lift = amt * 0.10 * (1.0 - y) * smoothstep(0.06, 0.28, y);
        color = mix(color, softened + vec3(lift), amt * 0.78);
    }

    // 2F. Skin tone brightening (-1..1)
    if (effSkin > 0.001 && abs(uSkinTone) > 0.001) {
        float amt = effSkin * uSkinTone;
        float y = luma709(color);
        float curve = y * (1.0 - y) * 4.0;
        float delta = amt * 0.16 * (0.35 + 0.65 * curve);
        vec3 tint = (amt > 0.0) ? vec3(1.03, 1.00, 0.97) : vec3(0.98, 0.99, 1.01);
        color = clamp(color + delta * tint, 0.0, 1.0);
    }

    // 2G. Eye brightening / catchlight
    if ((irisMask > 0.001 || scleraMask > 0.001) && uEyeBrighten > 0.001) {
        vec3 blur3 = (
            textureLod(srcTex, srcUV + vec2( texel.x,  texel.y), 0.0).rgb +
            textureLod(srcTex, srcUV + vec2(-texel.x,  texel.y), 0.0).rgb +
            textureLod(srcTex, srcUV + vec2( texel.x, -texel.y), 0.0).rgb +
            textureLod(srcTex, srcUV + vec2(-texel.x, -texel.y), 0.0).rgb
        ) * 0.25;
        vec3 detail = color - blur3;

        if (irisMask > 0.001) {
            float amt = irisMask * uEyeBrighten;
            float y = luma709(color);
            float catchlight = smoothstep(0.45, 0.85, y) * 0.16 * amt;
            vec3 boosted = color + detail * (0.85 * amt) + vec3(catchlight);
            float yB = luma709(boosted);
            boosted = mix(vec3(yB), boosted, 1.0 + 0.18 * amt);
            color = mix(color, clamp(boosted, 0.0, 1.0), amt);
        }

        if (scleraMask > 0.001) {
            float amt = scleraMask * uEyeBrighten * 0.55;
            float y = luma709(color);
            vec3 neutral = mix(color, vec3(y), 0.35 * amt);
            vec3 brightened = neutral + vec3(0.06 * amt * (1.0 - y));
            color = mix(color, clamp(brightened, 0.0, 1.0), amt);
        }
    }

    // 2H. Natural teeth whitening
    if (teethMask > 0.001 && uTeethWhiten > 0.001) {
        float y = luma709(color);
        float maxC = max(color.r, max(color.g, color.b));
        float minC = min(color.r, min(color.g, color.b));
        float sat = (maxC > 1e-4) ? (maxC - minC) / maxC : 0.0;
        float toothLumaW = smoothstep(0.22, 0.48, y);
        float notRedLip = 1.0 - smoothstep(0.14, 0.32, color.r - color.g);
        float yellowCast = clamp((color.r + color.g) * 0.5 - color.b, 0.0, 0.5);
        float amt = teethMask * toothLumaW * notRedLip * uTeethWhiten;
        if (amt > 0.001) {
            vec3 deYellow = color;
            deYellow.b = min(1.0, deYellow.b + yellowCast * 0.72 * amt);
            float yNew = luma709(deYellow);
            vec3 whitened = mix(deYellow, vec3(yNew), clamp(0.45 * amt * (0.4 + sat), 0.0, 0.75));
            whitened += vec3(0.085 * amt * (1.0 - yNew));
            color = mix(color, clamp(whitened, 0.0, 1.0), amt);
        }
    }

    // 2I. Natural Lip Tint
    if (lipMask > 0.001 && uLipTint > 0.001) {
        float amt = clamp(lipMask * uLipTint, 0.0, 1.0);
        float y = luma709(color);
        float glossGuard = 1.0 - smoothstep(0.72, 0.94, y);
        float cavityGuard = smoothstep(0.06, 0.22, y);
        float eff = amt * glossGuard * cavityGuard;
        if (eff > 0.001) {
            vec3 targetLip = vec3(
                min(1.0, color.r * 1.12 + 0.055),
                color.g * 0.91,
                color.b * 0.93 + 0.012
            );
            vec3 tinted = mix(color, targetLip, eff * 0.62);
            float yT = luma709(tinted);
            tinted = mix(vec3(yT), tinted, 1.0 + 0.22 * eff);
            color = clamp(tinted, 0.0, 1.0);
        }
    }

    imageStore(dstTex, gid, vec4(clamp(color, 0.0, 1.0), 1.0));
}
"""

    // ========================================================================
    // Pass 3: cxoPortraitFaceWarp
    // ========================================================================
    const val CXO_PORTRAIT_FACE_WARP_SHADER = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;

struct PortraitWarpPoint {
    vec2 anchor;
    vec2 delta;
    float radius;
    float aspect;
    uint kind;
    float _pad;
};

uniform highp sampler2D srcTex;
uniform highp sampler2D maskBTex;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dstTex;
layout(std430, binding = 1) readonly buffer Warps {
    PortraitWarpPoint warps[];
};

uniform int uTileWidth;
uniform int uFullWidth;
uniform int uFullHeight;
uniform int uSrcTop;
uniform int uSrcHeight;
uniform int uFaceWarpCount;

void main() {
    ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
    if (gid.x >= uTileWidth || gid.y >= uSrcHeight) { return; }

    float globalY = float(uSrcTop + gid.y) + 0.5;
    vec2 uvFull = vec2((float(gid.x) + 0.5) / float(uFullWidth), globalY / float(uFullHeight));

    vec2 offset = vec2(0.0);
    if (uFaceWarpCount > 0) {
        float boundaryGuard = textureLod(maskBTex, uvFull, 0.0).b;
        for (int i = 0; i < uFaceWarpCount; ++i) {
            PortraitWarpPoint pt = warps[i];
            vec2 diff = uvFull - pt.anchor;
            vec2 diffIso = vec2(diff.x * pt.aspect, diff.y);
            float dist = length(diffIso);
            if (dist < pt.radius && pt.radius > 1e-5) {
                float t = dist / pt.radius;
                float c = cos(t * 1.5707963);
                float w = c * c;
                if (pt.kind == 0u) {
                    if (boundaryGuard > 0.001) {
                        offset -= pt.delta * (w * boundaryGuard);
                    }
                } else {
                    float scale = pt.delta.x * w;
                    offset -= diff * scale;
                }
            }
        }
    }

    vec2 warpedFull = clamp(uvFull + offset, vec2(0.0), vec2(1.0));
    float srcY = warpedFull.y * float(uFullHeight) - float(uSrcTop);
    vec2 srcUV = vec2(warpedFull.x, clamp(srcY / float(uSrcHeight), 0.0, 1.0));
    vec3 rgb = textureLod(srcTex, srcUV, 0.0).rgb;
    imageStore(dstTex, gid, vec4(rgb, 1.0));
}
"""

    // ========================================================================
    // Pass 4A: cxoPortraitBgExtrapolate
    // ========================================================================
    const val CXO_PORTRAIT_BG_EXTRAPOLATE_SHADER = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;

uniform highp sampler2D srcTex;
uniform highp sampler2D maskCTex;
layout(rgba16f, binding = 0) writeonly uniform highp image2D bgTex;

uniform int uTileWidth;
uniform int uFullWidth;
uniform int uFullHeight;
uniform int uSrcTop;
uniform int uSrcHeight;

void main() {
    ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
    if (gid.x >= uTileWidth || gid.y >= uSrcHeight) { return; }

    float globalX = float(gid.x) + 0.5;
    float globalY = float(uSrcTop + gid.y) + 0.5;
    vec2 uvFull = vec2(globalX / float(uFullWidth), globalY / float(uFullHeight));
    vec2 srcUV = vec2(globalX / float(uTileWidth), (float(gid.y) + 0.5) / float(uSrcHeight));

    float pMask = textureLod(maskCTex, uvFull, 0.0).g;
    if (pMask <= 0.05) {
        imageStore(bgTex, gid, vec4(textureLod(srcTex, srcUV, 0.0).rgb, 1.0));
        return;
    }

    float maxSearch = 0.042;
    float aspect = float(uFullWidth) / max(1.0, float(uFullHeight));
    vec3 acc = vec3(0.0);
    float wSum = 0.0;

    for (int d = 0; d < 12; ++d) {
        float angle = float(d) * (6.2831853 / 12.0);
        vec2 dir = vec2(cos(angle), sin(angle) * aspect);
        for (int step = 1; step <= 6; ++step) {
            float frac = float(step) / 6.0;
            vec2 candFull = clamp(uvFull + dir * (maxSearch * frac), vec2(0.0), vec2(1.0));
            float candMask = textureLod(maskCTex, candFull, 0.0).g;
            if (candMask < 0.08) {
                float sy = candFull.y * float(uFullHeight) - float(uSrcTop);
                vec2 candSrcUV = vec2(candFull.x, clamp(sy / float(uSrcHeight), 0.0, 1.0));
                float w = 1.0 / (frac * frac + 0.04);
                acc += textureLod(srcTex, candSrcUV, 0.0).rgb * w;
                wSum += w;
                break;
            }
        }
    }

    vec3 outRGB = (wSum > 1e-4) ? (acc / wSum) : textureLod(srcTex, srcUV, 0.0).rgb;
    imageStore(bgTex, gid, vec4(outRGB, 1.0));
}
"""

    // ========================================================================
    // Pass 4B: cxoPortraitBodyWarp
    // ========================================================================
    const val CXO_PORTRAIT_BODY_WARP_SHADER = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;

struct PortraitBodyBone {
    vec2 p0;
    vec2 p1;
    float radius;
    float strength;
    float aspect;
    uint kind;
};

struct PortraitLegBand {
    float hipY;
    float ankleY;
    float strength;
    float _pad;
};

uniform highp sampler2D srcTex;
uniform highp sampler2D bgTex;
uniform highp sampler2D maskCTex;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dstTex;
layout(std430, binding = 1) readonly buffer Bones {
    PortraitBodyBone bones[];
};
layout(std430, binding = 2) readonly buffer LegBands {
    PortraitLegBand legBands[];
};

uniform int uTileWidth;
uniform int uTileHeight;
uniform int uFullWidth;
uniform int uFullHeight;
uniform int uTileTop;
uniform int uSrcTop;
uniform int uSrcHeight;
uniform int uBodyBoneCount;
uniform int uLegBandCount;

void main() {
    ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
    if (gid.x >= uTileWidth || gid.y >= uTileHeight) { return; }

    float globalX = float(gid.x) + 0.5;
    float globalY = float(uTileTop + gid.y) + 0.5;
    vec2 uvFull = vec2(globalX / float(uFullWidth), globalY / float(uFullHeight));

    // 1. Leg Lengthening
    vec2 legUV = uvFull;
    if (uLegBandCount > 0) {
        PortraitLegBand band = legBands[0];
        float span = band.ankleY - band.hipY;
        if (band.strength > 0.001 && span > 0.05 && uvFull.y > band.hipY && uvFull.y < band.ankleY) {
            float t = (uvFull.y - band.hipY) / span;
            float bell = sin(t * 3.14159265);
            float bell2 = bell * bell;
            float maxShift = span * 0.14 * clamp(band.strength, 0.0, 1.0);
            legUV.y = clamp(uvFull.y - maxShift * bell2 * (1.0 - 0.35 * t), 0.0, 1.0);
        }
    }

    float pMask = textureLod(maskCTex, legUV, 0.0).g;

    // 2. Skeleton-Driven Inward Slimming + Head Shrink
    vec2 slimOffset = vec2(0.0);
    if (uBodyBoneCount > 0 && pMask > 0.02) {
        float maskGate = smoothstep(0.02, 0.28, pMask);
        for (int i = 0; i < uBodyBoneCount; ++i) {
            PortraitBodyBone bone = bones[i];
            if (bone.kind == 0u) {
                vec2 ab = bone.p1 - bone.p0;
                vec2 abIso = vec2(ab.x * bone.aspect, ab.y);
                float len2 = dot(abIso, abIso);
                if (len2 < 1e-6 || bone.radius <= 1e-5) { continue; }
                vec2 ap = legUV - bone.p0;
                vec2 apIso = vec2(ap.x * bone.aspect, ap.y);
                float proj = dot(apIso, abIso) / len2;
                if (proj < -0.15 || proj > 1.15) { continue; }
                float clampedProj = clamp(proj, 0.0, 1.0);
                vec2 closest = bone.p0 + ab * clampedProj;
                vec2 perp = legUV - closest;
                vec2 perpIso = vec2(perp.x * bone.aspect, perp.y);
                float dist = length(perpIso);
                if (dist < bone.radius && dist > 1e-5) {
                    float endFade = smoothstep(-0.15, 0.18, proj) * (1.0 - smoothstep(0.82, 1.15, proj));
                    float rNorm = dist / bone.radius;
                    float radial = sin(rNorm * 3.14159265);
                    radial = radial * radial;
                    float push = bone.strength * radial * endFade * maskGate;
                    slimOffset += perp * push;
                }
            } else {
                vec2 diff = legUV - bone.p0;
                vec2 diffIso = vec2(diff.x * bone.aspect, diff.y);
                float dist = length(diffIso);
                if (dist < bone.radius && bone.radius > 1e-5) {
                    float t = dist / bone.radius;
                    float c = cos(t * 1.5707963);
                    float w = c * c * maskGate;
                    vec2 anchorCenter = mix(bone.p0, bone.p1, 0.25);
                    slimOffset += (legUV - anchorCenter) * (bone.strength * w);
                }
            }
        }
    }

    vec2 warpedFull = clamp(legUV + slimOffset, vec2(0.0), vec2(1.0));

    float legSrcY = legUV.y * float(uFullHeight) - float(uSrcTop);
    vec2 legSrcUV = vec2(legUV.x, clamp(legSrcY / float(uSrcHeight), 0.0, 1.0));

    float warpedSrcY = warpedFull.y * float(uFullHeight) - float(uSrcTop);
    vec2 warpedSrcUV = vec2(warpedFull.x, clamp(warpedSrcY / float(uSrcHeight), 0.0, 1.0));

    vec3 outColor;
    if (pMask <= 0.02) {
        outColor = textureLod(srcTex, legSrcUV, 0.0).rgb;
    } else {
        vec3 fgSample = textureLod(srcTex, warpedSrcUV, 0.0).rgb;
        float warpedPMask = textureLod(maskCTex, warpedFull, 0.0).g;
        float slimLen = length(slimOffset);
        if (slimLen > 1e-5 && warpedPMask < pMask - 0.04) {
            vec3 cleanBg = textureLod(bgTex, legSrcUV, 0.0).rgb;
            float keepFg = smoothstep(0.08, 0.48, warpedPMask);
            outColor = mix(cleanBg, fgSample, keepFg);
        } else {
            outColor = fgSample;
        }
    }

    imageStore(dstTex, gid, vec4(clamp(outColor, 0.0, 1.0), 1.0));
}
"""

    // ========================================================================
    // Readback Helper: copy final RGBA16F texture slice to float4 SSBO
    // ========================================================================
    const val CXO_PORTRAIT_READBACK_SHADER = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;

uniform highp sampler2D srcTex;
layout(std430, binding = 0) writeonly buffer OutPixels {
    vec4 pixels[];
};

uniform int uTileWidth;
uniform int uTileHeight;
uniform int uYOffset;

void main() {
    ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
    if (gid.x >= uTileWidth || gid.y >= uTileHeight) { return; }
    vec3 rgb = texelFetch(srcTex, ivec2(gid.x, gid.y + uYOffset), 0).rgb;
    pixels[gid.y * uTileWidth + gid.x] = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
"""
}

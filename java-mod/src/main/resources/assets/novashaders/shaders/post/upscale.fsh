#version 330

uniform sampler2D InSampler;

in vec2 texCoord;

layout(std140) uniform SamplerInfo {
    vec2 OutSize;
    vec2 InSize;
};

layout(std140) uniform UpscaleConfig {
    float Sharpen;
    float EdgeGain;
};

out vec4 fragColor;

// NovaShaders upscale pass (EASU-lite).
//
// The scene was rendered into a smaller main target (dynamic resolution),
// so this pass has to stretch it back up. Plain bilinear smears edges
// diagonally; instead we estimate the local gradient + curvature from the
// 3x3 neighbourhood and sample ALONG edges for longer than ACROSS them —
// exactly the trick FSR1's EASU uses, written compactly for this mod.
// The input sampler is bilinear, so each tap already interpolates.

float lumaOf(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

void main() {
    vec2 texel = 1.0 / InSize;

    vec3 b = texture(InSampler, texCoord).rgb;
    // 4-neighbours (bilinear sampler rounds these to texel centres well enough).
    vec3 d = texture(InSampler, texCoord + vec2(-texel.x, 0.0)).rgb;
    vec3 f = texture(InSampler, texCoord + vec2( texel.x, 0.0)).rgb;
    vec3 h = texture(InSampler, texCoord + vec2(0.0, -texel.y)).rgb;
    vec3 j = texture(InSampler, texCoord + vec2(0.0,  texel.y)).rgb;

    // Gradient (first derivative) and curvature (second derivative).
    vec2 dirGrad;
    dirGrad.x = lumaOf(f) - lumaOf(d);
    dirGrad.y = lumaOf(j) - lumaOf(h);
    vec2 dirCurv;
    dirCurv.x = lumaOf(f) + lumaOf(d) - 2.0 * lumaOf(b);
    dirCurv.y = lumaOf(j) + lumaOf(h) - 2.0 * lumaOf(b);

    // Edge direction = perpendicular to the gradient, compressed when the
    // curvature is high (corners get short taps, straight edges long ones).
    float lenGrad = abs(dirGrad.x) + abs(dirGrad.y);
    float lenCurv = abs(dirCurv.x) + abs(dirCurv.y);
    float edgeLen = clamp(0.35 + (1.0 - clamp(lenCurv * 3.0, 0.0, 1.0)) * EdgeGain, 0.05, 1.6);
    vec2 dir = lenGrad > 1e-5
        ? normalize(vec2(-dirGrad.y, dirGrad.x)) * edgeLen
        : vec2(0.0);

    // Sample along the edge (both directions) and across it; average with
    // the centre dominating so flat areas stay perfectly smooth.
    vec3 along1 = texture(InSampler, texCoord + dir * texel * 1.5).rgb;
    vec3 along2 = texture(InSampler, texCoord - dir * texel * 1.5).rgb;
    vec3 across1 = texture(InSampler, texCoord + vec2(dirGrad.x, dirGrad.y) * texel * 0.5).rgb;
    vec3 across2 = texture(InSampler, texCoord - vec2(dirGrad.x, dirGrad.y) * texel * 0.5).rgb;

    vec3 col = (b * 4.0 + (along1 + along2) * 1.5 + (across1 + across2) * 0.75) / 8.5;

    // Gentle unsharp so the stretch does not look soft. The second pass
    // (sharpen.fsh) adds the real RCAS-style sharpening.
    vec3 avg4 = (d + f + h + j) * 0.25;
    col += (col - avg4) * Sharpen * 0.25;

    fragColor = vec4(col, 1.0);
}

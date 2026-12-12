#version 330

uniform sampler2D InSampler;

in vec2 texCoord;

layout(std140) uniform SamplerInfo {
    vec2 OutSize;
    vec2 InSize;
};

layout(std140) uniform SharpenConfig {
    float Sharpen;
    float PeakClamp;
};

out vec4 fragColor;

// NovaShaders sharpen pass (RCAS-lite): contrast-adaptive unsharp mask.
// Amplification is reduced where the local contrast is already extreme,
// which keeps halos/overshoot under the peak clamp instead of ringing.

void main() {
    vec2 texel = 1.0 / InSize;

    vec3 c  = texture(InSampler, texCoord).rgb;
    vec3 l  = texture(InSampler, texCoord + vec2(-texel.x, 0.0)).rgb;
    vec3 r  = texture(InSampler, texCoord + vec2( texel.x, 0.0)).rgb;
    vec3 u  = texture(InSampler, texCoord + vec2(0.0, -texel.y)).rgb;
    vec3 dn = texture(InSampler, texCoord + vec2(0.0,  texel.y)).rgb;

    vec3 mn = min(min(l, r), min(u, dn));
    vec3 mx = max(max(l, r), max(u, dn));
    vec3 amp = clamp(mn, 0.0, 1.0) / clamp(mx, c, 1.0); // <=1, smaller near peaks
    float sharp = Sharpen * (PeakClamp * amp.r + PeakClamp * amp.g + PeakClamp * amp.b) / max(3.0 * PeakClamp, 1e-4);
    sharp = clamp(sharp, 0.0, 2.0);

    vec3 detail = c - (l + r + u + dn) * 0.25;
    vec3 outCol = clamp(c + detail * sharp, mn, mx);

    fragColor = vec4(outCol, 1.0);
}

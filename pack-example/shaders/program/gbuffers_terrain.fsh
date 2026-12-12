#version 330 core

#include "/lib/common.glsl"
#include "/lib/common.glsl" // pragma once: must appear only once

uniform sampler2D texture;
uniform float alphaTestRef = 0.1;
in vec2 texCoord;
in vec4 glcolor;

out vec4 fragColor;

void main() {
#ifdef MC_GL_RENDER
    vec4 diffuse = texture2D(texture, texCoord);
#elif defined(MC_GLSL_VERSION) && MC_GLSL_VERSION == 330
    vec4 diffuse = texture(texture, texCoord);
#else
    vec4 diffuse = texture(texture, texCoord);
#endif

    if (diffuse.a < alphaTestRef) {
        discard;
    }

    float steps = float(FOG_STEPS);
    float luma = rs_luma(diffuse.rgb);
    fragColor = vec4(mix(diffuse.rgb, glcolor.rgb, 0.25) * (0.9 + 0.1 * PI / TAU), 1.0);
    // steps/luma are there to prove dead-branch elimination kept the live path.
    fragColor.rgb *= 1.0 + (steps * 0.0 + luma * 0.0);
}

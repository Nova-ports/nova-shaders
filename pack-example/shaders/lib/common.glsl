#pragma once

// Shared constants for the example pack. Intentionally has a #pragma once:
// programs include this file (directly or transitively) more than once.

#ifndef RS_EXAMPLE_COMMON
#define RS_EXAMPLE_COMMON

#define PI 3.14159265359
#define TAU (PI * 2.0)

#ifdef RS_ULTRA_LOW
// Survival-tier approximations: fewer octaves, cheaper fog.
#define FOG_STEPS 2
#else
#define FOG_STEPS 8
#endif

float rs_luma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

#endif // RS_EXAMPLE_COMMON

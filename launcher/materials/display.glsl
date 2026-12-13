// What Filament's colour grading pass did (ACES, then sRGB), done in each shader instead: that pass
// meant drawing the scene to memory and reading it all back, on a unit whose memory is slow.
const float BRIGHTNESS = 1.0;

vec3 display(vec3 color) {
    // Stephen Hill's fit of the ACES curve
    vec3 v = mat3(0.59719, 0.07600, 0.02840,
                  0.35458, 0.90834, 0.13383,
                  0.04823, 0.01566, 0.83777) * (color * BRIGHTNESS);
    highp vec3 h = v;
    vec3 fitted = (h * (h + 0.0245786) - 0.000090537) / (h * (0.983729 * h + 0.4329510) + 0.238081);
    vec3 c = clamp(mat3( 1.60475, -0.10208, -0.00327,
                        -0.53108,  1.10813, -0.07276,
                        -0.07367, -0.00605,  1.07602) * fitted, 0.0, 1.0);
    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}

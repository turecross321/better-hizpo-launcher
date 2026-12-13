// The car's lighting, shared by the car_*.mat files. Filament's own "lit" shading is far more than
// this one scene needs and was what kept the head unit under 60 fps. It does the same three things:
// soft light from all round, one reflection of the studio and one sun. The numbers are those of
// CarStageView's exposure and the lights it used to have; display.glsl grades the result.

const vec3 TO_SUN = vec3(0.3704, 0.7407, 0.5606);
const vec3 SUN = vec3(0.622, 0.616, 0.603);   // 75000 lux * exposure / pi
const float STUDIO = 0.833;                    // 32000 * exposure

vec3 shade(vec4 base, float roughness, float metallic, highp vec3 normal, vec3 ambient) {
    vec3 n = normalize(normal);
    vec3 v = getWorldViewVector();
    // A highlight narrower than a pixel sparkles: widen it as far as the surface turns within one
    highp vec3 across_x = dFdx(n), across_y = dFdy(n);
    float turn = min(0.5 * (dot(across_x, across_x) + dot(across_y, across_y)), 0.18);
    float r = clamp(roughness, 0.089, 1.0);
    r = sqrt(sqrt(min(r * r * r * r + turn, 1.0)));
    float NoV = clamp(dot(n, v), 0.001, 1.0);
    float NoL = clamp(dot(n, TO_SUN), 0.0, 1.0);

    vec3 diffuse = base.rgb * (1.0 - metallic);
    vec3 f0 = mix(vec3(0.04), base.rgb, metallic);

    // Reflection of the studio, with Karis' fit for how much comes back at this angle
    float lod = materialParams.envMaxLod * r * (2.0 - r);
    vec3 studio = textureLod(materialParams_env, reflect(-v, n), lod).rgb;
    vec4 k = r * vec4(-1.0, -0.0275, -0.572, 0.022) + vec4(1.0, 0.0425, 1.04, -0.04);
    float a004 = min(k.x * k.x, exp2(-9.28 * NoV)) * k.x + k.y;
    vec2 ab = vec2(-1.04, 1.04) * a004 + k.zw;

    // Sun highlight (GGX, with the visibility and Fresnel terms folded together)
    // In full precision, and 1 - NoH^2 taken from a cross product: half precision speckles glass
    highp vec3 nh = normalize(normal);
    highp vec3 h = normalize(TO_SUN + v);
    highp float NoH = clamp(dot(nh, h), 0.0, 1.0);
    highp vec3 across = cross(nh, h);
    highp float a2 = r * r * r * r;
    highp float d = dot(across, across) + NoH * NoH * a2;
    float LoH = clamp(dot(TO_SUN, h), 0.0, 1.0);
    highp float glint = a2 / (d * d * max(0.1, LoH * LoH) * (r * r * 4.0 + 2.0));

    // Light that bounces twice within a rough surface, which keeps metal bright
    vec3 back = (f0 * ab.x + ab.y) * (1.0 + f0 * (1.0 / max(ab.x + ab.y, 0.1) - 1.0));

    // How brightly the studio is lit, brighter by day (CarStageView); lamps give their own light
    return (diffuse * ambient * STUDIO
            + studio * back * STUDIO
            + (diffuse + f0 * min(glint, 64.0)) * SUN * NoL) * getMaterialGlobal0().x
         + materialParams.emissiveFactor;
}

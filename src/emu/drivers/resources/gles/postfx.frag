#version 300 es

// Final screen pass: light dehaze, local contrast ("clarity"), a gentle S-curve,
// saturation and a halo-free sharpen. Runs once per output pixel.

precision highp float;

uniform sampler2D u_tex;
uniform vec4 u_color;

uniform vec2 u_step;    // one output pixel in texture coordinates
uniform vec4 u_grade;   // x: contrast, y: saturation, z: dehaze
uniform vec2 u_detail;  // x: clarity, y: sharpen

in vec2 r_texcoord;
out vec4 o_color;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

vec3 fetch(vec2 offset) {
    return texture(u_tex, r_texcoord + offset * u_step).rgb;
}

void main() {
    vec4 base = texture(u_tex, r_texcoord);
    vec3 c = base.rgb;

    // Sharpen: compare against the cross neighbours, then clamp to their range so
    // edges get crisper without bright or dark halos.
    vec3 n = fetch(vec2(0.0, -1.0));
    vec3 s = fetch(vec2(0.0, 1.0));
    vec3 e = fetch(vec2(1.0, 0.0));
    vec3 w = fetch(vec2(-1.0, 0.0));
    vec3 mn = min(c, min(min(n, s), min(e, w)));
    vec3 mx = max(c, max(max(n, s), max(e, w)));
    vec3 cross_avg = (n + s + e + w) * 0.25;
    c = clamp(c + (c - cross_avg) * (u_detail.y * 1.5), mn, mx);

    // Clarity: boost the difference from a wider local average. Weighted towards
    // the mid tones so skies and blacks do not get crunchy.
    vec3 wide = (fetch(vec2(-5.0, -5.0)) + fetch(vec2(5.0, -5.0)) + fetch(vec2(-5.0, 5.0)) + fetch(vec2(5.0, 5.0))
        + fetch(vec2(-7.0, 0.0)) + fetch(vec2(7.0, 0.0)) + fetch(vec2(0.0, -7.0)) + fetch(vec2(0.0, 7.0))) * 0.125;
    float l = dot(c, LUMA);
    float mid = 1.0 - abs(l * 2.0 - 1.0);
    c += (c - wide) * u_detail.x * mid;

    // Dehaze: pull down the grey veil (dark channel) and restore the range.
    float veil = min(min(c.r, c.g), c.b);
    float haze = u_grade.z * smoothstep(0.15, 0.85, veil) * 0.25;
    c = (c - haze) / max(1.0 - haze, 0.5);

    // Contrast around mid grey with a soft S-curve so highlights roll off.
    c = clamp(c, 0.0, 1.0);
    vec3 curved = c * c * (3.0 - 2.0 * c);
    c = mix(c, curved, clamp(u_grade.x - 1.0, 0.0, 1.0) * 1.6);
    c = (c - 0.5) * (1.0 + max(u_grade.x - 1.0, 0.0) * 0.35) + 0.5;

    // Saturation, eased off for colours that are already strong (vibrance-like).
    l = dot(c, LUMA);
    float sat_now = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
    float amount = (u_grade.y - 1.0) * (1.0 - sat_now);
    c = mix(vec3(l), c, 1.0 + amount);

    o_color = vec4(clamp(c, 0.0, 1.0), base.a) * (u_color / 255.0);
}

package sh.hnet.camera.processing

/**
 * The development's compute programs (GLSL ES 3.1). Each follows one step of the computer prototype (`develop.py`) and the OpenCV call it makes, border
 * handling included (OpenCV's default: mirrored without repeating the edge), so the two pictures can be compared pixel by pixel. Images are written
 * through image units (`r32f`, `rgba16f`, `rgba32f`, `rgba8` – the formats ES 3.1 can store) and read through samplers with `texelFetch`.
 */
internal object Shaders {
    private const val HEAD = """#version 310 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
precision highp usampler2DArray;
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
int mirror(int i, int n) {
    if (n == 1) return 0;
    if (i < 0) i = -i;
    if (i >= n) i = 2 * (n - 1) - i;
    return clamp(i, 0, n - 1);
}
float srgb(float x) {
    x = clamp(x, 0.0, 1.0);
    return x <= 0.0031308 ? 12.92 * x : 1.055 * pow(x, 1.0 / 2.4) - 0.055;
}
float linearFromSrgb(float e) {
    return e <= 0.04045 ? e / 12.92 : pow((e + 0.055) / 1.055, 2.4);
}
"""

    private const val GRID = "layout(local_size_x = 8, local_size_y = 8) in;\n"

    /**
     * How saturated a color is, from each channel's ratio to the luma: (1 − smallest / largest)², 0 for gray, 1 for a primary (the prototype's
     * `develop.saturated_share`).
     */
    /** A small map ([fade], [fadeSize]) stretched over a picture of [size] as OpenCV's linear resize: the fade toward the phone photo's frame edge. */
    private const val FADE_AT = """
float fadeAt(highp sampler2D fade, ivec2 fadeSize, ivec2 size, ivec2 p) {
    vec2 at = (vec2(p) + 0.5) * vec2(fadeSize) / vec2(size) - 0.5;
    vec2 base = floor(at);
    vec2 f = at - base;
    ivec2 i0 = ivec2(base);
    ivec2 a = clamp(i0, ivec2(0), fadeSize - 1);
    ivec2 b = clamp(i0 + 1, ivec2(0), fadeSize - 1);
    if (at.x < 0.0) f.x = 0.0;
    if (at.y < 0.0) f.y = 0.0;
    if (i0.x >= fadeSize.x - 1) f.x = 0.0;
    if (i0.y >= fadeSize.y - 1) f.y = 0.0;
    float top = mix(texelFetch(fade, ivec2(a.x, a.y), 0).r, texelFetch(fade, ivec2(b.x, a.y), 0).r, f.x);
    float bottom = mix(texelFetch(fade, ivec2(a.x, b.y), 0).r, texelFetch(fade, ivec2(b.x, b.y), 0).r, f.x);
    return mix(top, bottom, f.y);
}
"""

    private const val SATURATION = """
float saturatedShare(vec3 q) {
    float s = 1.0 - min(q.r, min(q.g, q.b)) / max(max(q.r, max(q.g, q.b)), 1e-6);
    return s * s;
}
"""

    /** Copies a band of a texture's rows ([rows] from [firstRow]) into a storage buffer (for reading back). */
    const val READ_BACK = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(std430, binding = 0) writeonly buffer Out { vec4 v[]; } outs;
uniform int firstRow;
uniform int rows;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    ivec2 s = textureSize(src, 0);
    if (p.x >= s.x || p.y >= rows || p.y + firstRow >= s.y) return;
    outs.v[p.y * s.x + p.x] = texelFetch(src, ivec2(p.x, p.y + firstRow), 0);
}
"""

    /**
     * A frame's raw samples (one layer of the frames' array) to the normalized mosaic: black taken off, 0..1 by the white level (the prototype's
     * `dng.read`).
     */
    const val NORMALIZE = HEAD + GRID + """
layout(binding = 0) uniform usampler2DArray raws;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform int layer;
uniform vec4 black;
uniform float range;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    int position = (p.y & 1) * 2 + (p.x & 1);
    imageStore(dst, p, vec4((float(texelFetch(raws, ivec3(p, layer), 0).r) - black[position]) / range));
}
"""

    /**
     * The normalized mosaic sampled as the scene statistics read it: every fourth cell of each 2 × 2 position's plane (the prototype's
     * `mosaic[dy::2, dx::2][::4, ::4]`), the four positions in the four channels.
     */
    const val SUBSAMPLE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D mosaic;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 outSize;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    ivec2 q = p * 8;
    imageStore(dst, p, vec4(texelFetch(mosaic, q, 0).r, texelFetch(mosaic, q + ivec2(1, 0), 0).r, texelFetch(mosaic, q + ivec2(0, 1), 0).r,
        texelFetch(mosaic, q + ivec2(1, 1), 0).r));
}
"""

    /** [PREPARE]'s and [WRONSKI_PREPARE]'s balance, lens shading and saturation levels. */
    private const val PREPARE_UNIFORMS = """
layout(binding = 1) uniform sampler2D shading;
uniform ivec4 cfa;
uniform vec3 balance;
uniform int hasShading;
uniform ivec2 mapSize;
uniform ivec2 size;
const float SAT_FROM = 0.85;
const float SAT_FULL = 0.98;
"""

    /** The lens shading gain of pixel [p] at 2 × 2 position [position]: bilinear on its grid, which spans the frame as the DNG GainMap. */
    private const val SHADING_GAIN = """
float gainAt(int position, ivec2 p) {
    int dy = p.y & 1;
    int dx = p.x & 1;
    float gv = clamp(float(p.y - dy) / float(size.y - dy) * float(mapSize.y - 1), 0.0, float(mapSize.y - 1));
    float gu = clamp(float(p.x - dx) / float(size.x - dx) * float(mapSize.x - 1), 0.0, float(mapSize.x - 1));
    int v0 = int(floor(gv));
    int u0 = int(floor(gu));
    int v1 = min(v0 + 1, mapSize.y - 1);
    int u1 = min(u0 + 1, mapSize.x - 1);
    float fv = gv - float(v0);
    float fu = gu - float(u0);
    float a = mix(texelFetch(shading, ivec2(u0, v0), 0)[position], texelFetch(shading, ivec2(u1, v0), 0)[position], fu);
    float b = mix(texelFetch(shading, ivec2(u0, v1), 0)[position], texelFetch(shading, ivec2(u1, v1), 0)[position], fu);
    return mix(a, b, fv);
}
"""

    /**
     * The normalized mosaic to the white-balanced one: the lens shading gain of the sample's 2 × 2 position (bilinear on its grid, as the DNG
     * GainMap), each color by its balance. Clipped to white only where the sensor saturates: near a saturated sample (the 3 × 3 neighborhood's
     * largest raw level from `SAT_FROM` to `SAT_FULL`, smoothly) the ceiling goes from the sample's own saturation level (shading gain times its
     * balance – no cut) to the level where the first channel saturates (shading gain times the smallest balance), so blown highlights stay white. A
     * fixed 1 cut bright places away from the center (shading gains up to 4) and warm ones (balances up to 2.6) far below saturation into
     * flat-topped patches: a lamp's reflection on a wall came out as a sharp oval.
     */
    const val PREPARE = HEAD + GRID + PREPARE_UNIFORMS + SHADING_GAIN + """
layout(binding = 0) uniform sampler2D normalized;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    int position = (p.y & 1) * 2 + (p.x & 1);
    float gain = hasShading != 0 ? gainAt(position, p) : 1.0;
    float own = balance[cfa[position]];
    float v = texelFetch(normalized, p, 0).r * gain * own;
    float near = 0.0;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            near = max(near, texelFetch(normalized, clamp(p + ivec2(dx, dy), ivec2(0), size - 1), 0).r);
        }
    }
    float white = smoothstep(SAT_FROM, SAT_FULL, near);
    imageStore(dst, p, vec4(min(v, gain * mix(own, min(balance.r, min(balance.g, balance.b)), white))));
}
"""

    /**
     * RCD demosaicing (Ratio Corrected Demosaicing, Luis Sanz Rodríguez; RawTherapee's rtengine/rcd_demosaic.cc, GPL-3.0, by Luis Sanz Rodríguez and
     * Ingo Weyrich), in five passes over the balanced mosaic as the computer prototype's `rcd.py` (D40 A, 28 Nov 2026: Malvar's linear interpolation
     * left zigzags on window frames and colored dots at bright lights). This one: each pixel's vertical, horizontal and two diagonal high-pass energies
     * (squared) and the low-pass filter. Mirrored borders. Not clipped at 1 as in RawTherapee, whose data is normalized to the white level: the
     * balanced mosaic goes up to its own clipping level (above), and the steps are ratios and differences, the same at any scale.
     */
    const val RCD_STATS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D mosaic;
layout(rgba32f, binding = 0) writeonly uniform highp image2D stats;
layout(r32f, binding = 1) writeonly uniform highp image2D lowPass;
uniform ivec2 size;
float at(ivec2 p, int dy, int dx) {
    return max(texelFetch(mosaic, ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y)), 0).r, 0.0);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float c = at(p, 0, 0);
    float v = (at(p, -3, 0) - at(p, -1, 0) - at(p, 1, 0) + at(p, 3, 0)) - 3.0 * (at(p, -2, 0) + at(p, 2, 0)) + 6.0 * c;
    float h = (at(p, 0, -3) - at(p, 0, -1) - at(p, 0, 1) + at(p, 0, 3)) - 3.0 * (at(p, 0, -2) + at(p, 0, 2)) + 6.0 * c;
    float pp = (at(p, -3, -3) - at(p, -1, -1) - at(p, 1, 1) + at(p, 3, 3)) - 3.0 * (at(p, -2, -2) + at(p, 2, 2)) + 6.0 * c;
    float q = (at(p, -3, 3) - at(p, -1, 1) - at(p, 1, -1) + at(p, 3, -3)) - 3.0 * (at(p, -2, 2) + at(p, 2, -2)) + 6.0 * c;
    imageStore(stats, p, vec4(v * v, h * h, pp * pp, q * q));
    float lpf = c + 0.5 * (at(p, -1, 0) + at(p, 1, 0) + at(p, 0, -1) + at(p, 0, 1)) + 0.25 * (at(p, -1, -1) + at(p, -1, 1) + at(p, 1, -1) + at(p, 1, 1));
    imageStore(lowPass, p, vec4(lpf));
}
"""

    /** RCD: the vertical-horizontal (V / (V + H), three pixels along) and the two diagonals' (P / (P + Q)) local discrimination, each its own image. */
    const val RCD_DIRECTIONS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D stats;
layout(r32f, binding = 0) writeonly uniform highp image2D verticalHorizontal;
layout(r32f, binding = 1) writeonly uniform highp image2D diagonal;
uniform ivec2 size;
vec4 at(ivec2 p, int dy, int dx) {
    return texelFetch(stats, ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y)), 0);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    const float EPSSQ = 1e-10;
    float vStat = max(EPSSQ, at(p, -1, 0).x + at(p, 0, 0).x + at(p, 1, 0).x);
    float hStat = max(EPSSQ, at(p, 0, -1).y + at(p, 0, 0).y + at(p, 0, 1).y);
    float pStat = max(EPSSQ, at(p, -1, -1).z + at(p, 0, 0).z + at(p, 1, 1).z);
    float qStat = max(EPSSQ, at(p, -1, 1).w + at(p, 0, 0).w + at(p, 1, -1).w);
    imageStore(verticalHorizontal, p, vec4(vStat / (vStat + hStat)));
    imageStore(diagonal, p, vec4(pStat / (pStat + qStat)));
}
"""

    /** RCD step 3: green at the red and blue pixels, the vertical and horizontal ratio-corrected estimates weighed by the refined discrimination. */
    const val RCD_GREEN = HEAD + GRID + """
layout(binding = 0) uniform sampler2D mosaic;
layout(binding = 1) uniform sampler2D lowPass;
layout(binding = 2) uniform sampler2D verticalHorizontal;
layout(r32f, binding = 0) writeonly uniform highp image2D green;
uniform ivec4 cfa;
uniform ivec2 size;
float c_(ivec2 p, int dy, int dx) {
    return max(texelFetch(mosaic, ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y)), 0).r, 0.0);
}
float l_(ivec2 p, int dy, int dx) {
    return texelFetch(lowPass, ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y)), 0).r;
}
float vh(ivec2 p, int dy, int dx) {
    return texelFetch(verticalHorizontal, ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y)), 0).r;
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    const float EPS = 1e-5;
    float c = c_(p, 0, 0);
    if (cfa[(p.y & 1) * 2 + (p.x & 1)] == 1) {
        imageStore(green, p, vec4(c));
        return;
    }
    float nGrad = EPS + (abs(c_(p, -1, 0) - c_(p, 1, 0)) + abs(c - c_(p, -2, 0))) + (abs(c_(p, -1, 0) - c_(p, -3, 0)) + abs(c_(p, -2, 0) - c_(p, -4, 0)));
    float sGrad = EPS + (abs(c_(p, -1, 0) - c_(p, 1, 0)) + abs(c - c_(p, 2, 0))) + (abs(c_(p, 1, 0) - c_(p, 3, 0)) + abs(c_(p, 2, 0) - c_(p, 4, 0)));
    float wGrad = EPS + (abs(c_(p, 0, -1) - c_(p, 0, 1)) + abs(c - c_(p, 0, -2))) + (abs(c_(p, 0, -1) - c_(p, 0, -3)) + abs(c_(p, 0, -2) - c_(p, 0, -4)));
    float eGrad = EPS + (abs(c_(p, 0, -1) - c_(p, 0, 1)) + abs(c - c_(p, 0, 2))) + (abs(c_(p, 0, 1) - c_(p, 0, 3)) + abs(c_(p, 0, 2) - c_(p, 0, 4)));
    float lpf = l_(p, 0, 0);
    float nEst = c_(p, -1, 0) * (lpf + lpf) / (EPS + lpf + l_(p, -2, 0));
    float sEst = c_(p, 1, 0) * (lpf + lpf) / (EPS + lpf + l_(p, 2, 0));
    float wEst = c_(p, 0, -1) * (lpf + lpf) / (EPS + lpf + l_(p, 0, -2));
    float eEst = c_(p, 0, 1) * (lpf + lpf) / (EPS + lpf + l_(p, 0, 2));
    float vEst = (sGrad * nEst + nGrad * sEst) / (nGrad + sGrad);
    float hEst = (wGrad * eEst + eGrad * wEst) / (eGrad + wGrad);
    float central = vh(p, 0, 0);
    float neighbourhood = 0.25 * ((vh(p, -1, -1) + vh(p, -1, 1)) + (vh(p, 1, -1) + vh(p, 1, 1)));
    float disc = abs(0.5 - central) < abs(0.5 - neighbourhood) ? neighbourhood : central;
    imageStore(green, p, vec4(disc * hEst + (1.0 - disc) * vEst));
}
"""

    /** RCD step 4.2: red at the blue pixels and blue at the red ones, along the diagonals; the red and blue planes as known so far (0 at the green pixels). */
    const val RCD_RED_BLUE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D mosaic;
layout(binding = 1) uniform sampler2D green;
layout(binding = 2) uniform sampler2D diagonal;
layout(r32f, binding = 0) writeonly uniform highp image2D red;
layout(r32f, binding = 1) writeonly uniform highp image2D blue;
uniform ivec4 cfa;
uniform ivec2 size;
ivec2 q_(ivec2 p, int dy, int dx) {
    return ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y));
}
float c_(ivec2 p, int dy, int dx) {
    return max(texelFetch(mosaic, q_(p, dy, dx), 0).r, 0.0);
}
float g_(ivec2 p, int dy, int dx) {
    return texelFetch(green, q_(p, dy, dx), 0).r;
}
float pq(ivec2 p, int dy, int dx) {
    return texelFetch(diagonal, q_(p, dy, dx), 0).r;
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    const float EPS = 1e-5;
    int here = cfa[(p.y & 1) * 2 + (p.x & 1)];
    float c = c_(p, 0, 0);
    if (here == 1) {
        imageStore(red, p, vec4(0.0));
        imageStore(blue, p, vec4(0.0));
        return;
    }
    // The other of red and blue sits on this pixel's diagonals
    float g = g_(p, 0, 0);
    float central = pq(p, 0, 0);
    float neighbourhood = 0.25 * (pq(p, -1, -1) + pq(p, -1, 1) + pq(p, 1, -1) + pq(p, 1, 1));
    float disc = abs(0.5 - central) < abs(0.5 - neighbourhood) ? neighbourhood : central;
    float nwGrad = EPS + abs(c_(p, -1, -1) - c_(p, 1, 1)) + abs(c_(p, -1, -1) - c_(p, -3, -3)) + abs(g - g_(p, -2, -2));
    float neGrad = EPS + abs(c_(p, -1, 1) - c_(p, 1, -1)) + abs(c_(p, -1, 1) - c_(p, -3, 3)) + abs(g - g_(p, -2, 2));
    float swGrad = EPS + abs(c_(p, -1, 1) - c_(p, 1, -1)) + abs(c_(p, 1, -1) - c_(p, 3, -3)) + abs(g - g_(p, 2, -2));
    float seGrad = EPS + abs(c_(p, -1, -1) - c_(p, 1, 1)) + abs(c_(p, 1, 1) - c_(p, 3, 3)) + abs(g - g_(p, 2, 2));
    float nwEst = c_(p, -1, -1) - g_(p, -1, -1);
    float neEst = c_(p, -1, 1) - g_(p, -1, 1);
    float swEst = c_(p, 1, -1) - g_(p, 1, -1);
    float seEst = c_(p, 1, 1) - g_(p, 1, 1);
    float pEst = (nwGrad * seEst + seGrad * nwEst) / (nwGrad + seGrad);
    float qEst = (neGrad * swEst + swGrad * neEst) / (neGrad + swGrad);
    float other = g + disc * qEst + (1.0 - disc) * pEst;
    imageStore(red, p, vec4(here == 0 ? c : other));
    imageStore(blue, p, vec4(here == 0 ? other : c));
}
"""

    /**
     * RCD step 4.3: red and blue at the green pixels, vertically and horizontally from the red-blue plane, weighed by the refined discrimination; then
     * the camera-to-sRGB [matrix] (linear, negatives to 0) as the half-float picture the development goes on with.
     */
    const val RCD_FINISH = HEAD + GRID + """
layout(binding = 1) uniform sampler2D green;
layout(binding = 2) uniform sampler2D red;
layout(binding = 3) uniform sampler2D blue;
layout(binding = 4) uniform sampler2D verticalHorizontal;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec4 cfa;
uniform mat3 matrix;
uniform ivec2 size;
ivec2 q_(ivec2 p, int dy, int dx) {
    return ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y));
}
float g_(ivec2 p, int dy, int dx) {
    return texelFetch(green, q_(p, dy, dx), 0).r;
}
vec2 rb(ivec2 p, int dy, int dx) {
    ivec2 q = q_(p, dy, dx);
    return vec2(texelFetch(red, q, 0).r, texelFetch(blue, q, 0).r);
}
float vh(ivec2 p, int dy, int dx) {
    return texelFetch(verticalHorizontal, q_(p, dy, dx), 0).r;
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    const float EPS = 1e-5;
    float g = g_(p, 0, 0);
    vec2 red_blue = rb(p, 0, 0);
    if (cfa[(p.y & 1) * 2 + (p.x & 1)] == 1) {
        float central = vh(p, 0, 0);
        float neighbourhood = 0.25 * ((vh(p, -1, -1) + vh(p, -1, 1)) + (vh(p, 1, -1) + vh(p, 1, 1)));
        float disc = abs(0.5 - central) < abs(0.5 - neighbourhood) ? neighbourhood : central;
        float n1 = EPS + abs(g - g_(p, -2, 0));
        float s1 = EPS + abs(g - g_(p, 2, 0));
        float w1 = EPS + abs(g - g_(p, 0, -2));
        float e1 = EPS + abs(g - g_(p, 0, 2));
        vec2 n = rb(p, -1, 0), s = rb(p, 1, 0), w = rb(p, 0, -1), e = rb(p, 0, 1);
        vec2 n3 = rb(p, -3, 0), s3 = rb(p, 3, 0), w3 = rb(p, 0, -3), e3 = rb(p, 0, 3);
        vec2 snAbs = abs(n - s);
        vec2 ewAbs = abs(w - e);
        vec2 nGrad = n1 + snAbs + abs(n - n3);
        vec2 sGrad = s1 + snAbs + abs(s - s3);
        vec2 wGrad = w1 + ewAbs + abs(w - w3);
        vec2 eGrad = e1 + ewAbs + abs(e - e3);
        vec2 nEst = n - g_(p, -1, 0);
        vec2 sEst = s - g_(p, 1, 0);
        vec2 wEst = w - g_(p, 0, -1);
        vec2 eEst = e - g_(p, 0, 1);
        vec2 vEst = (nGrad * sEst + sGrad * nEst) / (nGrad + sGrad);
        vec2 hEst = (eGrad * wEst + wGrad * eEst) / (eGrad + wGrad);
        red_blue = g + disc * hEst + (1.0 - disc) * vEst;
    }
    vec3 rgb = max(vec3(red_blue.x, g, red_blue.y), vec3(0.0));
    imageStore(dst, p, vec4(max(matrix * rgb, vec3(0.0)), 0.0));
}
"""

    /**
     * The lens distortion corrected (DNG WarpRectilinear, bicubic as OpenCV's remap: a = −0.75, exact positions, mirrored borders) and
     * the default crop cut, in one pass: each output pixel reads where the warp says in the full frame.
     */
    const val WARP = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 outSize;
uniform ivec2 origin;
uniform int hasWarp;
uniform vec4 radial;
uniform vec2 tangential;
uniform vec2 center;
uniform float corner;
vec4 weights(float t) {
    const float A = -0.75;
    float w0 = ((A * (t + 1.0) - 5.0 * A) * (t + 1.0) + 8.0 * A) * (t + 1.0) - 4.0 * A;
    float w1 = ((A + 2.0) * t - (A + 3.0)) * t * t + 1.0;
    float w2 = ((A + 2.0) * (1.0 - t) - (A + 3.0)) * (1.0 - t) * (1.0 - t) + 1.0;
    return vec4(w0, w1, w2, 1.0 - w0 - w1 - w2);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    ivec2 q = p + origin;
    if (hasWarp == 0) {
        imageStore(dst, p, texelFetch(src, q, 0));
        return;
    }
    float x0 = center.x * float(size.x - 1);
    float y0 = center.y * float(size.y - 1);
    float dx = (float(q.x) - x0) / corner;
    float dy = (float(q.y) - y0) / corner;
    float r2 = dx * dx + dy * dy;
    float f = radial.x + r2 * (radial.y + r2 * (radial.z + r2 * radial.w));
    float sx = x0 + corner * (dx * f + tangential.x * 2.0 * dx * dy + tangential.y * (r2 + 2.0 * dx * dx));
    float sy = y0 + corner * (dy * f + tangential.y * 2.0 * dx * dy + tangential.x * (r2 + 2.0 * dy * dy));
    int ix = int(floor(sx));
    int iy = int(floor(sy));
    vec4 wx = weights(sx - float(ix));
    vec4 wy = weights(sy - float(iy));
    vec4 sum = vec4(0.0);
    for (int j = 0; j < 4; j++) {
        int y = mirror(iy - 1 + j, size.y);
        vec4 line = vec4(0.0);
        for (int i = 0; i < 4; i++) line += wx[i] * texelFetch(src, ivec2(mirror(ix - 1 + i, size.x), y), 0);
        sum += wy[j] * line;
    }
    // The alpha (the frames averaged, scaled for the noise) within its four nearest samples: the cubic's overshoot at a step (8 frames beside 1)
    // would take a fifth of a frame and five times the noise
    float a00 = texelFetch(src, ivec2(mirror(ix, size.x), mirror(iy, size.y)), 0).a;
    float a10 = texelFetch(src, ivec2(mirror(ix + 1, size.x), mirror(iy, size.y)), 0).a;
    float a01 = texelFetch(src, ivec2(mirror(ix, size.x), mirror(iy + 1, size.y)), 0).a;
    float a11 = texelFetch(src, ivec2(mirror(ix + 1, size.x), mirror(iy + 1, size.y)), 0).a;
    sum.a = clamp(sum.a, min(min(a00, a10), min(a01, a11)), max(max(a00, a10), max(a01, a11)));
    imageStore(dst, p, sum);
}
"""

    /**
     * The mean over [factor] × [factor] blocks (OpenCV's area resize by a whole factor): of the luminance (≥ 0) of RGB, or of the first channel. OpenCV
     * weighs partly covered pixels when the size doesn't divide; the crops here (the pre-correction array less 16) divide on the phones we know.
     */
    private const val DOWN_MEAN_TEMPLATE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(FORMAT, binding = 0) writeonly uniform highp image2D dst;
uniform int factor;
uniform int luminance;
uniform ivec2 outSize;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    vec4 sum = vec4(0.0);
    for (int y = 0; y < factor; y++) for (int x = 0; x < factor; x++) {
        vec4 v = texelFetch(src, p * factor + ivec2(x, y), 0);
        sum += luminance != 0 ? vec4(max(dot(v.rgb, LUMA), 0.0)) : v;
    }
    imageStore(dst, p, sum / float(factor * factor));
}
"""

    /** [DOWN_MEAN_TEMPLATE] writing four channels, or one ([DOWN_MEAN_SINGLE], for the alignment's pyramid). */
    val DOWN_MEAN: String = DOWN_MEAN_TEMPLATE.replace("FORMAT", "rgba32f")
    val DOWN_MEAN_SINGLE: String = DOWN_MEAN_TEMPLATE.replace("FORMAT", "r32f")

    /**
     * The fusion's inputs: up to three exposures of the luminance (from the highlights' gain up, sRGB-encoded) and their weights – where each neither
     * clips nor sinks into black, the brighter ones more – normalized to sum 1.
     */
    const val FUSE_INPUT = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(rgba16f, binding = 0) writeonly uniform highp image2D images;
layout(rgba16f, binding = 1) writeonly uniform highp image2D weights;
uniform float gain;
uniform vec3 exposures;
uniform int count;
uniform float bias;
uniform float high;
uniform float soft;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float lum = max(dot(texelFetch(src, p, 0).rgb * gain, LUMA), 1e-6);
    vec4 i = vec4(0.0);
    vec4 w = vec4(0.0);
    float total = 0.0;
    for (int k = 0; k < count; k++) {
        float e = srgb(lum * exposures[k]);
        float over = max(e - high, 0.0);
        float under = max(0.1 - e, 0.0);
        float weight = pow(bias, float(k)) * exp(-over * over / (2.0 * soft * soft)) * exp(-under * under / (2.0 * 0.05 * 0.05)) + 1e-6;
        i[k] = e;
        w[k] = weight;
        total += weight;
    }
    imageStore(images, p, i);
    imageStore(weights, p, w / total);
}
"""

    /** One level of a Gaussian pyramid from the one below (OpenCV's pyrDown: 5 × 5 binomial, size halved rounding up), stored as FORMAT. */
    private const val PYR_DOWN_TEMPLATE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(FORMAT, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 srcSize;
uniform ivec2 outSize;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    const float k[5] = float[5](1.0, 4.0, 6.0, 4.0, 1.0);
    vec4 sum = vec4(0.0);
    for (int j = 0; j < 5; j++) {
        int y = mirror(p.y * 2 + j - 2, srcSize.y);
        vec4 line = vec4(0.0);
        for (int i = 0; i < 5; i++) line += k[i] * texelFetch(src, ivec2(mirror(p.x * 2 + i - 2, srcSize.x), y), 0);
        sum += k[j] * line;
    }
    imageStore(dst, p, sum / 256.0);
}
"""

    fun pyrDown(format: String) = PYR_DOWN_TEMPLATE.replace("FORMAT", format)

    /**
     * OpenCV's pyrUp at one output pixel: along each axis an even output takes (1, 6, 1) / 8 of the source around it, an odd one (½, ½); the left and top
     * mirrored, the right and bottom repeating the last sample, as OpenCV does.
     */
    private const val UP = """
void taps(int x, int n, out ivec3 at, out vec3 w) {
    if (n == 1) { at = ivec3(0); w = vec3(1.0, 0.0, 0.0); return; }
    if ((x & 1) == 0) {
        int i = x / 2;
        at = ivec3(i - 1 < 0 ? 1 : i - 1, i, min(i + 1, n - 1));
        w = vec3(1.0, 6.0, 1.0) / 8.0;
    } else {
        int i = (x - 1) / 2;
        at = ivec3(i, min(i + 1, n - 1), i);
        w = vec3(0.5, 0.5, 0.0);
    }
}
vec4 up(sampler2D s, ivec2 p, ivec2 n) {
    ivec3 ax, ay;
    vec3 wx, wy;
    taps(p.x, n.x, ax, wx);
    taps(p.y, n.y, ay, wy);
    vec4 sum = vec4(0.0);
    for (int j = 0; j < 3; j++) {
        vec4 line = vec4(0.0);
        for (int i = 0; i < 3; i++) line += wx[i] * texelFetch(s, ivec2(ax[i], ay[j]), 0);
        sum += wy[j] * line;
    }
    return sum;
}
"""

    /** One level of the fused Laplacian pyramid: the exposures' Laplacian (this level minus the next one up-sampled) weighted by their weights. */
    const val LAPLACE_BLEND = HEAD + GRID + UP + """
layout(binding = 0) uniform sampler2D images;
layout(binding = 1) uniform sampler2D coarser;
layout(binding = 2) uniform sampler2D weights;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 coarserSize;
uniform int top;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec4 i = texelFetch(images, p, 0);
    vec4 lap = top != 0 ? i : i - up(coarser, p, coarserSize);
    imageStore(dst, p, vec4(dot(lap.rgb, texelFetch(weights, p, 0).rgb)));
}
"""

    /** Collapsing the fused pyramid: this level's blend plus the next one's result up-sampled; the finest level clipped to 0..1. */
    const val COLLAPSE = HEAD + GRID + UP + """
layout(binding = 0) uniform sampler2D blend;
layout(binding = 1) uniform sampler2D coarser;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 coarserSize;
uniform int finest;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float v = texelFetch(blend, p, 0).r + up(coarser, p, coarserSize).r;
    imageStore(dst, p, vec4(finest != 0 ? clamp(v, 0.0, 1.0) : v));
}
"""

    /**
     * The global curve: black point and stretch, the S curve, the mid-tones' lift; also (v, v²) for the local contrast's guided filter when [withMoments]
     * (without the local contrast nothing reads them, and a 1 × 1 image stands in).
     */
    const val CURVE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D fused;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
layout(rgba32f, binding = 1) writeonly uniform highp image2D moments;
uniform int withMoments;
uniform float black;
uniform float blackSoft;
uniform float scale;
uniform float contrast;
uniform float midtones;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float x = texelFetch(fused, p, 0).r;
    // The black point taken off fully at black, less toward white (blackSoft 0: every level shifted)
    float lowered = blackSoft > 0.0 ? x - black * pow(clamp((1.0 - x) / max(1.0 - black, 1e-3), 0.0, 1.0), blackSoft) : x - black;
    float v = clamp(lowered * scale, 0.0, 1.0);
    v = v - contrast * sin(6.283185307179586 * v) / 6.283185307179586;
    v = v + midtones * v * (1.0 - v) * (1.0 - v);
    imageStore(dst, p, vec4(v));
    if (withMoments != 0) imageStore(moments, p, vec4(v, v * v, 0.0, 0.0));
}
"""

    /**
     * A normalized box filter along rows, mirrored borders, four channels at once, written as [format]: each invocation keeps a running sum along a
     * [SEGMENT]-pixel piece of a row (one invocation per whole row left most of the GPU idle).
     */
    fun boxRows(format: String) = BOX_ROWS_TEMPLATE.replace("FORMAT", format)

    fun boxColumns(format: String) = BOX_COLUMNS_TEMPLATE.replace("FORMAT", format)

    /** A small box filter summed directly (2·radius + 1 reads per pixel, fully parallel) along [axis] (0 rows, 1 columns). */
    fun boxDirect(format: String) = BOX_DIRECT_TEMPLATE.replace("FORMAT", format)

    /** The length of the pieces the running-sum box filters work on. */
    const val SEGMENT = 64

    private const val BOX_ROWS_TEMPLATE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(FORMAT, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform int radius;
uniform int segment;
void main() {
    int x0 = int(gl_GlobalInvocationID.x) * segment;
    int y = int(gl_GlobalInvocationID.y);
    if (x0 >= size.x || y >= size.y) return;
    vec4 sum = vec4(0.0);
    for (int k = -radius; k <= radius; k++) sum += texelFetch(src, ivec2(mirror(x0 + k, size.x), y), 0);
    float n = float(2 * radius + 1);
    int x1 = min(x0 + segment, size.x);
    for (int x = x0; x < x1; x++) {
        imageStore(dst, ivec2(x, y), sum / n);
        sum += texelFetch(src, ivec2(mirror(x + radius + 1, size.x), y), 0) - texelFetch(src, ivec2(mirror(x - radius, size.x), y), 0);
    }
}
"""

    private const val BOX_COLUMNS_TEMPLATE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(FORMAT, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform int radius;
uniform int segment;
void main() {
    int x = int(gl_GlobalInvocationID.x);
    int y0 = int(gl_GlobalInvocationID.y) * segment;
    if (x >= size.x || y0 >= size.y) return;
    vec4 sum = vec4(0.0);
    for (int k = -radius; k <= radius; k++) sum += texelFetch(src, ivec2(x, mirror(y0 + k, size.y)), 0);
    float n = float(2 * radius + 1);
    int y1 = min(y0 + segment, size.y);
    for (int y = y0; y < y1; y++) {
        imageStore(dst, ivec2(x, y), sum / n);
        sum += texelFetch(src, ivec2(x, mirror(y + radius + 1, size.y)), 0) - texelFetch(src, ivec2(x, mirror(y - radius, size.y)), 0);
    }
}
"""

    private const val BOX_DIRECT_TEMPLATE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(FORMAT, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform int radius;
uniform int axis;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec4 sum = vec4(0.0);
    for (int k = -radius; k <= radius; k++) {
        ivec2 q = axis == 0 ? ivec2(mirror(p.x + k, size.x), p.y) : ivec2(p.x, mirror(p.y + k, size.y));
        sum += texelFetch(src, q, 0);
    }
    imageStore(dst, p, sum / float(2 * radius + 1));
}
"""

    /**
     * A separable Gaussian blur along rows, up to 33 taps, mirrored borders, four channels, written as [format]: a work group of 4 rows × 64 pixels reads
     * its rows' piece with the kernel's margin into shared memory once (a tap per read from the texture was the slow part), then sums from there.
     */
    fun gaussRows(format: String) = GAUSS_ROWS_TEMPLATE.replace("FORMAT", format)

    /** The same along columns (work groups of 64 rows × 4 columns). */
    fun gaussColumns(format: String) = GAUSS_COLUMNS_TEMPLATE.replace("FORMAT", format)

    private const val GAUSS_ROWS_TEMPLATE = HEAD + """
layout(local_size_x = 64, local_size_y = 4) in;
layout(binding = 0) uniform sampler2D src;
layout(FORMAT, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform int taps;
uniform float kernel[33];
shared vec4 line[4][96];
void main() {
    int lx = int(gl_LocalInvocationID.x);
    int ly = int(gl_LocalInvocationID.y);
    int x0 = int(gl_WorkGroupID.x) * 64;
    int y = int(gl_WorkGroupID.y) * 4 + ly;
    int r = taps / 2;
    int yy = min(y, size.y - 1);
    for (int k = lx; k < 64 + 2 * r; k += 64) line[ly][k] = texelFetch(src, ivec2(mirror(x0 - r + k, size.x), yy), 0);
    memoryBarrierShared();
    barrier();
    int x = x0 + lx;
    if (x < size.x && y < size.y) {
        vec4 sum = vec4(0.0);
        for (int k = 0; k < taps; k++) sum += kernel[k] * line[ly][lx + k];
        imageStore(dst, ivec2(x, y), sum);
    }
}
"""

    private const val GAUSS_COLUMNS_TEMPLATE = HEAD + """
layout(local_size_x = 4, local_size_y = 64) in;
layout(binding = 0) uniform sampler2D src;
layout(FORMAT, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform int taps;
uniform float kernel[33];
shared vec4 column[96][4];
void main() {
    int lx = int(gl_LocalInvocationID.x);
    int ly = int(gl_LocalInvocationID.y);
    int x = int(gl_WorkGroupID.x) * 4 + lx;
    int y0 = int(gl_WorkGroupID.y) * 64;
    int r = taps / 2;
    int xx = min(x, size.x - 1);
    for (int k = ly; k < 64 + 2 * r; k += 64) column[k][lx] = texelFetch(src, ivec2(xx, mirror(y0 - r + k, size.y)), 0);
    memoryBarrierShared();
    barrier();
    int y = y0 + ly;
    if (x < size.x && y < size.y) {
        vec4 sum = vec4(0.0);
        for (int k = 0; k < taps; k++) sum += kernel[k] * column[ly + k][lx];
        imageStore(dst, ivec2(x, y), sum);
    }
}
"""

    /** The guided filter's coefficients from the box means of (I, I²) (the image its own guide): a = var / (var + eps), b = mean − a·mean. */
    const val GUIDED_SELF = HEAD + GRID + """
layout(binding = 0) uniform sampler2D moments;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform float eps;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec4 m = texelFetch(moments, p, 0);
    float variance = m.y - m.x * m.x;
    float a = variance / (variance + eps);
    imageStore(dst, p, vec4(a, m.x - a * m.x, 0.0, 0.0));
}
"""

    /**
     * D45 A: the log luminance (log2, held at [floorLevel]) of our linear picture at the highlights' gain.
     */
    const val PHONE_LOG = HEAD + GRID + """
layout(binding = 0) uniform sampler2D rgb;
layout(r32f, binding = 0) writeonly uniform highp image2D logs;
uniform float gain;
uniform float floorLevel;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    imageStore(logs, p, vec4(log2(max(dot(texelFetch(rgb, p, 0).rgb * gain, LUMA), floorLevel))));
}
"""

    /**
     * D53: a guided filter's coefficients (a, b) from the box means of the guide, the filtered picture, their product and the guide's square: a · guide + b
     * follows the guide's edges over √eps and is the window's mean where the guide is flat (the curve's base by the median, the lift by the log luminance).
     */
    const val PHONE_CROSS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D guideMeans;
layout(binding = 1) uniform sampler2D pictureMeans;
layout(binding = 2) uniform sampler2D crossMeans;
layout(binding = 3) uniform sampler2D squareMeans;
layout(r32f, binding = 0) writeonly uniform highp image2D slope;
layout(r32f, binding = 1) writeonly uniform highp image2D offset;
uniform float eps;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float g = texelFetch(guideMeans, p, 0).r;
    float m = texelFetch(pictureMeans, p, 0).r;
    float a = (texelFetch(crossMeans, p, 0).r - g * m) / (texelFetch(squareMeans, p, 0).r - g * g + eps);
    imageStore(slope, p, vec4(a));
    imageStore(offset, p, vec4(m - a * g));
}
"""

    /**
     * D53 (3 Dec 2026): one pass of the tone curve's guide – the median of 15 values (TAPS) of the log luminance along one axis ([axis] 0 across,
     * 1 down; the picture's edge held, as SciPy's `median_filter(mode="nearest")`); `Developer.median` runs it along x, then y, the second pass with
     * [keepBright]: the larger of the median and the log luminance's own 3 × 3 mean ([own]). Thin dark structures (branches on a sky, the dark between a
     * screen's letters) take their surroundings' value, thin bright ones (a window's frame on a dark wall, the white between a plate's digits – the
     * owner, 3 Dec 2026) keep their own; large edges stay. The base follows its edges ([PHONE_PRODUCTS], [PHONE_CROSS]).
     */
    const val PHONE_MEDIAN = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(binding = 1) uniform sampler2D own;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform int axis;
uniform int keepBright;
uniform ivec2 size;
const int TAPS = 15;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    ivec2 dir = axis == 0 ? ivec2(1, 0) : ivec2(0, 1);
    float v[TAPS];
    for (int k = 0; k < TAPS; k++) v[k] = texelFetch(src, clamp(p + dir * (k - TAPS / 2), ivec2(0), size - 1), 0).r;
    // Selection of the smallest up to the middle place, with fixed bounds (unrolled, kept in registers on Mali): the middle value is the median
    for (int i = 0; i <= TAPS / 2; i++) {
        for (int j = i + 1; j < TAPS; j++) {
            float a = v[i];
            float b = v[j];
            v[i] = min(a, b);
            v[j] = max(a, b);
        }
    }
    float median = v[TAPS / 2];
    if (keepBright != 0) {
        // Thin bright structures keep their own value (its 3 × 3 mean, against noise): only thin dark ones take their surroundings'
        float mean = 0.0;
        for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) mean += texelFetch(own, clamp(p + ivec2(x, y), ivec2(0), size - 1), 0).r;
        median = max(median, mean / 9.0);
    }
    imageStore(dst, p, vec4(median));
}
"""

    /**
     * D53: the larger of two pictures – the curve's base filters the log luminance held at least at its median guide: thin dark structures (letters,
     * branches) take their surroundings' level, thin bright ones (a window's frames on a dark wall) keep their own (6 Dec 2026).
     */
    const val PHONE_ABOVE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D a;
layout(binding = 1) uniform sampler2D b;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    imageStore(dst, p, vec4(max(texelFetch(a, p, 0).r, texelFetch(b, p, 0).r)));
}
"""

    /**
     * D53: a guided filter's products – the guide times the filtered picture, and the guide squared – for their box means: the median and the log
     * luminance for the curve's base, the log luminance and the lift for evening the lift out.
     */
    const val PHONE_PRODUCTS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D guide;
layout(binding = 1) uniform sampler2D picture;
layout(r32f, binding = 0) writeonly uniform highp image2D products;
layout(r32f, binding = 1) writeonly uniform highp image2D squares;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float g = texelFetch(guide, p, 0).r;
    imageStore(products, p, vec4(g * texelFetch(picture, p, 0).r));
    imageStore(squares, p, vec4(g * g));
}
"""

    /**
     * D53: each [factor]² block's spread (standard deviation) of the log2 luminance at the highlights' [gain], held at the floor – how flat our picture is
     * there, which weighs the tone curve's pairs (the prototype's `curve.flatness`), read straight from the picture.
     */
    const val FLATNESS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D rgb;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform float gain;
uniform float floorLevel;
uniform int factor;
uniform ivec2 outSize;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    float sum = 0.0;
    float squaresSum = 0.0;
    for (int y = 0; y < factor; y++) for (int x = 0; x < factor; x++) {
        float l = log2(max(dot(texelFetch(rgb, p * factor + ivec2(x, y), 0).rgb * gain, LUMA), floorLevel));
        sum += l;
        squaresSum += l * l;
    }
    float n = float(factor * factor);
    float mean = sum / n;
    imageStore(dst, p, vec4(sqrt(max(squaresSum / n - mean * mean, 0.0))));
}
"""

    /**
     * D45 A (29 Nov 2026): the tone curve fitted to the phone's photo, in place of our own tone mapping – first its lift: the edge-aware base of our
     * log luminance at the highlights' gain (D53: guided by its [PHONE_MEDIAN] median, through the guided filter's box-averaged coefficients) through the
     * knots (log2 to log2, linear between them, the end slopes beyond), less the base itself. [PHONE_CURVE] adds the lift, evened out, to the log
     * luminance, so the finer detail stays as the scene has it – pixel by pixel the curve's flat top left a sunny view's fine contrast at half ours.
     */
    const val PHONE_LIFT = HEAD + GRID + """
layout(binding = 0) uniform sampler2D slope;
layout(binding = 1) uniform sampler2D offset;
layout(binding = 2) uniform sampler2D guide;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform float knotX[64];
uniform float knotY[64];
uniform int knots;
uniform float lowSlope;
uniform float highSlope;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float base = texelFetch(slope, p, 0).r * texelFetch(guide, p, 0).r + texelFetch(offset, p, 0).r;
    float mapped;
    if (base < knotX[0]) {
        mapped = knotY[0] + (base - knotX[0]) * lowSlope;
    } else if (base > knotX[knots - 1]) {
        mapped = knotY[knots - 1] + (base - knotX[knots - 1]) * highSlope;
    } else {
        int lo = 0;
        int hi = knots - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) / 2;
            if (knotX[mid] <= base) lo = mid; else hi = mid;
        }
        float span = knotX[hi] - knotX[lo];
        mapped = span > 0.0 ? mix(knotY[lo], knotY[hi], (base - knotX[lo]) / span) : knotY[lo];
    }
    imageStore(dst, p, vec4(mapped - base));
}
"""

    /**
     * D45 A / D53: our log luminance at the highlights' gain plus the curve's lift ([PHONE_LIFT]) evened out over places of like lightness – a guided
     * filter's coefficients (a, b) of the lift by the log luminance, so a dark letter whose core the median kept and whose edges it took away gets one
     * lift (the owner, 3 Dec 2026: a plate's "911" with lighter cores), and across a lamp's edge the lightness differs, so no halo. At most white;
     * written sRGB-encoded as [CURVE]'s value is, for [TONE_OUT].
     */
    const val PHONE_CURVE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D rgb;
layout(binding = 1) uniform sampler2D slope;
layout(binding = 2) uniform sampler2D offset;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform float gain;
uniform float floorLevel;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float lum = dot(texelFetch(rgb, p, 0).rgb * gain, LUMA);
    float l = log2(max(lum, floorLevel));
    float lift = texelFetch(slope, p, 0).r * l + texelFetch(offset, p, 0).r;
    // TONE_OUT divides by the luminance held at 1e-6, the prototype by the luminance held at the floor: below the floor (black's noise) the value
    // makes up the difference, or the curve's lift there would multiply the noise 15 times over
    imageStore(dst, p, vec4(srgb(min(exp2(l + lift), 1.0) * max(lum, 1e-6) / max(lum, floorLevel))));
}
"""

    /** The phone's look's programs, compiled with the warm-up (it develops without a photo of the phone). */
    val PHONE_PROGRAMS: List<String> get() = listOf(
        PHONE_LOG, PHONE_MEDIAN, PHONE_ABOVE, PHONE_PRODUCTS, PHONE_CROSS, FLATNESS, PHONE_LIFT, PHONE_CURVE, PHONE_APPLY, COLOR_GRID, DETAIL_LIGHTNESS, DETAIL_FINISH, pyrDown("r32f"), boxDirect("r32f"), boxRows("r32f"), boxColumns("r32f"),
        GAIN_FROM_SCENE, DOWN_MEAN_SINGLE, D58_PHONE_LIGHTNESS, D58_ENERGY, D58_SIDE_SQUARE, D58_GAIN_BLOCKS, D58_MOVED, D58_COLLAPSE, gaussRows("r32f"),
        gaussColumns("r32f"), gaussRows("rgba32f"), gaussColumns("rgba32f"),
    )

    /**
     * D45 A: the finished picture through the global color table fitted to the phone's photo (trilinear), then the light the curve left over – the grid's
     * lightness at the place and brightness (trilinear) over ours, at most [stops] either way, weighed by the fade (the small map stretched as OpenCV's
     * linear resize) – as a change of L* alone, the color's a* and b* kept.
     */
    const val PHONE_APPLY = HEAD + GRID + FADE_AT + """
layout(binding = 0) uniform sampler2D display;
layout(binding = 1) uniform sampler2D lut;
layout(binding = 2) uniform sampler2D light;
layout(binding = 3) uniform sampler2D fade;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 fadeSize;
uniform ivec3 grid;
uniform int lutSize;
uniform float stops;
vec3 table(vec3 c) {
    vec3 pos = clamp(c, 0.0, 1.0) * float(lutSize - 1);
    ivec3 i0 = ivec3(floor(pos));
    vec3 f = pos - vec3(i0);
    vec3 out3 = vec3(0.0);
    for (int d = 0; d < 8; d++) {
        ivec3 o = ivec3((d >> 2) & 1, (d >> 1) & 1, d & 1);
        ivec3 idx = min(i0 + o, ivec3(lutSize - 1));
        vec3 w3 = mix(vec3(1.0) - f, f, vec3(o));
        out3 += w3.x * w3.y * w3.z * texelFetch(lut, ivec2(idx.y * lutSize + idx.z, idx.x), 0).rgb;
    }
    return clamp(out3, 0.0, 1.0);
}
float lightness(ivec2 p, float l) {
    float y = (float(p.y) + 0.5) / float(size.y) * float(grid.x - 1);
    float x = (float(p.x) + 0.5) / float(size.x) * float(grid.y - 1);
    float z = clamp(l, 0.0, 1.0) * float(grid.z - 1);
    int y0 = int(floor(y));
    int x0 = int(floor(x));
    int z0 = int(floor(z));
    float total = 0.0;
    for (int d = 0; d < 8; d++) {
        int iy = clamp(y0 + ((d >> 2) & 1), 0, grid.x - 1);
        int ix = clamp(x0 + ((d >> 1) & 1), 0, grid.y - 1);
        int iz = clamp(z0 + (d & 1), 0, grid.z - 1);
        float w = clamp(1.0 - abs(y - float(iy)), 0.0, 1.0) * clamp(1.0 - abs(x - float(ix)), 0.0, 1.0) * clamp(1.0 - abs(z - float(iz)), 0.0, 1.0);
        vec2 gainOffset = texelFetch(light, ivec2(ix * grid.z + iz, iy), 0).xy;
        total += w * (gainOffset.x * l + gainOffset.y);
    }
    return clamp(total, 0.0, 1.0);
}
// CIELAB's f and its inverse (OpenCV's float Lab: D65, the sRGB primaries)
float labF(float t) { return t > 0.008856 ? pow(t, 1.0 / 3.0) : 7.787 * t + 16.0 / 116.0; }
float labInverse(float f) { return f > 0.206893 ? f * f * f : (f - 16.0 / 116.0) / 7.787; }
const mat3 TO_XYZ = mat3(0.412453, 0.212671, 0.019334, 0.357580, 0.715160, 0.119193, 0.180423, 0.072169, 0.950227);
const mat3 FROM_XYZ = mat3(3.240479, -0.969256, 0.055648, -1.53715, 1.875991, -0.204043, -0.498535, 0.041556, 1.057311);
vec3 linearOf(vec3 c) { return vec3(linearFromSrgb(c.r), linearFromSrgb(c.g), linearFromSrgb(c.b)); }
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = table(texelFetch(display, p, 0).rgb);
    float y = max(dot(c, LUMA), 1e-3);
    float g = clamp(log2(max(lightness(p, y), 1e-3) / y), -stops, stops);
    vec3 gained = clamp(c * exp2(g * fadeAt(fade, fadeSize, size, p)), 0.0, 1.0);
    // The gain's change of L* only, a* and b* kept (on all three channels a darkened red lost its color): L* moves f(Y), and f(X), f(Z) move with it
    vec3 xyz = TO_XYZ * linearOf(c);
    float fx = labF(xyz.x / 0.950456);
    float fy = labF(xyz.y);
    float fz = labF(xyz.z / 1.088754);
    float shift = labF((TO_XYZ * linearOf(gained)).y) - fy;
    vec3 moved = vec3(labInverse(fx + shift) * 0.950456, labInverse(fy + shift), labInverse(fz + shift) * 1.088754);
    vec3 lin = FROM_XYZ * moved;
    imageStore(dst, p, vec4(srgb(lin.r), srgb(lin.g), srgb(lin.b), 1.0));
}
"""

    /** D45 A, the detail: the display picture's CIELAB L* (0–100, from its linear luminance), the base of the lightness' pyramid. */
    const val DETAIL_LIGHTNESS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D display;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = clamp(texelFetch(display, p, 0).rgb, 0.0, 1.0);
    float y = max(dot(vec3(linearFromSrgb(c.r), linearFromSrgb(c.g), linearFromSrgb(c.b)), LUMA), 0.0);
    float f = y > 0.008856 ? pow(y, 1.0 / 3.0) : 7.787 * y + 16.0 / 116.0;
    imageStore(dst, p, vec4(116.0 * f - 16.0));
}
"""

    /**
     * The phone's colors place by place ([ColorGrid]): each pixel in Oklab through its 24 cells' affine transforms (4 places × 2 lightness bins × 3 hue
     * bins: the two nearest sectors and the near-gray one, soft by angle and chroma), the change capped at [cap] and weighed by the fade (as
     * [PHONE_APPLY]'s); [grid]'s texel (((lightness × 7 + hue) × 3 + channel), row × columns + column) holds a channel's 4 coefficients. Oklab: Björn
     * Ottosson (2020), public domain / MIT.
     */
    const val COLOR_GRID = HEAD + GRID + FADE_AT + """
layout(binding = 0) uniform sampler2D display;
layout(binding = 1) uniform sampler2D grid;
layout(binding = 2) uniform sampler2D fade;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 fadeSize;
uniform ivec2 cells;
uniform float neutral;
uniform float cap;
const int L_BINS = 4;
const int HUES = 6;
vec3 toOklab(vec3 c) {
    vec3 l = vec3(linearFromSrgb(clamp(c.r, 0.0, 1.0)), linearFromSrgb(clamp(c.g, 0.0, 1.0)), linearFromSrgb(clamp(c.b, 0.0, 1.0)));
    vec3 lms = vec3(dot(vec3(0.4122214708, 0.5363325363, 0.0514459929), l), dot(vec3(0.2119034982, 0.6806995451, 0.1073969566), l),
        dot(vec3(0.0883024619, 0.2817188376, 0.6299787005), l));
    lms = pow(max(lms, vec3(0.0)), vec3(1.0 / 3.0));
    return vec3(dot(vec3(0.2104542553, 0.7936177850, -0.0040720468), lms), dot(vec3(1.9779984951, -2.4285922050, 0.4505937099), lms),
        dot(vec3(0.0259040371, 0.7827717662, -0.8086757660), lms));
}
vec3 fromOklab(vec3 lab) {
    vec3 lms = vec3(dot(vec3(1.0, 0.3963377774, 0.2158037573), lab), dot(vec3(1.0, -0.1055613458, -0.0638541728), lab),
        dot(vec3(1.0, -0.0894841775, -1.2914855480), lab));
    lms = lms * lms * lms;
    vec3 l = clamp(vec3(dot(vec3(4.0767416621, -3.3077115913, 0.2309699292), lms), dot(vec3(-1.2684380046, 2.6097574011, -0.3413193965), lms),
        dot(vec3(-0.0041960863, -0.7034186147, 1.7076147010), lms)), 0.0, 1.0);
    return vec3(srgb(l.r), srgb(l.g), srgb(l.b));
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 lab = toOklab(texelFetch(display, p, 0).rgb);
    float fy = (float(p.y) + 0.5) / float(size.y) * float(cells.x - 1);
    float fx = (float(p.x) + 0.5) / float(size.x) * float(cells.y - 1);
    int y0 = clamp(int(floor(fy)), 0, cells.x - 2);
    int x0 = clamp(int(floor(fx)), 0, cells.y - 2);
    float ty = fy - float(y0);
    float tx = fx - float(x0);
    float lv = clamp(lab.x, 0.0, 1.0) * float(L_BINS - 1);
    int l0 = clamp(int(floor(lv)), 0, L_BINS - 2);
    float tl = lv - float(l0);
    float gray = clamp(1.0 - length(lab.yz) / neutral, 0.0, 1.0);
    // atan(0, 0) is undefined (pure black has a = b = 0, and may give NaN on some GPUs); a fully gray color takes no sector anyway
    float hv = gray < 1.0 ? mod(atan(lab.z, lab.y) / 6.28318530718, 1.0) * float(HUES) : 0.0;
    int h0 = int(floor(hv)) % HUES;
    float th = hv - floor(hv);
    int hb[3] = int[3](h0, (h0 + 1) % HUES, HUES);
    float hw[3] = float[3]((1.0 - gray) * (1.0 - th), (1.0 - gray) * th, gray);
    vec4 x = vec4(lab, 1.0);
    vec3 moved = vec3(0.0);
    for (int dy = 0; dy < 2; dy++) for (int dx = 0; dx < 2; dx++) {
        float ws = (dy == 0 ? 1.0 - ty : ty) * (dx == 0 ? 1.0 - tx : tx);
        int row = (y0 + dy) * cells.y + x0 + dx;
        for (int dl = 0; dl < 2; dl++) {
            float wl = ws * (dl == 0 ? 1.0 - tl : tl);
            for (int k = 0; k < 3; k++) {
                float wt = wl * hw[k];
                if (wt <= 0.0) continue;
                int col = ((l0 + dl) * (HUES + 1) + hb[k]) * 3;
                moved += wt * vec3(dot(x, texelFetch(grid, ivec2(col, row), 0)), dot(x, texelFetch(grid, ivec2(col + 1, row), 0)),
                    dot(x, texelFetch(grid, ivec2(col + 2, row), 0)));
            }
        }
    }
    vec3 d = moved - lab;
    float n = length(d);
    d *= min(1.0, cap / max(n, 1e-9)) * fadeAt(fade, fadeSize, size, p);
    imageStore(dst, p, vec4(fromOklab(lab + d), 1.0));
}
"""

    /**
     * D58: a map of [factor]-pixel blocks ([small], [smallSize]) stretched back over the picture – linear between the blocks' centers, the edges held (the
     * prototype's `detail_d58.stretch`); four channels.
     */
    private const val BLOCKS_AT = """
vec4 blocksAt(highp sampler2D small, ivec2 smallSize, int factor, ivec2 p) {
    vec2 at = (vec2(p) + 0.5) / float(factor) - 0.5;
    vec2 base = floor(at);
    vec2 f = at - base;
    ivec2 i0 = ivec2(base);
    ivec2 a = clamp(i0, ivec2(0), smallSize - 1);
    ivec2 b = clamp(i0 + 1, ivec2(0), smallSize - 1);
    if (at.x < 0.0) f.x = 0.0;
    if (at.y < 0.0) f.y = 0.0;
    if (i0.x >= smallSize.x - 1) f.x = 0.0;
    if (i0.y >= smallSize.y - 1) f.y = 0.0;
    vec4 top = mix(texelFetch(small, ivec2(a.x, a.y), 0), texelFetch(small, ivec2(b.x, a.y), 0), f.x);
    vec4 bottom = mix(texelFetch(small, ivec2(a.x, b.y), 0), texelFetch(small, ivec2(b.x, b.y), 0), f.x);
    return mix(top, bottom, f.y);
}
"""

    /**
     * D58: the gains of a place's bright and dark side – the root of the phone's local energy over ours ([energy]: phone bright², ours bright², phone
     * dark², ours dark², blocks blurred, stretched back), at most [capLow] where our side is faint (its amplitude, twice the root of its square blurred
     * – [bright], [dark] –, under [capFrom], the full range from [capFull]: there it is mostly noise and the phone's own is its sharpening's), within
     * [low]–[high].
     */
    private const val D58_GAINS = BLOCKS_AT + """
layout(binding = 0) uniform sampler2D energy;
layout(binding = 1) uniform sampler2D bright;
layout(binding = 2) uniform sampler2D dark;
uniform ivec2 energySize;
uniform int energyFactor;
uniform float low;
uniform float high;
uniform float energyFloor;
uniform float capLow;
uniform float capFrom;
uniform float capFull;
float side(float phone, float ours, float squared) {
    float g = sqrt(phone / max(ours, energyFloor));
    float amp = 2.0 * sqrt(max(squared, 0.0));
    float cap = capLow + (high - capLow) * clamp((amp - capFrom) / (capFull - capFrom), 0.0, 1.0);
    return clamp(min(g, cap), low, high);
}
vec2 gainsAt(ivec2 p) {
    vec4 e = blocksAt(energy, energySize, energyFactor, p);
    return vec2(side(e.x, e.y, texelFetch(bright, p, 0).r), side(e.z, e.w, texelFetch(dark, p, 0).r));
}
"""

    /**
     * D58: the phone's photo (full size, sRGB) placed on our full-size grid as its L* – each of our pixels' place in the photo from the placement's field
     * (D54: the photo's coordinates on a coarse grid, bilinear between its centers, the edges held) or its scale and shift, the photo sampled there by
     * OpenCV's cubic (a = −0.75, the edges held, each channel within 0..1) – [samples] × [samples] samples over the pixel's area where the photo is
     * denser than ours, their mean – then L* of that color.
     */
    const val D58_PHONE_LIGHTNESS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D photo;
layout(binding = 1) uniform sampler2D field;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 photoSize;
uniform int useField;
uniform ivec2 fieldSize;
uniform float fieldFactor;
uniform float scale;
uniform vec2 offset;
uniform vec2 photoScale;
uniform int samples;
float cubicNear(float d) { return ((-0.75 + 2.0) * d - (-0.75 + 3.0)) * d * d + 1.0; }
float cubicFar(float d) { return ((-0.75 * d + 3.75) * d - 6.0) * d + 3.0; }
vec2 fieldAt(vec2 our) {
    vec2 c = clamp(our / fieldFactor - 0.5, vec2(0.0), vec2(fieldSize - 1));
    ivec2 i0 = ivec2(fieldSize.x > 1 ? min(int(floor(c.x)), fieldSize.x - 2) : 0, fieldSize.y > 1 ? min(int(floor(c.y)), fieldSize.y - 2) : 0);
    vec2 f = c - vec2(i0);
    ivec2 i1 = min(i0 + 1, fieldSize - 1);
    vec2 top = mix(texelFetch(field, ivec2(i0.x, i0.y), 0).rg, texelFetch(field, ivec2(i1.x, i0.y), 0).rg, f.x);
    vec2 bottom = mix(texelFetch(field, ivec2(i0.x, i1.y), 0).rg, texelFetch(field, ivec2(i1.x, i1.y), 0).rg, f.x);
    return mix(top, bottom, f.y);
}
vec3 cubicAt(vec2 our) {
    // The photo's full-size coordinates from its corner (as the placement counts them), in the decoded photo's pixels, then from its pixels' centers
    vec2 at = (useField == 1 ? fieldAt(our) : our * scale + offset) * photoScale - 0.5;
    ivec2 i0 = ivec2(floor(at));
    vec2 t = at - vec2(i0);
    vec4 wx = vec4(cubicFar(t.x + 1.0), cubicNear(t.x), cubicNear(1.0 - t.x), 0.0);
    wx.w = 1.0 - wx.x - wx.y - wx.z;
    vec4 wy = vec4(cubicFar(t.y + 1.0), cubicNear(t.y), cubicNear(1.0 - t.y), 0.0);
    wy.w = 1.0 - wy.x - wy.y - wy.z;
    vec3 c = vec3(0.0);
    for (int j = 0; j < 4; j++) {
        int yy = clamp(i0.y - 1 + j, 0, photoSize.y - 1);
        vec3 row = vec3(0.0);
        for (int i = 0; i < 4; i++) row += wx[i] * texelFetch(photo, ivec2(clamp(i0.x - 1 + i, 0, photoSize.x - 1), yy), 0).rgb;
        c += wy[j] * row;
    }
    return clamp(c, 0.0, 1.0);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = vec3(0.0);
    for (int b = 0; b < samples; b++) {
        for (int a = 0; a < samples; a++) c += cubicAt(vec2(p) + (vec2(float(a), float(b)) + 0.5) / float(samples));
    }
    c /= float(samples * samples);
    float y = max(dot(vec3(linearFromSrgb(c.r), linearFromSrgb(c.g), linearFromSrgb(c.b)), LUMA), 0.0);
    float fl = y > 0.008856 ? pow(y, 1.0 / 3.0) : 7.787 * y + 16.0 / 116.0;
    imageStore(dst, p, vec4(116.0 * fl - 16.0));
}
"""

    /**
     * D58: an octave of ours and of the phone's (each level minus its coarser one up-sampled) split into its bright and dark side, squared, each
     * [factor] × [factor] block's mean (the last blocks over the pixels they have): (phone bright², ours bright², phone dark², ours dark²).
     */
    const val D58_ENERGY = HEAD + GRID + UP + """
layout(binding = 0) uniform sampler2D level;
layout(binding = 1) uniform sampler2D coarser;
layout(binding = 2) uniform sampler2D phoneLevel;
layout(binding = 3) uniform sampler2D phoneCoarser;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 coarserSize;
uniform ivec2 outSize;
uniform int factor;
void main() {
    ivec2 b = ivec2(gl_GlobalInvocationID.xy);
    if (b.x >= outSize.x || b.y >= outSize.y) return;
    ivec2 from = b * factor;
    ivec2 to = min(from + factor, size);
    vec4 sum = vec4(0.0);
    for (int y = from.y; y < to.y; y++) {
        for (int x = from.x; x < to.x; x++) {
            ivec2 p = ivec2(x, y);
            float o = texelFetch(level, p, 0).r - up(coarser, p, coarserSize).r;
            float f = texelFetch(phoneLevel, p, 0).r - up(phoneCoarser, p, coarserSize).r;
            float fb = max(f, 0.0), ob = max(o, 0.0), fd = max(-f, 0.0), od = max(-o, 0.0);
            sum += vec4(fb * fb, ob * ob, fd * fd, od * od);
        }
    }
    ivec2 n = to - from;
    imageStore(dst, b, sum / float(n.x * n.y));
}
"""

    /** D58: our octave's one side ([direction] 1 bright, −1 dark), squared – its amplitude's blur follows. */
    const val D58_SIDE_SQUARE = HEAD + GRID + UP + """
layout(binding = 0) uniform sampler2D level;
layout(binding = 1) uniform sampler2D coarser;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 coarserSize;
uniform float direction;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float side = max(direction * (texelFetch(level, p, 0).r - up(coarser, p, coarserSize).r), 0.0);
    imageStore(dst, p, vec4(side * side));
}
"""

    /** D58: each [factor] × [factor] block's mean gains (bright, dark; the last blocks over the pixels they have) – for the octave's medians. */
    const val D58_GAIN_BLOCKS = HEAD + GRID + D58_GAINS + """
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 outSize;
uniform int factor;
void main() {
    ivec2 b = ivec2(gl_GlobalInvocationID.xy);
    if (b.x >= outSize.x || b.y >= outSize.y) return;
    ivec2 from = b * factor;
    ivec2 to = min(from + factor, size);
    vec2 sum = vec2(0.0);
    for (int y = from.y; y < to.y; y++) for (int x = from.x; x < to.x; x++) sum += gainsAt(ivec2(x, y));
    ivec2 n = to - from;
    imageStore(dst, b, vec4(sum / float(n.x * n.y), 0.0, 0.0));
}
"""

    /** D58: where ours and the phone's photo differ at a coarse scale (both blurred): 1 over [limit] L* apart (a person who moved, another moment). */
    const val D58_MOVED = HEAD + GRID + """
layout(binding = 0) uniform sampler2D ours;
layout(binding = 1) uniform sampler2D phone;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform float limit;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    imageStore(dst, p, vec4(abs(texelFetch(ours, p, 0).r - texelFetch(phone, p, 0).r) > limit ? 1.0 : 0.0));
}
"""

    /**
     * D58: one step of collapsing our lightness' pyramid with the phone's detail – the coarser result up-sampled plus this octave's bright side times
     * its gain and its dark side times its own; where the two pictures differ (the moved map, twice its blur within 0..1, stretched as OpenCV's linear
     * resize) the octave's [medians] instead.
     */
    const val D58_COLLAPSE = HEAD + GRID + UP + D58_GAINS + """
layout(binding = 3) uniform sampler2D level;
layout(binding = 4) uniform sampler2D coarser;
layout(binding = 5) uniform sampler2D collapsed;
layout(binding = 6) uniform sampler2D moved;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 coarserSize;
uniform ivec2 movedSize;
uniform vec2 medians;
float movedAt(ivec2 p) {
    vec2 at = (vec2(p) + 0.5) * vec2(movedSize) / vec2(size) - 0.5;
    vec2 base = floor(at);
    vec2 f = at - base;
    ivec2 i0 = ivec2(base);
    ivec2 a = clamp(i0, ivec2(0), movedSize - 1);
    ivec2 b = clamp(i0 + 1, ivec2(0), movedSize - 1);
    if (at.x < 0.0) f.x = 0.0;
    if (at.y < 0.0) f.y = 0.0;
    if (i0.x >= movedSize.x - 1) f.x = 0.0;
    if (i0.y >= movedSize.y - 1) f.y = 0.0;
    float m00 = clamp(2.0 * texelFetch(moved, ivec2(a.x, a.y), 0).r, 0.0, 1.0);
    float m10 = clamp(2.0 * texelFetch(moved, ivec2(b.x, a.y), 0).r, 0.0, 1.0);
    float m01 = clamp(2.0 * texelFetch(moved, ivec2(a.x, b.y), 0).r, 0.0, 1.0);
    float m11 = clamp(2.0 * texelFetch(moved, ivec2(b.x, b.y), 0).r, 0.0, 1.0);
    return mix(mix(m00, m10, f.x), mix(m01, m11, f.x), f.y);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float band = texelFetch(level, p, 0).r - up(coarser, p, coarserSize).r;
    vec2 g = mix(gainsAt(p), medians, movedAt(p));
    float detail = band > 0.0 ? g.x * band : g.y * band;
    imageStore(dst, p, vec4(up(collapsed, p, coarserSize).r + detail));
}
"""

    /**
     * The new lightness (0–100) back into the picture: each channel's linear value times the luminance's change, sRGB-encoded. A saturated color is
     * darkened at most to [keep] × its saturation² of its own luminance (a neon's red beside its white core went black).
     */
    const val DETAIL_FINISH = HEAD + GRID + SATURATION + """
layout(binding = 0) uniform sampler2D display;
layout(binding = 1) uniform sampler2D lightness;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform float keep;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float l = clamp(texelFetch(lightness, p, 0).r, 0.0, 100.0);
    float fy = (l + 16.0) / 116.0;
    float target = fy > 0.206893 ? fy * fy * fy : (fy - 16.0 / 116.0) / 7.787;
    vec3 c = clamp(texelFetch(display, p, 0).rgb, 0.0, 1.0);
    vec3 lin = vec3(linearFromSrgb(c.r), linearFromSrgb(c.g), linearFromSrgb(c.b));
    float y = max(dot(lin, LUMA), 1e-6);
    target = max(target, keep * saturatedShare(lin / y) * y);
    vec3 out3 = lin * (target / y);
    imageStore(dst, p, vec4(srgb(out3.r), srgb(out3.g), srgb(out3.b), 1.0));
}
"""

    /** Local contrast in the bright parts: the curve's value against its guided base (box means of a and b), added back as much as [clarity] says. */
    const val CLARITY = HEAD + GRID + """
layout(binding = 0) uniform sampler2D curve;
layout(binding = 1) uniform sampler2D coefficients;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform float clarity;
uniform float low;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float v = texelFetch(curve, p, 0).r;
    vec4 ab = texelFetch(coefficients, p, 0);
    float base = ab.x * v + ab.y;
    imageStore(dst, p, vec4(v + clarity * (v - base) * clamp((v - low) / 0.2, 0.0, 1.0) * min(4.0 * (1.0 - v), 1.0)));
}
"""

    /**
     * The tone mapped picture: the color follows the luminance's ratio from the linear (highlights' gain) to the curve's value, sRGB-encoded; and each
     * pixel's relative noise from the sensor's profile at its raw level (the variance divided by the frames merged).
     */
    const val TONE_OUT = HEAD + GRID + """
layout(binding = 0) uniform sampler2D rgb;
layout(binding = 1) uniform sampler2D curve;
layout(rgba16f, binding = 0) writeonly uniform highp image2D display;
layout(r32f, binding = 1) writeonly uniform highp image2D noise;
uniform float gain;
uniform float noiseS;
uniform float noiseO;
uniform float frames;
uniform int fromAlpha;
uniform ivec2 size;
// The frames each place really averaged: the Wronski merge's count (or a single frame's, SHADE_ALPHA), carried in the picture's alpha through the
// warp, else the series' frames. Scaled for the lens shading (WIDE_COLOR, SHADE_ALPHA), so it can be under 1 at the borders
float averagedAt(ivec2 p) {
    return fromAlpha != 0 ? max(texelFetch(rgb, p, 0).a, 1e-3) : frames;
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = texelFetch(rgb, p, 0).rgb;
    vec3 lin = c * gain;
    float lum = max(dot(lin, LUMA), 1e-6);
    vec3 out3 = lin * (linearFromSrgb(clamp(texelFetch(curve, p, 0).r, 0.0, 1.0)) / lum);
    imageStore(display, p, vec4(srgb(out3.r), srgb(out3.g), srgb(out3.b), 1.0));
    float level = max(dot(c, LUMA), 1e-5);
    imageStore(noise, p, vec4(sqrt(max(noiseS * level + noiseO, 0.0) / averagedAt(p)) / level));
}
"""

    /**
     * The color's guided filter inputs at half size, from the display picture's 2 × 2 means: A = (I, I², R, G), B = (B, I·R, I·G, I·B), I the luma (at
     * least 1e-4).
     */
    const val CHROMA_INPUT = HEAD + GRID + """
layout(binding = 0) uniform sampler2D display;
layout(rgba32f, binding = 0) writeonly uniform highp image2D outA;
layout(rgba32f, binding = 1) writeonly uniform highp image2D outB;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = (texelFetch(display, p * 2, 0).rgb + texelFetch(display, p * 2 + ivec2(1, 0), 0).rgb
        + texelFetch(display, p * 2 + ivec2(0, 1), 0).rgb + texelFetch(display, p * 2 + ivec2(1, 1), 0).rgb) * 0.25;
    float i = max(dot(c, LUMA), 1e-4);
    imageStore(outA, p, vec4(i, i * i, c.r, c.g));
    imageStore(outB, p, vec4(c.b, i * c.r, i * c.g, i * c.b));
}
"""

    /** The half-size picture's own ratios (the display picture's 2 × 2 means over their luma, at least 1e-4), written just before [CHROMA_MIX] reads them. */
    const val CHROMA_RATIOS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D display;
layout(rgba32f, binding = 0) writeonly uniform highp image2D ratios;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = (texelFetch(display, p * 2, 0).rgb + texelFetch(display, p * 2 + ivec2(1, 0), 0).rgb
        + texelFetch(display, p * 2 + ivec2(0, 1), 0).rgb + texelFetch(display, p * 2 + ivec2(1, 1), 0).rgb) * 0.25;
    float i = max(dot(c, LUMA), 1e-4);
    imageStore(ratios, p, vec4(c / i, 0.0));
}
"""

    /** The guided filter's coefficients for the luma itself and the three channels, guided by the luma: a = cov / (var + eps), b = mean − a·mean(I). */
    const val CHROMA_COEFFICIENTS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D meanA;
layout(binding = 1) uniform sampler2D meanB;
layout(rgba32f, binding = 0) writeonly uniform highp image2D outA;
layout(rgba32f, binding = 1) writeonly uniform highp image2D outB;
uniform float eps;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec4 a = texelFetch(meanA, p, 0);
    vec4 b = texelFetch(meanB, p, 0);
    float mi = a.x;
    float denominator = a.y - mi * mi + eps;
    vec4 mp = vec4(mi, a.z, a.w, b.x);
    vec4 mip = vec4(a.y, b.y, b.z, b.w);
    vec4 coefficient = (mip - mi * mp) / denominator;
    imageStore(outA, p, coefficient);
    imageStore(outB, p, mp - coefficient * mi);
}
"""

    /** A color at half size from its guided filter's boxed coefficients: each channel's guided output over the luma's (the means of a and b at the luma). */
    const val CHROMA_WIDE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D coefficientsA;
layout(binding = 1) uniform sampler2D coefficientsB;
layout(binding = 2) uniform sampler2D inputA;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float i = texelFetch(inputA, p, 0).x;
    vec4 q = texelFetch(coefficientsA, p, 0) * i + texelFetch(coefficientsB, p, 0);
    imageStore(dst, p, vec4(q.yzw / max(q.x, 1e-4), 0.0));
}
"""

    /** How far apart two half-size colors are: their channels' largest difference. */
    const val CHROMA_APART = HEAD + GRID + """
layout(binding = 0) uniform sampler2D first;
layout(binding = 1) uniform sampler2D second;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 d = abs(texelFetch(first, p, 0).rgb - texelFetch(second, p, 0).rgb);
    imageStore(dst, p, vec4(max(max(d.r, d.g), d.b)));
}
"""

    /**
     * The local color at half size (the half-size pixel's own ratios through a 5 × 5 bilateral filter, OpenCV's: color distance the sum of absolute
     * differences, a round window) and how far it is from the [wide] one.
     */
    const val CHROMA_MIX = HEAD + GRID + """
layout(binding = 0) uniform sampler2D wide;
layout(binding = 1) uniform sampler2D ratios;
layout(rgba32f, binding = 0) writeonly uniform highp image2D localOut;
layout(r32f, binding = 1) writeonly uniform highp image2D apartOut;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 w = texelFetch(wide, p, 0).rgb;
    vec3 here = texelFetch(ratios, p, 0).rgb;
    vec3 sum = vec3(0.0);
    float total = 0.0;
    for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
        if (dx * dx + dy * dy > 4) continue;
        vec3 there = texelFetch(ratios, ivec2(mirror(p.x + dx, size.x), mirror(p.y + dy, size.y)), 0).rgb;
        vec3 diff = abs(there - here);
        float dist = diff.r + diff.g + diff.b;
        float wt = exp(-float(dx * dx + dy * dy) / (2.0 * 1.5 * 1.5)) * exp(-dist * dist / (2.0 * 0.1 * 0.1));
        sum += wt * there;
        total += wt;
    }
    vec3 local = sum / total;
    imageStore(localOut, p, vec4(local, 0.0));
    imageStore(apartOut, p, vec4(max(max(abs(local.r - w.r), abs(local.g - w.g)), abs(local.b - w.b))));
}
"""

    /**
     * The half-size color: [wide], or [local] where the two are further apart than [keep] × the noise (fully at twice that); the noise divided by
     * [share] and at least [least] / [keep] (the middle level: an average of a few pixels carries less noise, and a slight tint stays out).
     */
    const val CHROMA_KEEP = HEAD + GRID + """
layout(binding = 0) uniform sampler2D wide;
layout(binding = 1) uniform sampler2D local;
layout(binding = 2) uniform sampler2D apart;
layout(binding = 3) uniform sampler2D noise;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform float keep;
uniform float share;
uniform float least;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float sigma = (texelFetch(noise, p * 2, 0).r + texelFetch(noise, p * 2 + ivec2(1, 0), 0).r + texelFetch(noise, p * 2 + ivec2(0, 1), 0).r
        + texelFetch(noise, p * 2 + ivec2(1, 1), 0).r) * 0.25;
    sigma = max(sigma / share, keep > 0.0 ? least / keep : 0.0);
    float k = clamp((texelFetch(apart, p, 0).r - keep * sigma) / (keep * sigma + 1e-4), 0.0, 1.0);
    vec3 w = texelFetch(wide, p, 0).rgb;
    imageStore(dst, p, vec4(w + k * (texelFetch(local, p, 0).rgb - w), 0.0));
}
"""

    /**
     * The luma's guided filter coefficients with each pixel's own eps, (luma edge × how noisy + 0.001)² – noisy from the noise blurred by 4 px – from
     * the 5 × 5 means of the luma and its square. D49: one pass, each 16 × 16 work group reading its piece of the luma with a 2-pixel border (mirrored
     * at the picture's edges) into shared memory once and boxing it there, rows then columns, in the same order and precision as the separate passes
     * before (the luma's moments, their box rows and columns as full-size textures, then the coefficients); the same coefficients to the bit.
     */
    const val LUMA_GUIDED_COEFFICIENTS = HEAD + """
layout(local_size_x = 16, local_size_y = 16) in;
layout(binding = 0) uniform sampler2D display;
layout(binding = 1) uniform sampler2D noise4;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform float edge;
uniform float noisyAt;
uniform ivec2 size;
shared vec2 sMoments[20][20];
shared vec2 sRows[20][16];
void main() {
    ivec2 origin = ivec2(gl_WorkGroupID.xy) * 16 - 2;
    int index = int(gl_LocalInvocationIndex);
    for (int k = index; k < 400; k += 256) {
        ivec2 q = ivec2(mirror(origin.x + k % 20, size.x), mirror(origin.y + k / 20, size.y));
        float y = max(dot(texelFetch(display, q, 0).rgb, LUMA), 1e-4);
        sMoments[k / 20][k % 20] = vec2(y, y * y);
    }
    memoryBarrierShared();
    barrier();
    for (int k = index; k < 320; k += 256) {
        int r = k / 16;
        int c = k % 16;
        vec2 sum = vec2(0.0);
        for (int d = 0; d < 5; d++) sum += sMoments[r][c + d];
        sRows[r][c] = sum / 5.0;
    }
    memoryBarrierShared();
    barrier();
    ivec2 local = ivec2(gl_LocalInvocationID.xy);
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec2 sum = vec2(0.0);
    for (int d = 0; d < 5; d++) sum += sRows[local.y + d][local.x];
    vec2 m = sum / 5.0;
    float noisy = clamp(texelFetch(noise4, p, 0).r / noisyAt, 0.0, 1.0);
    float eps = (edge * noisy + 1e-3) * (edge * noisy + 1e-3);
    float variance = m.y - m.x * m.x;
    float a = variance / (variance + eps);
    imageStore(dst, p, vec4(a, m.x - a * m.x, 0.0, 0.0));
}
"""

    /**
     * The luma smoothed where noisy, y + (guided − y) × noisy × strength, with the 5 × 5 means of [LUMA_GUIDED_COEFFICIENTS]' coefficients. D49: one
     * pass, the box in shared memory as there and the luma read from the picture itself; the boxed coefficients stay full floats where the separate
     * passes before kept half floats between the rows and the columns (the luma within 3e-4, one 8-bit level at most).
     */
    const val LUMA_GUIDED_DENOISE = HEAD + """
layout(local_size_x = 16, local_size_y = 16) in;
layout(binding = 0) uniform sampler2D display;
layout(binding = 1) uniform sampler2D coefficients;
layout(binding = 2) uniform sampler2D noise4;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform float noisyAt;
uniform float strength;
uniform ivec2 size;
shared vec2 sCoefficients[20][20];
shared vec2 sRows[20][16];
void main() {
    ivec2 origin = ivec2(gl_WorkGroupID.xy) * 16 - 2;
    int index = int(gl_LocalInvocationIndex);
    for (int k = index; k < 400; k += 256) {
        ivec2 q = ivec2(mirror(origin.x + k % 20, size.x), mirror(origin.y + k / 20, size.y));
        sCoefficients[k / 20][k % 20] = texelFetch(coefficients, q, 0).xy;
    }
    memoryBarrierShared();
    barrier();
    for (int k = index; k < 320; k += 256) {
        int r = k / 16;
        int c = k % 16;
        vec2 sum = vec2(0.0);
        for (int d = 0; d < 5; d++) sum += sCoefficients[r][c + d];
        sRows[r][c] = sum / 5.0;
    }
    memoryBarrierShared();
    barrier();
    ivec2 local = ivec2(gl_LocalInvocationID.xy);
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec2 sum = vec2(0.0);
    for (int d = 0; d < 5; d++) sum += sRows[local.y + d][local.x];
    vec2 ab = sum / 5.0;
    float y = max(dot(texelFetch(display, p, 0).rgb, LUMA), 1e-4);
    float noisy = clamp(texelFetch(noise4, p, 0).r / noisyAt, 0.0, 1.0);
    imageStore(dst, p, vec4(y + (ab.x * y + ab.y - y) * noisy * strength, 0.0, 0.0, 0.0));
}
"""

    /**
     * Each pixel's own color for [FINISH]: each channel's ratio to the display luma (the chroma steps' ratio, at full size), red and blue as two half
     * floats in one 32-bit texel – green follows from them, the ratios' luma being 1 (half the memory of RGBA16F at the finishing's peak).
     */
    const val OWN_COLOR = HEAD + GRID + """
layout(binding = 0) uniform sampler2D display;
layout(r32ui, binding = 0) writeonly uniform highp uimage2D dst;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = texelFetch(display, p, 0).rgb;
    vec3 q = c / max(dot(c, LUMA), 1e-4);
    imageStore(dst, p, uvec4(packHalf2x16(q.rb), 0u, 0u, 0u));
}
"""

    /**
     * The finished picture: the half-size color up-sampled (OpenCV's bilinear resize, pixel centers) – the pixel's own color ([OWN_COLOR]) where they
     * differ by a whole hue beyond the noise (a neon's red beside its white core: the up-sampled white at the red's low luma was a dark outline) –
     * saturated, times the sharpened luma (less where noisy; a saturated color darkened at most to [keep] × its saturation² of its luma); then the hue
     * curve in CIELAB (OpenCV's sRGB D65 conversion); 0..1.
     */
    const val FINISH = HEAD + GRID + SATURATION + """
layout(binding = 0) uniform sampler2D ratio;
layout(binding = 1) uniform sampler2D luma;
layout(binding = 2) uniform sampler2D blurred;
layout(binding = 3) uniform sampler2D noise4;
layout(binding = 4) uniform highp usampler2D ownColor;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 halfSize;
uniform float saturation;
uniform float sharpen;
uniform float ownFrom;
uniform float ownSpan;
uniform float ownByNoise;
uniform float keep;
uniform int hueCount;
uniform float hueAt[16];
uniform float hueTurn[16];
vec3 ratioAt(ivec2 p) {
    float sx = max((float(p.x) + 0.5) * 0.5 - 0.5, 0.0);
    float sy = max((float(p.y) + 0.5) * 0.5 - 0.5, 0.0);
    int x0 = min(int(floor(sx)), halfSize.x - 1);
    int y0 = min(int(floor(sy)), halfSize.y - 1);
    int x1 = min(x0 + 1, halfSize.x - 1);
    int y1 = min(y0 + 1, halfSize.y - 1);
    float fx = sx - float(x0);
    float fy = sy - float(y0);
    vec3 a = mix(texelFetch(ratio, ivec2(x0, y0), 0).rgb, texelFetch(ratio, ivec2(x1, y0), 0).rgb, fx);
    vec3 b = mix(texelFetch(ratio, ivec2(x0, y1), 0).rgb, texelFetch(ratio, ivec2(x1, y1), 0).rgb, fx);
    return mix(a, b, fy);
}
float labF(float t) { return t > 0.008856 ? pow(t, 1.0 / 3.0) : 7.787 * t + 16.0 / 116.0; }
float labInverse(float f) { return f > 0.206893 ? f * f * f : (f - 16.0 / 116.0) / 7.787; }
float encode(float x) { return x <= 0.0031308 ? 12.92 * x : 1.055 * pow(x, 1.0 / 2.4) - 0.055; }
vec3 turnHues(vec3 c) {
    vec3 lin = vec3(linearFromSrgb(c.r), linearFromSrgb(c.g), linearFromSrgb(c.b));
    vec3 xyz = mat3(0.412453, 0.212671, 0.019334, 0.357580, 0.715160, 0.119193, 0.180423, 0.072169, 0.950227) * lin;
    float fx = labF(xyz.x / 0.950456);
    float fy = labF(xyz.y);
    float fz = labF(xyz.z / 1.088754);
    float l = xyz.y > 0.008856 ? 116.0 * fy - 16.0 : 903.3 * xyz.y;
    float a = 500.0 * (fx - fy);
    float b = 200.0 * (fy - fz);
    float hue = mod(degrees(atan(b, a)), 360.0);
    float turn = 0.0;
    for (int k = 0; k + 1 < hueCount; k++) {
        if (hue >= hueAt[k] && hue <= hueAt[k + 1]) {
            turn = mix(hueTurn[k], hueTurn[k + 1], (hue - hueAt[k]) / max(hueAt[k + 1] - hueAt[k], 1e-6));
            break;
        }
    }
    float t = radians(turn);
    float a2 = a * cos(t) - b * sin(t);
    float b2 = a * sin(t) + b * cos(t);
    float gy = l <= 8.0 ? 7.787 * (l / 903.3) + 16.0 / 116.0 : (l + 16.0) / 116.0;
    float y = l <= 8.0 ? l / 903.3 : gy * gy * gy;
    vec3 back = vec3(labInverse(a2 / 500.0 + gy) * 0.950456, y, labInverse(gy - b2 / 200.0) * 1.088754);
    vec3 rgb = mat3(3.240479, -0.969256, 0.055648, -1.53715, 1.875991, -0.204043, -0.498535, 0.041556, 1.057311) * back;
    return clamp(vec3(encode(rgb.r), encode(rgb.g), encode(rgb.b)), 0.0, 1.0);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float noise = texelFetch(noise4, p, 0).r;
    vec3 half3 = ratioAt(p);
    vec2 rb = unpackHalf2x16(texelFetch(ownColor, p, 0).r);
    vec3 own = vec3(rb.x, max((1.0 - LUMA.r * rb.x - LUMA.b * rb.y) / LUMA.g, 0.0), rb.y);
    vec3 apart3 = abs(own - half3);
    float apart = max(apart3.r, max(apart3.g, apart3.b));
    half3 += clamp((apart - (ownFrom + ownByNoise * noise)) / ownSpan, 0.0, 1.0) * (own - half3);
    vec3 r = max(1.0 + (half3 - 1.0) * saturation, vec3(0.0));
    float y = texelFetch(luma, p, 0).r;
    float n = noise / 0.05;
    float amount = sharpen / (1.0 + n * n);
    float sharp = max(y + amount * (y - texelFetch(blurred, p, 0).r), 0.0);
    sharp = max(sharp, keep * saturatedShare(r) * y);
    vec3 c = clamp(r * sharp, 0.0, 1.0);
    if (hueCount > 1) c = turnHues(c);
    imageStore(dst, p, vec4(c, 1.0));
}
"""

    /**
     * The Ultra HDR gain map (one 8-bit channel at a quarter of the size): each 4 × 4 block's mean linear luminance Y of the finished SDR picture,
     * log2 boost = a·Y + b·Y² up to [maxStops], stored as boost / maxStops (gain map min 0, gamma 1).
     */
    const val GAIN_MAP = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(rgba8, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 outSize;
uniform float a;
uniform float b;
uniform float maxStops;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    float sum = 0.0;
    for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
        vec3 c = texelFetch(src, p * 4 + ivec2(x, y), 0).rgb;
        sum += dot(vec3(linearFromSrgb(c.r), linearFromSrgb(c.g), linearFromSrgb(c.b)), LUMA);
    }
    float luminance = sum / 16.0;
    float stops = min(a * luminance + b * luminance * luminance, maxStops);
    float g = floor(clamp(stops / maxStops, 0.0, 1.0) * 255.0 + 0.5) / 255.0;
    imageStore(dst, p, vec4(g, g, g, 1.0));
}
"""

    /**
     * D46: the gain map from the scene – each block's linear luminance (a quarter-size mean, at the highlights' [gain]) through the curve fitted to the
     * phone's own map (log2 luminance to the map's value, linear between the knots, held at the ends), as 8 bits.
     */
    const val GAIN_FROM_SCENE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D scene;
layout(rgba8, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 outSize;
uniform float gain;
uniform float knotX[64];
uniform float knotY[64];
uniform int knots;
uniform float floorLevel;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    float l = log2(max(texelFetch(scene, p, 0).r * gain, floorLevel));
    float v;
    if (l <= knotX[0]) {
        v = knotY[0];
    } else if (l >= knotX[knots - 1]) {
        v = knotY[knots - 1];
    } else {
        int lo = 0;
        int hi = knots - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) / 2;
            if (knotX[mid] <= l) lo = mid; else hi = mid;
        }
        float span = knotX[hi] - knotX[lo];
        v = span > 0.0 ? mix(knotY[lo], knotY[hi], (l - knotX[lo]) / span) : knotY[lo];
    }
    float g = floor(clamp(v, 0.0, 1.0) * 255.0 + 0.5) / 255.0;
    imageStore(dst, p, vec4(g, g, g, 1.0));
}
"""

    /** 0..1 to 8 bits as the prototype saves (× 255 + ½, cut), for the JPEG. */
    const val TO_BYTES = HEAD + GRID + """
layout(binding = 0) uniform sampler2D src;
layout(rgba8, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec3 c = floor(clamp(texelFetch(src, p, 0).rgb, 0.0, 1.0) * 255.0 + 0.5) / 255.0;
    imageStore(dst, p, vec4(c, 1.0));
}
"""

    /**
     * A frame's half-size gray (the mean of each 2 × 2 cell of the normalized mosaic) padded by [pad] on every side and further on the bottom and right
     * to [outSize], mirrored (OpenCV's copyMakeBorder, BORDER_REFLECT_101): the alignment's level 0 and its grid.
     */
    const val GRAY_PAD = HEAD + GRID + """
layout(binding = 0) uniform usampler2DArray raws;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform int layer;
uniform vec4 black;
uniform float range;
uniform int pad;
uniform ivec2 planeSize;
uniform ivec2 outSize;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= outSize.x || p.y >= outSize.y) return;
    ivec2 q = ivec2(mirror(p.x - pad, planeSize.x), mirror(p.y - pad, planeSize.y)) * 2;
    float sum = 0.0;
    for (int position = 0; position < 4; position++) {
        ivec2 at = q + ivec2(position & 1, position >> 1);
        sum += (float(texelFetch(raws, ivec3(at, layer), 0).r) - black[position]) / range;
    }
    imageStore(dst, p, vec4(sum * 0.25));
}
"""

    /** How sharp a frame is: the squared Sobel gradient (OpenCV's 3 × 3) of the unpadded gray, read inside the padded one. */
    const val SOBEL = HEAD + GRID + """
layout(binding = 0) uniform sampler2D gray;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform int pad;
uniform ivec2 size;
float at(ivec2 p, int dx, int dy) { return texelFetch(gray, p + ivec2(pad + dx, pad + dy), 0).r; }
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float gx = at(p, 1, -1) + 2.0 * at(p, 1, 0) + at(p, 1, 1) - at(p, -1, -1) - 2.0 * at(p, -1, 0) - at(p, -1, 1);
    float gy = at(p, -1, 1) + 2.0 * at(p, 0, 1) + at(p, 1, 1) - at(p, -1, -1) - 2.0 * at(p, 0, -1) - at(p, 1, -1);
    imageStore(dst, p, vec4(gx * gx + gy * gy));
}
"""

    /** Each row's sum of [size] texels from [origin] on (one invocation per row), into a one-pixel-wide column. */
    const val ROW_SUM = HEAD + """
layout(local_size_x = 64) in;
layout(binding = 0) uniform sampler2D src;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 origin;
void main() {
    int y = int(gl_GlobalInvocationID.x);
    if (y >= size.y) return;
    float sum = 0.0;
    for (int x = 0; x < size.x; x++) sum += texelFetch(src, origin + ivec2(x, y), 0).r;
    imageStore(dst, ivec2(0, y), vec4(sum));
}
"""

    /**
     * One pyramid level of HDR+'s tile alignment (the prototype's `align`), one 16 × 16 work group per tile: the reference's tile, the three candidate
     * starts' tiles (the coarser level's tile under this one's center and its two neighbours toward it, scaled up and rounded half to even) and the
     * search window around the best of them are read once into shared memory; the costs (L1 or L2 over the tile, rows outermost – the same order as the
     * prototype's single-thread version) are summed there by one invocation each; the least wins (the first on ties), and on the coarse L2 levels a
     * parabola through it and its neighbours gives the sub-pixel part (±½). Writes (shift y, shift x, cost, 0) at the tile, [outRow] rows down.
     */
    const val ALIGN = HEAD + """
layout(local_size_x = 16, local_size_y = 16) in;
layout(binding = 0) uniform sampler2D reference;
layout(binding = 1) uniform sampler2D alternate;
layout(binding = 2) uniform sampler2D coarse;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 levelSize;
uniform ivec2 tiles;
uniform int tile;
uniform int stride;
uniform int radius;
uniform int l2;
uniform int subpixel;
uniform int hasPrior;
uniform ivec2 coarseTiles;
uniform int coarseTile;
uniform int coarseStride;
uniform int factorUp;
uniform int outRow;
shared float sRef[16][16];
shared float sCandidate[3][16][16];
shared float sWindow[24][24];
shared float sCost[81];
shared ivec2 sStarts[3];
shared ivec2 sPrior;
float distance1(float a, float b) {
    float d = a - b;
    return l2 != 0 ? d * d : abs(d);
}
float alternateAt(ivec2 p) {
    return texelFetch(alternate, clamp(p, ivec2(0), levelSize - 1), 0).r;
}
void main() {
    ivec2 t = ivec2(gl_WorkGroupID.xy);
    bool inside = t.x < tiles.x && t.y < tiles.y;
    t = min(t, tiles - 1);
    int i = int(gl_LocalInvocationID.x);
    int j = int(gl_LocalInvocationID.y);
    int index = j * 16 + i;
    ivec2 origin = t * stride;
    if (i < tile && j < tile) sRef[j][i] = texelFetch(reference, origin + ivec2(i, j), 0).r;
    if (index == 0) {
        sStarts[0] = ivec2(0);
        sStarts[1] = ivec2(0);
        sStarts[2] = ivec2(0);
        if (hasPrior != 0) {
            float middle = float(tile) / 2.0;
            float cy = (float(origin.y) + middle) / float(factorUp);
            float cx = (float(origin.x) + middle) / float(factorUp);
            float ch = float(coarseTile) / 2.0;
            int iy = clamp(int(roundEven((cy - ch) / float(coarseStride))), 0, coarseTiles.y - 1);
            int ix = clamp(int(roundEven((cx - ch) / float(coarseStride))), 0, coarseTiles.x - 1);
            int ny = clamp(iy + (cy >= float(iy * coarseStride) + ch ? 1 : -1), 0, coarseTiles.y - 1);
            int nx = clamp(ix + (cx >= float(ix * coarseStride) + ch ? 1 : -1), 0, coarseTiles.x - 1);
            ivec2 candidates[3] = ivec2[3](ivec2(ix, iy), ivec2(ix, ny), ivec2(nx, iy));
            for (int c = 0; c < 3; c++) {
                vec2 sh = texelFetch(coarse, candidates[c], 0).xy * float(factorUp);
                sStarts[c] = ivec2(int(roundEven(sh.y)), int(roundEven(sh.x)));
            }
        }
    }
    memoryBarrierShared();
    barrier();
    for (int c = 0; c < 3; c++) {
        if (i < tile && j < tile) sCandidate[c][j][i] = alternateAt(origin + ivec2(i, j) + sStarts[c]);
    }
    memoryBarrierShared();
    barrier();
    if (index < 3) {
        float sum = 0.0;
        for (int y = 0; y < tile; y++) for (int x = 0; x < tile; x++) sum += distance1(sCandidate[index][y][x], sRef[y][x]);
        sCost[index] = sum;
    }
    memoryBarrierShared();
    barrier();
    if (index == 0) {
        int best = 0;
        for (int c = 1; c < 3; c++) if (sCost[c] < sCost[best]) best = c;
        sPrior = hasPrior != 0 ? sStarts[best] : ivec2(0);
    }
    memoryBarrierShared();
    barrier();
    int span = tile + 2 * radius;
    ivec2 corner = origin + sPrior - ivec2(radius);
    for (int k = index; k < span * span; k += 256) {
        int wy = k / span;
        int wx = k - wy * span;
        sWindow[wy][wx] = alternateAt(corner + ivec2(wx, wy));
    }
    memoryBarrierShared();
    barrier();
    int size = 2 * radius + 1;
    if (index < size * size) {
        int oy = index / size;
        int ox = index - oy * size;
        float sum = 0.0;
        for (int y = 0; y < tile; y++) for (int x = 0; x < tile; x++) sum += distance1(sWindow[y + oy][x + ox], sRef[y][x]);
        sCost[index] = sum;
    }
    memoryBarrierShared();
    barrier();
    if (index == 0 && inside) {
        int bestIndex = 0;
        for (int k = 1; k < size * size; k++) if (sCost[k] < sCost[bestIndex]) bestIndex = k;
        int by = bestIndex / size;
        int bx = bestIndex - by * size;
        float best = sCost[bestIndex];
        vec2 shift = vec2(float(sPrior.y + by - radius), float(sPrior.x + bx - radius));
        if (l2 != 0 && subpixel != 0) {
            bool within = by > 0 && by < size - 1 && bx > 0 && bx < size - 1;
            float ym = sCost[clamp(by - 1, 0, size - 1) * size + bx];
            float yp = sCost[clamp(by + 1, 0, size - 1) * size + bx];
            float xm = sCost[by * size + clamp(bx - 1, 0, size - 1)];
            float xp = sCost[by * size + clamp(bx + 1, 0, size - 1)];
            float curveY = ym - 2.0 * best + yp;
            float curveX = xm - 2.0 * best + xp;
            float subY = within && curveY > 0.0 ? 0.5 * (ym - yp) / max(curveY, 1e-12) : 0.0;
            float subX = within && curveX > 0.0 ? 0.5 * (xm - xp) / max(curveX, 1e-12) : 0.0;
            shift += vec2(clamp(subY, -0.5, 0.5), clamp(subX, -0.5, 0.5));
        }
        imageStore(dst, ivec2(t.x, t.y + outRow), vec4(shift, best, 0.0));
    }
}
"""

    private const val FLOW_REFINE_START = """
layout(local_size_x = 16, local_size_y = 16) in;
layout(binding = 0) uniform sampler2D reference;
layout(binding = 1) uniform sampler2D alternate;
layout(binding = 2) uniform sampler2D shifts;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 tiles;
uniform int stride;
uniform int pad;
uniform ivec2 planeSize;
uniform int row;
uniform float noiseS;
uniform float noiseO;
uniform float damping;
shared vec4 sSums[16][16];
shared vec4 sRows[16];
shared vec2 sFlow;
shared vec4 sSystem;
float referenceAt(ivec2 q) { return texelFetch(reference, q + ivec2(pad), 0).r; }
float alternateAt(ivec2 q) { return texelFetch(alternate, clamp(q, ivec2(0), planeSize - 1) + ivec2(pad), 0).r; }
float sampleAlternate(vec2 at) {
    vec2 corner = floor(at);
    vec2 f = at - corner;
    ivec2 c = ivec2(corner);
    float top = mix(alternateAt(c), alternateAt(c + ivec2(1, 0)), f.x);
    float bottom = mix(alternateAt(c + ivec2(0, 1)), alternateAt(c + ivec2(1, 1)), f.x);
    return mix(top, bottom, f.y);
}
float gradientAt(ivec2 q, ivec2 axis, int n) {
    int k = axis.x != 0 ? q.x : q.y;
    if (k == 0) return referenceAt(q + axis) - referenceAt(q);
    if (k == n - 1) return referenceAt(q) - referenceAt(q - axis);
    return 0.5 * (referenceAt(q + axis) - referenceAt(q - axis));
}
void main() {
    ivec2 t = ivec2(gl_WorkGroupID.xy);
    bool inside = t.x < tiles.x && t.y < tiles.y;
    t = min(t, tiles - 1);
    int i = int(gl_LocalInvocationID.x);
    int j = int(gl_LocalInvocationID.y);
    int index = j * 16 + i;
    ivec2 at = t * stride + ivec2(i, j) - ivec2(pad);
    ivec2 q = clamp(at, ivec2(0), planeSize - 1);
    float value = referenceAt(q);
    float gx = gradientAt(q, ivec2(1, 0), planeSize.x);
    float gy = gradientAt(q, ivec2(0, 1), planeSize.y);
    sSums[j][i] = vec4(gx * gx, gy * gy, gx * gy, value);
    memoryBarrierShared();
    barrier();
    if (i == 0) {
        vec4 s = vec4(0.0);
        for (int x = 0; x < 16; x++) s += sSums[j][x];
        sRows[j] = s;
    }
    memoryBarrierShared();
    barrier();
    if (index == 0) {
        vec4 h = vec4(0.0);
        for (int y = 0; y < 16; y++) h += sRows[y];
        // What the sensor's noise alone adds to each diagonal at the tile's level (Levenberg's damping)
        float lambda = damping * (noiseS * max(h.w / 256.0, 0.0) + noiseO);
        h.xy += lambda;
        sSystem = vec4(h.xyz, h.x * h.y - h.z * h.z);
        sFlow = texelFetch(shifts, ivec2(t.x, t.y + row), 0).xy;
    }
    memoryBarrierShared();
    barrier();
    vec4 system = sSystem;
    vec2 flow = sFlow;
"""

    /** One step of [FLOW_REFINE]: the error's sums against the gradients, the solved step, the flow moved by it. */
    private const val FLOW_STEP = """
    {
        float e = sampleAlternate(vec2(at) + flow.yx) - value;
        sSums[j][i] = vec4(gx * e, gy * e, 0.0, 0.0);
    }
    memoryBarrierShared();
    barrier();
    if (i == 0) {
        vec4 s = vec4(0.0);
        for (int x = 0; x < 16; x++) s += sSums[j][x];
        sRows[j] = s;
    }
    memoryBarrierShared();
    barrier();
    if (index == 0) {
        vec2 b = vec2(0.0);
        for (int y = 0; y < 16; y++) b += sRows[y].xy;
        if (system.w > 0.0) {
            float dx = (system.y * b.x - system.z * b.y) / system.w;
            float dy = (system.x * b.y - system.z * b.x) / system.w;
            sFlow = flow - vec2(clamp(dy, -1.0, 1.0), clamp(dx, -1.0, 1.0));
        }
    }
    memoryBarrierShared();
    barrier();
    flow = sFlow;
"""

    /**
     * The sub-pixel part of each alternate's flow (the Wronski merge's alignment; Wronski et al. 2019, "Handheld Multi-Frame Super-Resolution", as
     * Jamy Lafenetre's implementation (MIT) does it): three Lucas–Kanade steps in the inverse compositional form (Baker and Matthews 2004) per finest
     * tile, starting from [ALIGN]'s whole-pixel shift. One 16 × 16 work group per tile, one invocation per tile pixel; [reference] and [alternate] are
     * the frames' padded grays blurred with σ = 1. The reference's gradients (central differences, one-sided at the plane's edges – NumPy's
     * `gradient`) and its Hessian are taken once at the tile's pixels clamped into the unpadded plane, each diagonal damped by what the sensor's noise
     * alone adds to it at the tile's mean level ([damping] × (S·level + O), Levenberg's damping: a step in proportion to the real structure whatever the
     * exposure – a fixed threshold on the determinant left most tiles of our under-exposed series whole-pixel – and none along a straight edge); each
     * step samples the alternate where the flow moves those pixels (bilinear, the edge repeated), sums the error against the gradients and moves the
     * flow by the solved step (at most a pixel per axis). Writes (flow y, flow x, 0, 0) at the tile, [row] rows down, like [ALIGN].
     *
     * GLSL ES 3.10 allows `barrier()` only outside any control flow in `main`, so each step is written out ([FLOW_STEP]) and the sums over the group
     * are taken by rows, then by one invocation.
     */
    const val FLOW_REFINE = HEAD + FLOW_REFINE_START + FLOW_STEP + FLOW_STEP + FLOW_STEP + """
    if (index == 0 && inside) imageStore(dst, ivec2(t.x, t.y + row), vec4(flow, 0.0, 0.0));
}
"""

    /**
     * Each alternate's flow with how much it varies around the tile (the Wronski merge's motion hint for the robustness): the largest difference of
     * either axis across the 3 × 3 neighbouring tiles of the same frame (fewer at the grid's edges). [flows] holds the frames one under another,
     * [tiles] rows each. Writes (flow y, flow x, variation, 0).
     */
    const val FLOW_SPAN = HEAD + GRID + """
layout(binding = 0) uniform sampler2D flows;
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 tiles;
uniform int frames;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= tiles.x || p.y >= tiles.y * frames) return;
    int top = p.y / tiles.y * tiles.y;
    vec2 high = vec2(-1e30);
    vec2 low = vec2(1e30);
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            ivec2 n = p + ivec2(dx, dy);
            if (n.x < 0 || n.x >= tiles.x || n.y < top || n.y >= top + tiles.y) continue;
            vec2 f = texelFetch(flows, n, 0).xy;
            high = max(high, f);
            low = min(low, f);
        }
    }
    vec2 span = high - low;
    imageStore(dst, p, vec4(texelFetch(flows, p, 0).xy, max(span.x, span.y), 0.0));
}
"""

    /**
     * The Bayer quad's four samples as the Wronski merge's guides take them: (red, first green, second green, blue) of quad [q] (clamped into the
     * plane – OpenCV's BORDER_REPLICATE) of frame [layer], black taken off and 0..1 by the range as [GRAY_PAD] does. [order] holds each color's 2 × 2
     * position (row by row) – red, the two greens in position order, blue.
     */
    private const val QUAD_SAMPLES = """
layout(binding = 0) uniform usampler2DArray raws;
uniform int layer;
uniform vec4 black;
uniform float range;
uniform ivec4 order;
uniform ivec2 quadSize;
vec4 quadAt(ivec2 q) {
    ivec2 base = clamp(q, ivec2(0), quadSize - 1) * 2;
    vec4 v;
    for (int k = 0; k < 4; k++) {
        int position = order[k];
        v[k] = (float(texelFetch(raws, ivec3(base + ivec2(position & 1, position >> 1), layer), 0).r) - black[position]) / range;
    }
    return v;
}
"""

    /**
     * A frame's guide for the Wronski merge's robustness (Lafenetre's implementation, MIT): per Bayer quad, the square roots' (variance-stabilized)
     * 3 × 3 mean weighted (1 2 1)² / 16 as YCoCg – green the two greens' sum – blended toward (½ Cg, 0, 0) where the two greens disagree
     * ([greenDiff] × their weighted difference, at most 1); and the local deviation (the 3 × 3 box's standard deviation summed over the colors, a
     * third of it), at least the greens' disagreement. Writes (Y, Cg, Co, deviation) in full floats: half floats moved the robustness by up to 0.035
     * on 1 % of the quads (the weight is steep in the distance).
     */
    const val WRONSKI_GUIDE = HEAD + GRID + QUAD_SAMPLES + """
layout(rgba32f, binding = 0) writeonly uniform highp image2D dst;
uniform float greenDiff;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= quadSize.x || p.y >= quadSize.y) return;
    float taps[3] = float[3](0.25, 0.5, 0.25);
    vec3 mean = vec3(0.0);
    vec3 m0 = vec3(0.0);
    vec3 m1 = vec3(0.0);
    float greens = 0.0;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            vec4 s = sqrt(max(quadAt(p + ivec2(dx, dy)), 0.0));
            vec3 rgb = vec3(s.x, s.y + s.z, s.w);
            float w = taps[dy + 1] * taps[dx + 1];
            mean += w * rgb;
            m0 += rgb;
            m1 += rgb * rgb;
            greens += w * abs(s.y - s.z);
        }
    }
    m0 /= 9.0;
    m1 /= 9.0;
    vec3 spread = m1 - m0 * m0;
    float deviation = max(sqrt(max(spread.r + spread.g + spread.b, 0.0)) / 3.0, greens);
    float y = 0.25 * (mean.r + mean.g + mean.b);
    float cg = 0.25 * (mean.g - mean.r - mean.b);
    float co = 0.5 * (mean.r - mean.b);
    float impact = min(1.0, greenDiff * greens);
    imageStore(dst, p, vec4(y * (1.0 - impact) + 0.5 * cg * impact, cg * (1.0 - impact), co * (1.0 - impact), deviation));
}
"""

    /**
     * An alternate's robustness for the Wronski merge (Lafenetre's implementation): per Bayer quad, the frame's flow and its variation (bilinear
     * between the tiles' centers – every [stride] quads –, held beyond), the alternate's guide where the flow moves the quad (bilinear, the edge
     * repeated) against the reference's: the color distance, each channel shrunk by its noise (Wiener: d² · d² / (d² + 2σ²)), over the lesser
     * deviation (at least the noise's); boosted [boost] times where the flow varies (≥ [minVariation]) and the picture has structure (deviation ≥
     * [structure] × the noise's); the weight 2^min(−distance · [rejectScale] + [rejectOffset], 0). The noise from the sensor's model at the
     * reference guide's (smoothed) level, as the square roots and the guide's mean carry it (Lafenetre reads his noise table by the guide's Y; a
     * single quad's samples gave dark quads their own noise as the level). Writes the weight before [WRONSKI_ERODE].
     */
    const val WRONSKI_ROBUSTNESS = HEAD + GRID + """
layout(binding = 0) uniform sampler2D referenceGuide;
layout(binding = 1) uniform sampler2D alternateGuide;
layout(binding = 2) uniform sampler2D flows;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 quadSize;
uniform ivec2 tiles;
uniform int row;
uniform int stride;
uniform float noiseS;
uniform float noiseO;
uniform float rejectScale;
uniform float rejectOffset;
uniform float boost;
uniform float structure;
uniform float minVariation;
vec4 guideAt(vec2 at) {
    vec2 corner = floor(at);
    vec2 f = at - corner;
    ivec2 c = ivec2(corner);
    ivec2 hi = quadSize - 1;
    vec4 top = mix(texelFetch(alternateGuide, clamp(c, ivec2(0), hi), 0), texelFetch(alternateGuide, clamp(c + ivec2(1, 0), ivec2(0), hi), 0), f.x);
    vec4 bottom = mix(texelFetch(alternateGuide, clamp(c + ivec2(0, 1), ivec2(0), hi), 0), texelFetch(alternateGuide, clamp(c + ivec2(1, 1), ivec2(0), hi), 0), f.x);
    return mix(top, bottom, f.y);
}
// The tiles' centers lie every stride quads from quad 0 ([Merge]'s TILE / 2 equals its PAD)
vec3 flowAt(ivec2 q) {
    vec2 t = clamp(vec2(q) / float(stride), vec2(0.0), vec2(tiles - 1));
    ivec2 c = ivec2(floor(t));
    ivec2 n = min(c + 1, tiles - 1);
    vec2 f = t - vec2(c);
    vec3 top = mix(texelFetch(flows, ivec2(c.x, c.y + row), 0).xyz, texelFetch(flows, ivec2(n.x, c.y + row), 0).xyz, f.x);
    vec3 bottom = mix(texelFetch(flows, ivec2(c.x, n.y + row), 0).xyz, texelFetch(flows, ivec2(n.x, n.y + row), 0).xyz, f.x);
    return mix(top, bottom, f.y);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= quadSize.x || p.y >= quadSize.y) return;
    vec3 flow = flowAt(p);
    vec4 moved = guideAt(vec2(p) + flow.yx);
    vec4 own = texelFetch(referenceGuide, p, 0);
    float level = max(own.x, 0.0) * max(own.x, 0.0);
    float v = max(noiseS * level + noiseO, 0.0) / (4.0 * max(level, 1e-4));
    // The guide's mean weights' squared sum (0.140625) through Y, Cg (a sixteenth of 4v each) and Co (a quarter of 2v)
    vec3 noise = 0.140625 * vec3(0.25 * v, 0.25 * v, 0.5 * v);
    float noiseDeviation = sqrt(4.0 * v) / 3.0 * sqrt(8.0 / 9.0);
    float deviation = max(min(own.w, moved.w), noiseDeviation);
    vec3 d2 = (own.rgb - moved.rgb) * (own.rgb - moved.rgb);
    d2 = d2 * d2 / max(d2 + 2.0 * noise, vec3(1e-30));
    float boosted = flow.z >= minVariation && deviation >= structure * noiseDeviation ? boost : 1.0;
    float apart = (d2.x + d2.y + d2.z) / max(deviation * deviation, 1e-30);
    imageStore(dst, p, vec4(exp2(min(-apart * rejectScale * boosted + rejectOffset, 0.0))));
}
"""

    /** The robustness' 5 × 5 minimum (the paper's erosion: a rejected place spreads), the edge repeated, into the frames' stack [row] rows down. */
    const val WRONSKI_ERODE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D weights;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform int row;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    float least = 1e30;
    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) least = min(least, texelFetch(weights, clamp(p + ivec2(dx, dy), ivec2(0), size - 1), 0).r);
    }
    imageStore(dst, ivec2(p.x, p.y + row), vec4(least));
}
"""

    /**
     * The Wronski merge's kernel per Bayer quad of the reference (Lafenetre's implementation, steerable kernels): the structure tensor of the square
     * roots' luma from its diagonal differences over the quad's 2 × 2 neighbourhoods, its dominant direction and coherence; the strength (the first
     * eigenvalue's root, noise-shrunk by the luma's variance; at least the greens' noise-shrunk disagreement) chooses between the detail kernel
     * ([sigma] wide, shrunk [shrink] times across a coherent edge, stretched [stretch] times along it) and the wide one of flat places ([denoise] ×
     * [sigma]) between [flatBelow] and [flatBelow] + [flatSpan]. Writes the precision matrix (xx, yy, xy, 0) in full-size pixels.
     */
    const val WRONSKI_PRECISION = HEAD + GRID + QUAD_SAMPLES + """
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform float noiseS;
uniform float noiseO;
uniform float sigma;
uniform float denoise;
uniform float flatBelow;
uniform float flatSpan;
uniform float stretch;
uniform float shrink;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= quadSize.x || p.y >= quadSize.y) return;
    float luma[9];
    float taps[3] = float[3](0.25, 0.5, 0.25);
    float meanLuma = 0.0;
    float greens = 0.0;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            vec4 s = sqrt(max(quadAt(p + ivec2(dx, dy)), 0.0));
            float l = 0.25 * (s.x + s.y + s.z + s.w);
            luma[(dy + 1) * 3 + dx + 1] = l;
            float w = taps[dy + 1] * taps[dx + 1];
            meanLuma += w * l;
            greens += w * abs(s.y - s.z);
        }
    }
    float nene = 0.0;
    float sese = 0.0;
    float nese = 0.0;
    for (int y = 0; y <= 1; y++) {
        for (int x = 0; x <= 1; x++) {
            // luma[(dy + 1) * 3 + dx + 1] is the luma dy rows and dx columns away
            float ne = luma[y * 3 + x + 1] - luma[(y + 1) * 3 + x];
            float se = luma[(y + 1) * 3 + x + 1] - luma[y * 3 + x];
            nene += ne * ne;
            sese += se * se;
            nese += se * ne;
        }
    }
    nene /= 8.0;
    sese /= 8.0;
    nese /= 8.0;
    float trace = nene + sese;
    float txx = 0.5 * trace + nese;
    float tyy = 0.5 * trace - nese;
    float txy = 0.5 * (sese - nene);
    float level = meanLuma * meanLuma;
    float v = max(noiseS * level + noiseO, 0.0) / (4.0 * max(level, 1e-4));
    float lumaNoise = v / 4.0;
    greens = greens > 0.0 ? greens * greens / (greens + 2.0 * v) : 0.0;
    float delta = txx - tyy;
    float gap = length(vec2(delta, 2.0 * txy));
    float l1 = max(0.0, 0.5 * (txx + tyy + gap));
    float l2 = max(0.0, 0.5 * (txx + tyy - gap));
    vec2 e = delta >= 0.0 ? vec2(gap + delta, 2.0 * txy) : vec2(2.0 * txy, gap - delta);
    float norm = length(e);
    e = norm > 0.0 ? e / max(norm, 1e-30) : vec2(1.0, 0.0);
    float s1 = sqrt(l1);
    float s2 = sqrt(l2);
    float coherence = (s1 - s2) / (s1 + s2 + 1e-6);
    l1 = l1 > 0.0 ? l1 * l1 / (l1 + lumaNoise) : 0.0;
    float strength = max(sqrt(l1), greens);
    float base = 1.0 / sigma;
    float flatK = 1.0 / (sigma * denoise);
    float blur = clamp(1.0 - (strength - flatBelow) / flatSpan, 0.0, 1.0);
    float k1 = base + (shrink / sigma - base) * min(coherence, 5.0 * strength);
    k1 = k1 + (flatK - k1) * blur;
    float k2 = base + (1.0 / (stretch * sigma) - base) * coherence;
    k2 = k2 + (flatK - k2) * coherence;
    vec2 e2 = vec2(-e.y, e.x);
    float a = k1 * k1;
    float b = k2 * k2;
    imageStore(dst, p, vec4(a * e.x * e.x + b * e2.x * e2.x, a * e.y * e.y + b * e2.y * e2.y, a * e.x * e.y + b * e2.x * e2.y, 0.0));
}
"""

    /**
     * A frame's mosaic as the Wronski merge gathers it, [PREPARE]'s per sample (lens shading, balance, clipped to white only near saturated samples)
     * straight from the raw samples of frame [layer], one Bayer quad per texel – its four 2 × 2 positions row by row in the channels – in half floats
     * (a relative step of 1/2048, far below the sensor's noise), into the frames' stack [row] rows down.
     */
    const val WRONSKI_PREPARE = HEAD + GRID + PREPARE_UNIFORMS + SHADING_GAIN + """
layout(binding = 0) uniform usampler2DArray raws;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform int layer;
uniform vec4 black;
uniform float range;
uniform int row;
float sampleAt(ivec2 p) {
    p = clamp(p, ivec2(0), size - 1);
    return (float(texelFetch(raws, ivec3(p, layer), 0).r) - black[(p.y & 1) * 2 + (p.x & 1)]) / range;
}
void main() {
    ivec2 q = ivec2(gl_GlobalInvocationID.xy);
    if (q.x >= size.x / 2 || q.y >= size.y / 2) return;
    // The quad's 4 × 4 neighbourhood: every 3 × 3 the four samples need
    float v[16];
    for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) v[y * 4 + x] = sampleAt(q * 2 + ivec2(x - 1, y - 1));
    float smallest = min(balance.r, min(balance.g, balance.b));
    vec4 out4;
    for (int position = 0; position < 4; position++) {
        int px = position & 1;
        int py = position >> 1;
        ivec2 p = q * 2 + ivec2(px, py);
        float gain = hasShading != 0 ? gainAt(position, p) : 1.0;
        float own = balance[cfa[position]];
        float near = 0.0;
        for (int dy = 0; dy < 3; dy++) for (int dx = 0; dx < 3; dx++) near = max(near, v[(py + dy) * 4 + px + dx]);
        float white = smoothstep(SAT_FROM, SAT_FULL, near);
        out4[position] = min(v[(py + 1) * 4 + px + 1] * gain * own, gain * mix(own, smallest, white));
    }
    imageStore(dst, ivec2(q.x, q.y + row), out4);
}
"""

    /**
     * The median of a 5 × 5 neighborhood of two values at once ([FLAT_OFF], [WIDE_COLOR_FIRST], [WIDE_COLOR]): v[0..24] the samples, v[25..31] padding
     * (three below everything, four above), the median at v[15] after Batcher's odd-even merge sort of 32 cut to what reaches it – 126 exchanges,
     * checked on every one of the 2²⁵ zero-one inputs (the zero-one principle) and against NumPy's median.
     */
    private const val MEDIAN25 = """
void order(inout vec2 a, inout vec2 b) {
    vec2 low = min(a, b);
    b = max(a, b);
    a = low;
}
vec2 median25(vec2 v[32]) {
    for (int i = 25; i < 28; i++) v[i] = vec2(-1e30);
    for (int i = 28; i < 32; i++) v[i] = vec2(1e30);
    order(v[0], v[1]);
    order(v[2], v[3]);
    order(v[0], v[2]);
    order(v[1], v[3]);
    order(v[1], v[2]);
    order(v[4], v[5]);
    order(v[6], v[7]);
    order(v[4], v[6]);
    order(v[5], v[7]);
    order(v[5], v[6]);
    order(v[0], v[4]);
    order(v[2], v[6]);
    order(v[2], v[4]);
    order(v[1], v[5]);
    order(v[3], v[7]);
    order(v[3], v[5]);
    order(v[1], v[2]);
    order(v[3], v[4]);
    order(v[5], v[6]);
    order(v[8], v[9]);
    order(v[10], v[11]);
    order(v[8], v[10]);
    order(v[9], v[11]);
    order(v[9], v[10]);
    order(v[12], v[13]);
    order(v[14], v[15]);
    order(v[12], v[14]);
    order(v[13], v[15]);
    order(v[13], v[14]);
    order(v[8], v[12]);
    order(v[10], v[14]);
    order(v[10], v[12]);
    order(v[9], v[13]);
    order(v[11], v[15]);
    order(v[11], v[13]);
    order(v[9], v[10]);
    order(v[11], v[12]);
    order(v[13], v[14]);
    order(v[0], v[8]);
    order(v[4], v[12]);
    order(v[4], v[8]);
    order(v[2], v[10]);
    order(v[6], v[14]);
    order(v[6], v[10]);
    order(v[2], v[4]);
    order(v[6], v[8]);
    order(v[10], v[12]);
    order(v[1], v[9]);
    order(v[5], v[13]);
    order(v[5], v[9]);
    order(v[3], v[11]);
    order(v[7], v[15]);
    order(v[7], v[11]);
    order(v[3], v[5]);
    order(v[7], v[9]);
    order(v[11], v[13]);
    order(v[1], v[2]);
    order(v[3], v[4]);
    order(v[5], v[6]);
    order(v[7], v[8]);
    order(v[9], v[10]);
    order(v[11], v[12]);
    order(v[13], v[14]);
    order(v[16], v[17]);
    order(v[18], v[19]);
    order(v[16], v[18]);
    order(v[17], v[19]);
    order(v[17], v[18]);
    order(v[20], v[21]);
    order(v[22], v[23]);
    order(v[20], v[22]);
    order(v[21], v[23]);
    order(v[21], v[22]);
    order(v[16], v[20]);
    order(v[18], v[22]);
    order(v[18], v[20]);
    order(v[17], v[21]);
    order(v[19], v[23]);
    order(v[19], v[21]);
    order(v[17], v[18]);
    order(v[19], v[20]);
    order(v[21], v[22]);
    order(v[24], v[25]);
    order(v[25], v[27]);
    order(v[16], v[24]);
    order(v[20], v[24]);
    order(v[18], v[26]);
    order(v[22], v[26]);
    order(v[22], v[24]);
    order(v[17], v[25]);
    order(v[21], v[25]);
    order(v[19], v[27]);
    order(v[23], v[27]);
    order(v[19], v[21]);
    order(v[23], v[25]);
    order(v[19], v[20]);
    order(v[21], v[22]);
    order(v[23], v[24]);
    order(v[25], v[26]);
    order(v[0], v[16]);
    order(v[8], v[24]);
    order(v[8], v[16]);
    order(v[4], v[20]);
    order(v[12], v[20]);
    order(v[12], v[16]);
    order(v[2], v[18]);
    order(v[10], v[26]);
    order(v[10], v[18]);
    order(v[6], v[22]);
    order(v[14], v[22]);
    order(v[14], v[18]);
    order(v[14], v[16]);
    order(v[1], v[17]);
    order(v[9], v[25]);
    order(v[9], v[17]);
    order(v[5], v[21]);
    order(v[13], v[21]);
    order(v[13], v[17]);
    order(v[3], v[19]);
    order(v[11], v[27]);
    order(v[11], v[19]);
    order(v[7], v[23]);
    order(v[15], v[23]);
    order(v[15], v[19]);
    order(v[15], v[17]);
    order(v[15], v[16]);
    return v[15];
}
"""

    /** The merge's colors as two log ratios (log R/G, log B/G), each channel held at the floor (2⁻¹⁴) – [FALSE_COLOR]'s and the wide median's. */
    private const val COLOR_OF = """
const float FLOOR = 6.103515625e-05;
vec2 colorOf(vec3 c) {
    c = max(c, vec3(FLOOR));
    return vec2(log(c.r / c.g), log(c.b / c.g));
}
vec4 withColor(float y, vec2 m, float alpha) {
    float g = y / (LUMA.r * exp(m.x) + LUMA.g + LUMA.b * exp(m.y));
    return vec4(g * exp(m.x), g, g * exp(m.y), alpha);
}
"""

    /**
     * The lens shading map for the noise ([FLAT_OFF], [WIDE_COLOR]: always sampler 1) and the picture's [size], which [SHADING_GAIN] reads; and
     * the sensor's noise profile.
     */
    private const val SHADE_UNIFORMS = """
layout(binding = 1) uniform sampler2D shading;
uniform int hasShading;
uniform ivec2 mapSize;
uniform ivec2 size;
uniform float noiseS;
uniform float noiseO;
"""

    /**
     * A pixel's lens shading gain (the mean of its four 2 × 2 positions') and the variance of its shaded level: the gain multiplied the raw sample
     * and its noise, which the sensor's profile at the shaded level doesn't say – up to 3.6 at the corners, where the noise had been taken as
     * 1.9–3.6 times smaller (6 Dec 2026: the borders kept their noise and color specks).
     */
    private const val SHADE_AT = """
float shadeAt(ivec2 p) {
    if (hasShading == 0) return 1.0;
    return 0.25 * (gainAt(0, p) + gainAt(1, p) + gainAt(2, p) + gainAt(3, p));
}
float varianceAt(float level, float shade) {
    return max(shade * noiseS * level + shade * shade * noiseO, 0.0);
}
"""

    /**
     * A single frame's alpha as the merge's (6 Dec 2026): [frames] scaled so that [TONE_OUT]'s noise profile at the level gives the shaded variance
     * ([SHADE_AT]) – the borders' noise counted with the lens shading's gain on every path, as the prototype's development.
     */
    const val SHADE_ALPHA = HEAD + GRID + SHADE_UNIFORMS + SHADING_GAIN + SHADE_AT + """
layout(binding = 0) uniform sampler2D src;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform float frames;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec4 own = texelFetch(src, p, 0);
    float level = max(dot(own.rgb, LUMA), 1e-5);
    float plain = max(noiseS * level + noiseO, 1e-20);
    imageStore(dst, p, vec4(own.rgb, max(frames, 1.0) * plain / max(varianceAt(level, shadeAt(p)), 1e-20)));
}
"""

    /**
     * The chroma noise's blobs (6 Dec 2026, the owner: yellowish "peas" on a dark floor – the merge leaves blobs of color 2–3 pixels across that the
     * 3 × 3 median keeps): where the luminance is flat, their colors take a 5 × 5 median twice. First how far each pixel's log luminance lies from its
     * 5 × 5 median, in its noise's standard deviations (the sensor's [noiseS]·level + [noiseO] over the frames averaged, the alpha); a blob of color
     * with no step of light is noise, real small colored things have one. The prototype's `falsecolor.suppress` "m3x2f".
     */
    const val FLAT_OFF = HEAD + GRID + MEDIAN25 + SHADE_UNIFORMS + SHADING_GAIN + SHADE_AT + """
layout(binding = 0) uniform sampler2D src;
layout(r32f, binding = 0) writeonly uniform highp image2D dst;
float logLevel(ivec2 q) {
    return log(max(dot(texelFetch(src, clamp(q, ivec2(0), size - 1), 0).rgb, LUMA), 1e-5));
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec2 v[32];
    for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) v[(dy + 2) * 5 + dx + 2] = vec2(logLevel(p + ivec2(dx, dy)));
    vec4 own = texelFetch(src, p, 0);
    float level = max(dot(own.rgb, LUMA), 1e-5);
    float sigma = max(sqrt(varianceAt(level, shadeAt(p)) / max(own.a, 1.0)) / level, 1e-6);
    imageStore(dst, p, vec4(abs(log(level) - median25(v).x) / sigma));
}
"""

    /** [FLAT_OFF]'s wide colors, first pass: each pixel's 5 × 5 median of the log ratios, packed as two half floats. */
    const val WIDE_COLOR_FIRST = HEAD + GRID + MEDIAN25 + COLOR_OF + """
layout(binding = 0) uniform sampler2D src;
layout(r32ui, binding = 0) writeonly uniform highp uimage2D dst;
uniform ivec2 size;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec2 v[32];
    for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
        v[(dy + 2) * 5 + dx + 2] = colorOf(texelFetch(src, clamp(p + ivec2(dx, dy), ivec2(0), size - 1), 0).rgb);
    }
    imageStore(dst, p, uvec4(packHalf2x16(median25(v))));
}
"""

    /**
     * [FLAT_OFF]'s wide colors, second pass and the blend: the first pass' 5 × 5 median again, mixed into the pixel's own colors by how flat the light is
     * around it (the largest [FLAT_OFF] over 3 × 3: under [flatLow] deviations fully, over [flatHigh] not at all); the luminance and the alpha kept.
     */
    const val WIDE_COLOR = HEAD + GRID + MEDIAN25 + COLOR_OF + SHADE_UNIFORMS + SHADING_GAIN + SHADE_AT + """
layout(binding = 0) uniform highp usampler2D wide;
layout(binding = 2) uniform sampler2D src;
layout(binding = 3) uniform sampler2D off;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform float flatLow;
uniform float flatHigh;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec2 v[32];
    float far = 0.0;
    for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
        ivec2 q = clamp(p + ivec2(dx, dy), ivec2(0), size - 1);
        v[(dy + 2) * 5 + dx + 2] = unpackHalf2x16(texelFetch(wide, q, 0).r);
        if (abs(dx) <= 1 && abs(dy) <= 1) far = max(far, texelFetch(off, q, 0).r);
    }
    vec4 own = texelFetch(src, p, 0);
    vec2 narrow = colorOf(own.rgb);
    float flatness = clamp((flatHigh - far) / (flatHigh - flatLow), 0.0, 1.0);
    vec2 m = narrow + flatness * (median25(v) - narrow);
    // The frames averaged, as TONE_OUT (after the warp, without the shading map) reads the noise from them: scaled so its profile at the level
    // gives the shaded variance
    float level = max(dot(own.rgb, LUMA), 1e-5);
    float plain = max(noiseS * level + noiseO, 1e-20);
    float averaged = max(own.a, 1.0) * plain / max(varianceAt(level, shadeAt(p)), 1e-20);
    imageStore(dst, p, withColor(dot(own.rgb, LUMA), m, averaged));
}
"""

    /**
     * False color at fine edges (6 Dec 2026: green, yellow and magenta between a window's white frame and its dark pane – the merge's demosaicing gives
     * structures of 1–2 pixels colors they don't have; the lens' lateral color is under 0.1 px): each pixel's log(R/G) and log(B/G) replaced by their
     * 3 × 3 median (the edges held; Devillard's network of 19 exchanges on both at once), its luminance and alpha (the frames averaged) kept – run twice,
     * as dcraw's and RawTherapee's suppression; the prototype's `falsecolor.suppress` "m3x2".
     */
    const val FALSE_COLOR = HEAD + GRID + COLOR_OF + """
layout(binding = 0) uniform sampler2D src;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
void order(inout vec2 a, inout vec2 b) {
    vec2 low = min(a, b);
    b = max(a, b);
    a = low;
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    vec2 v[9];
    for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
        v[(dy + 1) * 3 + dx + 1] = colorOf(texelFetch(src, clamp(p + ivec2(dx, dy), ivec2(0), size - 1), 0).rgb);
    }
    order(v[1], v[2]); order(v[4], v[5]); order(v[7], v[8]);
    order(v[0], v[1]); order(v[3], v[4]); order(v[6], v[7]);
    order(v[1], v[2]); order(v[4], v[5]); order(v[7], v[8]);
    order(v[0], v[3]); order(v[5], v[8]); order(v[4], v[7]);
    order(v[3], v[6]); order(v[1], v[4]); order(v[2], v[5]);
    order(v[4], v[7]); order(v[4], v[2]); order(v[6], v[4]);
    order(v[4], v[2]);
    vec4 own = texelFetch(src, p, 0);
    // The luminance as it is (black stays black); the floor only for the color ratios
    imageStore(dst, p, withColor(dot(own.rgb, LUMA), v[4], own.a));
}
"""

    /**
     * The Wronski merge's gathering (Wronski et al. 2019; as Lafenetre's implementation and the prototype's `merge`): each output pixel's color from
     * the Bayer samples of every frame – each frame moved by its flow (the tiles' flows bilinear at the pixel's quad, in full-size pixels), the 3 × 3
     * samples nearest the moved pixel weighted by the reference's kernel at the pixel (its precision matrix bilinear between the quads; on the
     * reference [fallback] times wider where the frames together averaged less than [frameT]) times the frame's robustness there – then the color
     * matrix. Writes (sRGB-primaries linear RGB, the frames' worth averaged): the averaged count rides along through [WARP] to the noise map.
     * [frames] at most 16; [prepared] holds every frame ([WRONSKI_PREPARE]), [weights] and [flows] the alternates in their order (the frames but
     * [reference]).
     */
    const val WRONSKI_ACCUMULATE = HEAD + GRID + """
layout(binding = 0) uniform sampler2D prepared;
layout(binding = 1) uniform sampler2D weights;
layout(binding = 2) uniform sampler2D flows;
layout(binding = 3) uniform sampler2D kernels;
layout(rgba16f, binding = 0) writeonly uniform highp image2D dst;
uniform ivec2 size;
uniform ivec2 tiles;
uniform int stride;
uniform int frames;
uniform int reference;
uniform ivec4 cfa;
uniform mat3 matrix;
uniform float frameT;
uniform float fallback;
// A quad texture's value at quad coordinates [at] (bilinear, the edge repeated) in the block of [quads] from row [top] on
vec4 quadAt(sampler2D t, vec2 at, int top, ivec2 quads) {
    vec2 corner = floor(at);
    vec2 f = at - corner;
    ivec2 c = ivec2(corner);
    ivec2 a = clamp(c, ivec2(0), quads - 1);
    ivec2 b = clamp(c + 1, ivec2(0), quads - 1);
    vec4 upper = mix(texelFetch(t, ivec2(a.x, a.y + top), 0), texelFetch(t, ivec2(b.x, a.y + top), 0), f.x);
    vec4 lower = mix(texelFetch(t, ivec2(a.x, b.y + top), 0), texelFetch(t, ivec2(b.x, b.y + top), 0), f.x);
    return mix(upper, lower, f.y);
}
// The tiles' centers lie every stride quads from quad 0 ([Merge]'s TILE / 2 equals its PAD)
vec2 flowAt(vec2 at, int row) {
    vec2 t = clamp(at / float(stride), vec2(0.0), vec2(tiles - 1));
    ivec2 c = ivec2(floor(t));
    ivec2 n = min(c + 1, tiles - 1);
    vec2 f = t - vec2(c);
    vec2 upper = mix(texelFetch(flows, ivec2(c.x, c.y + row), 0).xy, texelFetch(flows, ivec2(n.x, c.y + row), 0).xy, f.x);
    vec2 lower = mix(texelFetch(flows, ivec2(c.x, n.y + row), 0).xy, texelFetch(flows, ivec2(n.x, n.y + row), 0).xy, f.x);
    return mix(upper, lower, f.y);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= size.x || p.y >= size.y) return;
    ivec2 quads = size / 2;
    // Quad centers lie half a pixel inside each 2 × 2 block
    vec2 at = (vec2(p) - 0.5) / 2.0;
    vec3 kernel = quadAt(kernels, at, 0, quads).xyz;
    float robust[16];
    float averaged = 1.0;
    for (int f = 0; f < frames; f++) {
        if (f == reference) continue;
        int a = f < reference ? f : f - 1;
        robust[f] = quadAt(weights, at, a * quads.y, quads).r;
        averaged += robust[f];
    }
    vec3 num = vec3(0.0);
    vec3 den = vec3(0.0);
    for (int f = 0; f < frames; f++) {
        vec2 moved = vec2(p);
        float r = 1.0;
        vec3 k = kernel;
        if (f == reference) {
            if (averaged < frameT) k /= fallback;
        } else {
            int a = f < reference ? f : f - 1;
            moved += 2.0 * flowAt(at, a * tiles.y).yx;
            r = robust[f];
        }
        ivec2 c = ivec2(roundEven(moved));
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                ivec2 s = c + ivec2(dx, dy);
                if (s.x < 0 || s.y < 0 || s.x >= size.x || s.y >= size.y) continue;
                vec2 d = vec2(s) - moved;
                float q = k.x * d.x * d.x + k.y * d.y * d.y + 2.0 * k.z * d.x * d.y;
                float w = r * exp(-0.5 * max(q, 0.0));
                int position = (s.y & 1) * 2 + (s.x & 1);
                int channel = cfa[position];
                num[channel] += w * texelFetch(prepared, ivec2(s.x >> 1, (s.y >> 1) + f * quads.y), 0)[position];
                den[channel] += w;
            }
        }
    }
    // A sharp kernel across an edge leaves a color of a still series weights near 1e-17 – still a color, not a hole (full floats down to 1e-38)
    vec3 rgb = num / max(den, vec3(1e-30));
    imageStore(dst, p, vec4(max(matrix * rgb, vec3(0.0)), averaged));
}
"""
}

package dev.hizpo.launcher;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

import com.google.android.filament.Engine;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.android.TextureHelper;

import java.util.List;
import java.util.Locale;

/** Draws the Swedish 520x110 mm number plate to a Filament Texture. */
final class PlateRenderer {
    static final int W = 520, H = 110;
    static final int PX_PER_MM = 2;
    static final float CAP = 77f, STROKE = 11f, GAP = 16f, SPACE = 80f;
    static final float ROOM = W - 49f - 28f;
    static final float EU_STRIP_W = 49f;
    static final float FIELD_RIGHT = 517f;
    static final String DEFAULT_PLATE = "206 CC";

    static final int COLOR_SURROUND = 0xff0d0d0f;
    static final int COLOR_PLATE = 0xffeceeee;
    static final int COLOR_EU_BLUE = 0xff0a4fb4;
    static final int COLOR_STAR = 0xffffd21a;
    static final int COLOR_RIM_SHADE = 0xff9ea2a6;
    static final int COLOR_RIM_LIGHT = 0xffffffff;
    static final int COLOR_RIM_FACE = 0xffe4e6e7;
    static final int COLOR_TEXT = 0xff17181a;

    static final int MARK_NONE = 0;
    static final int MARK_RING = 1;
    static final int MARK_DOTS = 2;

    static final int STAR_COUNT = 12;
    static final int STAR_POINTS = 10;
    static final float STAR_RING_CX = 26f, STAR_RING_CY = 33f, STAR_RING_R = 13.5f;
    static final float STAR_R_OUTER = 2.9f, STAR_R_INNER = 1.15f;

    static final float S_OFFSET_X = 19.5f, S_OFFSET_Y = 66f;
    static final float S_SCALE_X = 14f / 45f, S_SCALE_Y = 20f / CAP;
    static final float S_STROKE = 14f;

    private static final int MAX_LEN = 8;
    private static final int[] GLYPH_WIDTHS = new int[128];

    static {
        GLYPH_WIDTHS['0'] = 44;
        GLYPH_WIDTHS['1'] = 28;
        GLYPH_WIDTHS['2'] = 46;
        GLYPH_WIDTHS['3'] = 45;
        GLYPH_WIDTHS['4'] = 47;
        GLYPH_WIDTHS['5'] = 45;
        GLYPH_WIDTHS['6'] = 46;
        GLYPH_WIDTHS['7'] = 45;
        GLYPH_WIDTHS['8'] = 45;
        GLYPH_WIDTHS['9'] = 46;
        GLYPH_WIDTHS['A'] = 49;
        GLYPH_WIDTHS['B'] = 45;
        GLYPH_WIDTHS['C'] = 45;
        GLYPH_WIDTHS['D'] = 46;
        GLYPH_WIDTHS['E'] = 40;
        GLYPH_WIDTHS['F'] = 39;
        GLYPH_WIDTHS['G'] = 46;
        GLYPH_WIDTHS['H'] = 44;
        GLYPH_WIDTHS['I'] = 11;
        GLYPH_WIDTHS['J'] = 38;
        GLYPH_WIDTHS['K'] = 45;
        GLYPH_WIDTHS['L'] = 34;
        GLYPH_WIDTHS['M'] = 52;
        GLYPH_WIDTHS['N'] = 45;
        GLYPH_WIDTHS['O'] = 47;
        GLYPH_WIDTHS['P'] = 43;
        GLYPH_WIDTHS['Q'] = 47;
        GLYPH_WIDTHS['R'] = 45;
        GLYPH_WIDTHS['S'] = 45;
        GLYPH_WIDTHS['T'] = 42;
        GLYPH_WIDTHS['U'] = 45;
        GLYPH_WIDTHS['V'] = 46;
        GLYPH_WIDTHS['W'] = 58;
        GLYPH_WIDTHS['X'] = 45;
        GLYPH_WIDTHS['Y'] = 46;
        GLYPH_WIDTHS['Z'] = 42;
        GLYPH_WIDTHS['-'] = 26;
    }

    static final class RimPass {
        final int color;
        final float dx, dy;

        RimPass(int color, float dx, float dy) {
            this.color = color;
            this.dx = dx;
            this.dy = dy;
        }
    }

    static final RimPass[] RIM_PASSES = buildRimPasses();

    private static RimPass[] buildRimPasses() {
        RimPass[] passes = new RimPass[25];
        int idx = 0;
        int[] rimColors = {COLOR_RIM_SHADE, COLOR_RIM_LIGHT, COLOR_RIM_FACE};
        float[] rimDys = {0.9f, -0.7f, 0f};
        for (int r = 0; r < rimColors.length; r++) {
            for (int a = 0; a < 8; a++) {
                double rad = a * Math.PI / 4.0;
                passes[idx++] = new RimPass(
                        rimColors[r],
                        (float) (0.9 * Math.cos(rad)),
                        (float) (0.9 * Math.sin(rad) + rimDys[r]));
            }
        }
        passes[idx] = new RimPass(COLOR_TEXT, 0f, 0f);
        return passes;
    }

    static final class Layout {
        final String text;
        final int count;
        final char[] chars;
        final char[] baseChars;
        final int[] marks;
        final int[] widths;
        final float[] xOffsets;
        final float totalWidth;
        final float squeeze;
        final float originX;
        final float originY;

        private Layout(String text, int count, char[] chars, char[] baseChars, int[] marks,
                       int[] widths, float[] xOffsets, float totalWidth, float squeeze,
                       float originX, float originY) {
            this.text = text;
            this.count = count;
            this.chars = chars;
            this.baseChars = baseChars;
            this.marks = marks;
            this.widths = widths;
            this.xOffsets = xOffsets;
            this.totalWidth = totalWidth;
            this.squeeze = squeeze;
            this.originX = originX;
            this.originY = originY;
        }

        static Layout compute(String rawText) {
            String text = format(rawText);
            int n = text.length();
            char[] chars = new char[n];
            char[] baseChars = new char[n];
            int[] marks = new int[n];
            int[] widths = new int[n];
            float[] xOffsets = new float[n];
            float total = 0f;
            for (int i = 0; i < n; i++) {
                char ch = text.charAt(i);
                chars[i] = ch;
                if (ch == ' ') {
                    baseChars[i] = ' ';
                    marks[i] = MARK_NONE;
                    widths[i] = 0;
                    xOffsets[i] = total;
                    total += SPACE;
                } else {
                    char base = baseGlyph(ch);
                    int w = glyphWidth(base);
                    baseChars[i] = base;
                    marks[i] = markType(ch);
                    widths[i] = w;
                    if (i > 0 && chars[i - 1] != ' ') {
                        total += GAP;
                    }
                    xOffsets[i] = total;
                    total += w;
                }
            }
            float squeeze = total > 0f ? Math.min(1f, ROOM / total) : 1f;
            float originX = EU_STRIP_W + (FIELD_RIGHT - EU_STRIP_W - total * squeeze) * 0.5f;
            float originY = (H - CAP) * 0.5f;
            return new Layout(text, n, chars, baseChars, marks, widths, xOffsets,
                    total, squeeze, originX, originY);
        }
    }

    /** Matches plate.js plateText(), preserving launcher's non-empty default ("206 CC"). */
    static String format(String text) {
        if (text == null) return DEFAULT_PLATE;
        String upper = text.toUpperCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(upper.length());
        boolean pendingSpace = true; // skips leading whitespace
        for (int i = 0, len = upper.length(); i < len; i++) {
            char c = upper.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\uFEFF') {
                pendingSpace = true;
            } else {
                if (pendingSpace && sb.length() > 0) {
                    sb.append(' ');
                }
                pendingSpace = false;
                if (isSupportedChar(c)) {
                    sb.append(c);
                }
            }
        }
        int start = 0;
        int end = sb.length();
        while (start < end && sb.charAt(start) == ' ') start++;
        while (end > start && sb.charAt(end - 1) == ' ') end--;
        if (end - start > MAX_LEN) end = start + MAX_LEN;
        String t = sb.substring(start, end);
        if (isSwedishReg(t)) return t.substring(0, 3) + " " + t.substring(3);
        return t.isEmpty() ? DEFAULT_PLATE : t;
    }

    static boolean isSupportedChar(char c) {
        return (c < 128 && GLYPH_WIDTHS[c] > 0) || c == 'Å' || c == 'Ä' || c == 'Ö';
    }

    static char baseGlyph(char c) {
        if (c == 'Å' || c == 'Ä') return 'A';
        if (c == 'Ö') return 'O';
        return c;
    }

    static int markType(char c) {
        if (c == 'Å') return MARK_RING;
        if (c == 'Ä' || c == 'Ö') return MARK_DOTS;
        return MARK_NONE;
    }

    static int glyphWidth(char c) {
        char base = baseGlyph(c);
        return base < 128 && GLYPH_WIDTHS[base] > 0 ? GLYPH_WIDTHS[base] : -1;
    }

    private static boolean isSwedishReg(String t) {
        if (t.length() != 6) return false;
        for (int i = 0; i < 3; i++) {
            char c = t.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || c == 'Å' || c == 'Ä' || c == 'Ö')) return false;
        }
        for (int i = 3; i < 5; i++) {
            char c = t.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        char last = t.charAt(5);
        return (last >= '0' && last <= '9') || (last >= 'A' && last <= 'Z');
    }

    static void starVertex(int starIndex, int vertexIndex, float[] outXy) {
        double a = starIndex * Math.PI / 6.0;
        double cx = STAR_RING_CX + STAR_RING_R * Math.sin(a);
        double cy = STAR_RING_CY - STAR_RING_R * Math.cos(a);
        double r = (vertexIndex % 2 != 0) ? STAR_R_INNER : STAR_R_OUTER;
        double b = vertexIndex * Math.PI / 5.0;
        outXy[0] = (float) (cx + r * Math.sin(b));
        outXy[1] = (float) (cy - r * Math.cos(b));
    }

    static Texture upload(Engine engine, List<MaterialInstance> mats, Texture existing, Bitmap bmp) {
        Texture tex = existing != null ? existing : new Texture.Builder()
                .width(W * PX_PER_MM).height(H * PX_PER_MM).levels(0xff)
                .usage(Texture.Usage.DEFAULT | Texture.Usage.GEN_MIPMAPPABLE)
                .sampler(Texture.Sampler.SAMPLER_2D)
                .format(Texture.InternalFormat.SRGB8_A8)
                .build(engine);
        TextureHelper.setBitmap(engine, tex, 0, bmp);
        bmp.recycle();
        tex.generateMipmaps(engine);

        TextureSampler sampler = new TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR, TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.CLAMP_TO_EDGE);
        sampler.setAnisotropy(8f);
        if (mats != null) {
            for (int i = 0, n = mats.size(); i < n; i++) {
                MaterialInstance mat = mats.get(i);
                if (mat != null) mat.setParameter("baseColorMap", tex, sampler);
            }
        }
        return tex;
    }

    static Bitmap renderBitmap(String rawText) {
        Bitmap bmp = Bitmap.createBitmap(W * PX_PER_MM, H * PX_PER_MM, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.scale(PX_PER_MM, PX_PER_MM);
        drawPlate(c, rawText);
        return bmp;
    }

    /** Draws the full plate in 520x110 mm coordinates (caller scales Canvas as desired). */
    static void drawPlate(Canvas c, String rawText) {
        Layout layout = Layout.compute(rawText);
        Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setStyle(Paint.Style.FILL);
        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);

        fillPaint.setColor(COLOR_SURROUND);
        c.drawRect(0f, 0f, W, H, fillPaint);
        c.save();
        c.clipPath(Vectors.PLATE_CLIP);

        fillPaint.setColor(COLOR_PLATE);
        c.drawRect(0f, 0f, W, H, fillPaint);
        fillPaint.setColor(COLOR_EU_BLUE);
        c.drawRect(0f, 0f, EU_STRIP_W, H, fillPaint);

        fillPaint.setColor(COLOR_STAR);
        c.drawPath(Vectors.STARS, fillPaint);

        strokePaint.setColor(Color.WHITE);
        strokePaint.setStrokeCap(Paint.Cap.BUTT);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setStrokeMiter(3f);
        strokePaint.setStrokeWidth(S_STROKE);
        c.save();
        c.translate(S_OFFSET_X, S_OFFSET_Y);
        c.scale(S_SCALE_X, S_SCALE_Y);
        c.drawPath(Vectors.GLYPH_PATHS['S'], strokePaint);
        c.restore();

        for (int i = 0; i < RIM_PASSES.length; i++) {
            RimPass pass = RIM_PASSES[i];
            drawLetters(c, layout, pass.color, pass.dx, pass.dy, fillPaint, strokePaint);
        }
        c.restore();
    }

    private static void drawLetters(Canvas c, Layout layout, int color, float dx, float dy,
                                    Paint fillPaint, Paint strokePaint) {
        c.save();
        c.translate(layout.originX + dx, layout.originY + dy);
        c.scale(layout.squeeze, 1f);
        fillPaint.setColor(color);
        strokePaint.setColor(color);
        for (int i = 0; i < layout.count; i++) {
            char base = layout.baseChars[i];
            if (base == ' ') continue;
            float x = layout.xOffsets[i];
            int w = layout.widths[i];
            int mark = layout.marks[i];
            c.save();
            c.translate(x, 0f);
            if (mark == MARK_RING) {
                strokePaint.setStrokeWidth(5f);
                c.drawCircle(w * 0.5f, 8f, 6f, strokePaint);
                c.translate(0f, 18f);
                c.scale(1f, (CAP - 18f) / CAP);
            } else if (mark == MARK_DOTS) {
                c.drawCircle(w * 0.5f - 10f, 6f, 5.5f, fillPaint);
                c.drawCircle(w * 0.5f + 10f, 6f, 5.5f, fillPaint);
                c.translate(0f, 18f);
                c.scale(1f, (CAP - 18f) / CAP);
            }
            strokePaint.setStrokeWidth(STROKE);
            c.clipRect(0f, 0f, (float) w, CAP);
            Path path = Vectors.GLYPH_PATHS[base];
            if (path != null) c.drawPath(path, strokePaint);
            c.restore();
        }
        c.restore();
    }

    /** Lazy holder so format() on the main thread allocates no Path objects. */
    private static final class Vectors {
        static final Path PLATE_CLIP = buildPlateClip();
        static final Path STARS = buildStars();
        static final Path[] GLYPH_PATHS = buildGlyphPaths();

        private static Path buildPlateClip() {
            Path p = new Path();
            p.addRoundRect(new RectF(3f, 3f, 517f, 107f), 7f, 7f, Path.Direction.CW);
            return p;
        }

        private static Path buildStars() {
            Path p = new Path();
            float[] xy = new float[2];
            for (int i = 0; i < STAR_COUNT; i++) {
                for (int k = 0; k < STAR_POINTS; k++) {
                    starVertex(i, k, xy);
                    if (k == 0) p.moveTo(xy[0], xy[1]);
                    else p.lineTo(xy[0], xy[1]);
                }
                p.close();
            }
            return p;
        }

        private static Path[] buildGlyphPaths() {
            Path[] g = new Path[128];

            Path p = g['0'] = new Path();
            p.moveTo(5.5f, 25f);
            p.cubicTo(5.5f, -1f, 38.5f, -1f, 38.5f, 25f);
            p.lineTo(38.5f, 52f);
            p.cubicTo(38.5f, 78f, 5.5f, 78f, 5.5f, 52f);
            p.close();

            p = g['1'] = new Path();
            p.moveTo(1f, 25f);
            p.cubicTo(10f, 20f, 18f, 13f, 22.5f, 3f);
            p.lineTo(22.5f, 80f);

            p = g['2'] = new Path();
            p.moveTo(6f, 25f);
            p.cubicTo(6f, -1f, 40.5f, -1f, 40.5f, 23f);
            p.cubicTo(40.5f, 37f, 28f, 45f, 18f, 53f);
            p.cubicTo(10f, 59f, 6f, 64f, 6f, 71f);
            p.moveTo(0f, 71.5f);
            p.lineTo(46f, 71.5f);

            p = g['3'] = new Path();
            p.moveTo(6f, 19f);
            p.cubicTo(9f, 0f, 39f, -1f, 39f, 21f);
            p.cubicTo(39f, 32f, 31f, 37.5f, 17f, 37.5f);
            p.moveTo(21f, 37.5f);
            p.cubicTo(33f, 37.5f, 39.5f, 45f, 39.5f, 55f);
            p.cubicTo(39.5f, 77f, 8f, 79f, 5.5f, 58f);

            p = g['4'] = new Path();
            p.moveTo(35.5f, -5f);
            p.lineTo(5.5f, 55.5f);
            p.moveTo(0f, 56f);
            p.lineTo(47f, 56f);
            p.moveTo(33.5f, 34f);
            p.lineTo(33.5f, 80f);

            p = g['5'] = new Path();
            p.moveTo(41f, 5.5f);
            p.lineTo(9.5f, 5.5f);
            p.lineTo(8f, 37f);
            p.cubicTo(12f, 32f, 18f, 30.5f, 24f, 30.5f);
            p.cubicTo(35f, 30.5f, 39.5f, 40f, 39.5f, 52f);
            p.cubicTo(39.5f, 77f, 8f, 79f, 5.5f, 59f);

            p = g['6'] = new Path();
            p.moveTo(40f, 14f);
            p.cubicTo(33f, 0f, 5.5f, 0f, 5.5f, 38f);
            p.lineTo(5.5f, 51f);
            p.cubicTo(5.5f, 78f, 40.5f, 78f, 40.5f, 51f);
            p.cubicTo(40.5f, 27f, 9f, 27f, 6f, 47f);

            p = g['7'] = new Path();
            p.moveTo(0f, 5.5f);
            p.lineTo(38.5f, 5.5f);
            p.lineTo(38.5f, 8f);
            p.cubicTo(25f, 31f, 15f, 52f, 13f, 80f);

            p = g['8'] = new Path();
            p.moveTo(22.5f, 5.5f);
            p.cubicTo(11f, 5.5f, 7.5f, 12f, 7.5f, 21f);
            p.cubicTo(7.5f, 31f, 13f, 37f, 22.5f, 37f);
            p.cubicTo(32f, 37f, 37.5f, 31f, 37.5f, 21f);
            p.cubicTo(37.5f, 12f, 34f, 5.5f, 22.5f, 5.5f);
            p.close();
            p.moveTo(22.5f, 37f);
            p.cubicTo(11f, 37f, 5.5f, 44f, 5.5f, 54f);
            p.cubicTo(5.5f, 65f, 11f, 71.5f, 22.5f, 71.5f);
            p.cubicTo(34f, 71.5f, 39.5f, 65f, 39.5f, 54f);
            p.cubicTo(39.5f, 44f, 34f, 37f, 22.5f, 37f);
            p.close();

            p = g['9'] = new Path();
            p.moveTo(6f, 63f);
            p.cubicTo(13f, 77f, 40.5f, 77f, 40.5f, 39f);
            p.lineTo(40.5f, 26f);
            p.cubicTo(40.5f, -1f, 5.5f, -1f, 5.5f, 26f);
            p.cubicTo(5.5f, 50f, 37f, 50f, 40f, 30f);

            p = g['A'] = new Path();
            p.moveTo(3f, 82f);
            p.lineTo(22.7f, 2f);
            p.lineTo(26.3f, 2f);
            p.lineTo(46f, 82f);
            p.moveTo(11f, 55f);
            p.lineTo(38f, 55f);

            p = g['B'] = new Path();
            p.moveTo(5.5f, 5.5f);
            p.lineTo(23f, 5.5f);
            p.cubicTo(40f, 5.5f, 39f, 36.5f, 22f, 36.5f);
            p.lineTo(5.5f, 36.5f);
            p.moveTo(22f, 36.5f);
            p.cubicTo(42f, 36.5f, 43f, 71.5f, 23f, 71.5f);
            p.lineTo(5.5f, 71.5f);
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);

            p = g['C'] = new Path();
            p.moveTo(40f, 20f);
            p.cubicTo(36f, 0f, 5.5f, 0f, 5.5f, 28f);
            p.lineTo(5.5f, 49f);
            p.cubicTo(5.5f, 77f, 36f, 77f, 40f, 57f);

            p = g['D'] = new Path();
            p.moveTo(5.5f, 5.5f);
            p.lineTo(19f, 5.5f);
            p.cubicTo(34f, 5.5f, 40.5f, 18f, 40.5f, 38.5f);
            p.cubicTo(40.5f, 59f, 34f, 71.5f, 19f, 71.5f);
            p.lineTo(5.5f, 71.5f);
            p.close();

            p = g['E'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);
            p.moveTo(0f, 5.5f);
            p.lineTo(40f, 5.5f);
            p.moveTo(0f, 37f);
            p.lineTo(36f, 37f);
            p.moveTo(0f, 71.5f);
            p.lineTo(40f, 71.5f);

            p = g['F'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);
            p.moveTo(0f, 5.5f);
            p.lineTo(39f, 5.5f);
            p.moveTo(0f, 39f);
            p.lineTo(35f, 39f);

            p = g['G'] = new Path();
            p.moveTo(40f, 19f);
            p.cubicTo(36f, 0f, 5.5f, 0f, 5.5f, 28f);
            p.lineTo(5.5f, 49f);
            p.cubicTo(5.5f, 78f, 40.5f, 78f, 40.5f, 51f);
            p.lineTo(40.5f, 42f);
            p.lineTo(24f, 42f);

            p = g['H'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);
            p.moveTo(38.5f, 0f);
            p.lineTo(38.5f, 77f);
            p.moveTo(5f, 37.5f);
            p.lineTo(39f, 37.5f);

            p = g['I'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);

            p = g['J'] = new Path();
            p.moveTo(32.5f, 0f);
            p.lineTo(32.5f, 53f);
            p.cubicTo(32.5f, 77f, 5.5f, 77f, 5.5f, 55f);

            p = g['K'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);
            p.moveTo(43.5f, -5f);
            p.lineTo(7f, 49f);
            p.moveTo(19f, 33f);
            p.lineTo(44f, 82f);

            p = g['L'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 71.5f);
            p.lineTo(34f, 71.5f);

            p = g['M'] = new Path();
            p.moveTo(5.5f, 77f);
            p.lineTo(5.5f, 0f);
            p.moveTo(46.5f, 77f);
            p.lineTo(46.5f, 0f);
            p.moveTo(7f, -3f);
            p.lineTo(26f, 46f);
            p.lineTo(45f, -3f);

            p = g['N'] = new Path();
            p.moveTo(5.5f, 77f);
            p.lineTo(5.5f, 0f);
            p.moveTo(39.5f, 77f);
            p.lineTo(39.5f, 0f);
            p.moveTo(6f, -2f);
            p.lineTo(39f, 79f);

            p = g['O'] = new Path();
            p.moveTo(5.5f, 26f);
            p.cubicTo(5.5f, -1.5f, 41.5f, -1.5f, 41.5f, 26f);
            p.lineTo(41.5f, 51f);
            p.cubicTo(41.5f, 78.5f, 5.5f, 78.5f, 5.5f, 51f);
            p.close();

            p = g['P'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);
            p.moveTo(5.5f, 5.5f);
            p.lineTo(22f, 5.5f);
            p.cubicTo(42f, 5.5f, 42f, 43f, 22f, 43f);
            p.lineTo(5.5f, 43f);

            p = g['Q'] = new Path();
            p.moveTo(5.5f, 26f);
            p.cubicTo(5.5f, -1.5f, 41.5f, -1.5f, 41.5f, 26f);
            p.lineTo(41.5f, 51f);
            p.cubicTo(41.5f, 78.5f, 5.5f, 78.5f, 5.5f, 51f);
            p.close();
            p.moveTo(26f, 53f);
            p.lineTo(46f, 82f);

            p = g['R'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 77f);
            p.moveTo(5.5f, 5.5f);
            p.lineTo(22f, 5.5f);
            p.cubicTo(42f, 5.5f, 42f, 41f, 22f, 41f);
            p.lineTo(5.5f, 41f);
            p.moveTo(23f, 41f);
            p.lineTo(41f, 82f);

            p = g['S'] = new Path();
            p.moveTo(38.5f, 18f);
            p.cubicTo(34f, 0f, 7f, 0f, 7f, 20f);
            p.cubicTo(7f, 39f, 39.5f, 35f, 39.5f, 56f);
            p.cubicTo(39.5f, 77f, 9f, 79f, 5.5f, 58f);

            p = g['T'] = new Path();
            p.moveTo(0f, 5.5f);
            p.lineTo(42f, 5.5f);
            p.moveTo(21f, 5.5f);
            p.lineTo(21f, 77f);

            p = g['U'] = new Path();
            p.moveTo(5.5f, 0f);
            p.lineTo(5.5f, 51f);
            p.cubicTo(5.5f, 78f, 39.5f, 78f, 39.5f, 51f);
            p.lineTo(39.5f, 0f);

            p = g['V'] = new Path();
            p.moveTo(3f, -5f);
            p.lineTo(21f, 75f);
            p.lineTo(25f, 75f);
            p.lineTo(43f, -5f);

            p = g['W'] = new Path();
            p.moveTo(3f, -5f);
            p.lineTo(15.5f, 74f);
            p.lineTo(17.5f, 74f);
            p.lineTo(29f, 26f);
            p.lineTo(40.5f, 74f);
            p.lineTo(42.5f, 74f);
            p.lineTo(55f, -5f);

            p = g['X'] = new Path();
            p.moveTo(4f, -4f);
            p.lineTo(41f, 81f);
            p.moveTo(41f, -4f);
            p.lineTo(4f, 81f);

            p = g['Y'] = new Path();
            p.moveTo(3f, -4f);
            p.lineTo(23f, 40f);
            p.lineTo(43f, -4f);
            p.moveTo(23f, 38f);
            p.lineTo(23f, 77f);

            p = g['Z'] = new Path();
            p.moveTo(1f, 5.5f);
            p.lineTo(36f, 5.5f);
            p.lineTo(36f, 8f);
            p.lineTo(6f, 69f);
            p.lineTo(6f, 71.5f);
            p.lineTo(42f, 71.5f);

            p = g['-'] = new Path();
            p.moveTo(0f, 39f);
            p.lineTo(26f, 39f);

            return g;
        }
    }
}

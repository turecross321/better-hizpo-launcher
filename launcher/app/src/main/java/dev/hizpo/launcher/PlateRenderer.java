package dev.hizpo.launcher;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;

import com.google.android.filament.Engine;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.android.TextureHelper;

import java.util.List;
import java.util.Locale;

/** Draws the Swedish 520x110 mm number plate to a Filament Texture. */
final class PlateRenderer {
    private static final int W = 520, H = 110;

    static String format(String text) {
        if (text == null) return "206 CC";
        StringBuilder sb = new StringBuilder();
        String upper = text.toUpperCase(Locale.ROOT).trim().replaceAll("\\s+", " ");
        for (int i = 0; i < upper.length() && sb.length() < 8; i++) {
            char c = upper.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == ' ' || c == '-' || c == 'Å' || c == 'Ä' || c == 'Ö') {
                sb.append(c);
            }
        }
        String t = sb.toString().trim();
        if (t.matches("^[A-ZÅÄÖ]{3}\\d{2}[0-9A-Z]$")) return t.substring(0, 3) + " " + t.substring(3);
        return t.isEmpty() ? "206 CC" : t;
    }

    static Texture createAndApply(Engine engine, MaterialInstance mat, Texture existing, String rawText) {
        return createAndApply(engine, java.util.Collections.singletonList(mat), existing, rawText);
    }

    static Texture createAndApply(Engine engine, List<MaterialInstance> mats, Texture existing, String rawText) {
        String text = format(rawText);
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        // Black surround
        c.drawColor(0xff0d0d0f);
        c.save();
        android.graphics.Path clip = new android.graphics.Path();
        clip.addRoundRect(new RectF(3, 3, 517, 107), 7, 7, android.graphics.Path.Direction.CW);
        c.clipPath(clip);

        // White plate + EU blue strip
        p.setColor(0xffeceeee);
        c.drawRect(0, 0, W, H, p);
        p.setColor(0xff0a4fb4);
        c.drawRect(0, 0, 49, H, p);

        // 12 yellow stars
        p.setColor(0xffffd21a);
        for (int i = 0; i < 12; i++) {
            double a = i * Math.PI / 6;
            c.drawCircle((float) (26 + 13.5 * Math.sin(a)), (float) (33 - 13.5 * Math.cos(a)), 2.2f, p);
        }

        // S badge
        p.setColor(Color.WHITE);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(26);
        c.drawText("S", 25f, 88f, p);

        // Embossed characters
        p.setTextSize(76);
        p.setLetterSpacing(0.06f);
        float maxW = W - 49 - 32;
        float tw = p.measureText(text);
        float scaleX = Math.min(1f, maxW / Math.max(1f, tw));
        c.save();
        c.translate(49 + (W - 49) / 2f, 83f);
        c.scale(scaleX, 1f);
        p.setColor(0xff9ea2a6);
        c.drawText(text, 0f, 1.2f, p);
        p.setColor(Color.WHITE);
        c.drawText(text, 0f, -1.0f, p);
        p.setColor(0xff17181a);
        c.drawText(text, 0f, 0f, p);
        c.restore();
        c.restore();

        Texture tex = existing != null ? existing : new Texture.Builder()
                .width(W).height(H).levels(1)
                .usage(Texture.Usage.DEFAULT)
                .sampler(Texture.Sampler.SAMPLER_2D)
                .format(Texture.InternalFormat.SRGB8_A8)
                .build(engine);
        TextureHelper.setBitmap(engine, tex, 0, bmp);

        TextureSampler sampler = new TextureSampler(
                TextureSampler.MinFilter.LINEAR, TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.CLAMP_TO_EDGE);
        for (int i = 0, n = mats.size(); i < n; i++) {
            MaterialInstance mat = mats.get(i);
            if (mat != null) mat.setParameter("baseColorMap", tex, sampler);
        }
        return tex;
    }
}

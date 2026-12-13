package dev.hizpo.launcher;

import android.content.Context;
import android.content.res.AssetManager;

import com.google.android.filament.Engine;
import com.google.android.filament.Material;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.gltfio.MaterialProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** The car's own shaders (launcher/materials), in place of Filament's general ones, which are too slow here. */
final class FastMaterialProvider implements MaterialProvider {
    private final Engine engine;
    private Material carLit;
    private Material carLitTex;
    private Material carBlend;
    private Material fxUnlit;

    private final Texture env; // the studio the car reflects

    FastMaterialProvider(Engine engine, Context context, Texture env) {
        this.engine = engine;
        this.env = env;
        AssetManager assets = context.getAssets();
        this.carLit = loadMat(assets, "mat/car_lit.filamat");
        this.carLitTex = loadMat(assets, "mat/car_lit_tex.filamat");
        this.carBlend = loadMat(assets, "mat/car_blend.filamat");
        this.fxUnlit = loadMat(assets, "mat/fx_unlit.filamat");
    }

    Material fxUnlit() {
        return fxUnlit;
    }

    /** One of the app's own materials (the driving view's map and arrow wall); the caller destroys it. */
    Material loadMaterial(Context context, String path) {
        return loadMat(context.getAssets(), path);
    }

    private Material loadMat(AssetManager assets, String path) {
        try (InputStream in = assets.open(path)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
            byte[] bytes = baos.toByteArray();
            ByteBuffer bb = ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());
            bb.put(bytes);
            bb.rewind();
            return new Material.Builder().payload(bb, bytes.length).build(engine);
        } catch (IOException e) {
            throw new RuntimeException("Failed to load filamat: " + path, e);
        }
    }

    @Override
    public Material getMaterial(MaterialKey config, int[] uvMap, String label) {
        if (config != null && config.unlit) {
            if (uvMap != null && uvMap.length > 0) uvMap[0] = 0;
            return fxUnlit;
        }
        if (config != null && config.alphaMode == 2) {
            return carBlend;
        }
        if (config != null && config.hasBaseColorTexture) {
            if (uvMap != null && uvMap.length > 0) uvMap[0] = 0;
            return carLitTex;
        }
        return carLit;
    }

    @Override
    public MaterialInstance createMaterialInstance(MaterialKey config, int[] uvMap, String label, String extras) {
        Material mat = getMaterial(config, uvMap, label);
        MaterialInstance instance = label != null ? mat.createInstance(label) : mat.createInstance();
        if (mat != fxUnlit) {
            instance.setParameter("env", env, new TextureSampler(TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                    TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.CLAMP_TO_EDGE));
            instance.setParameter("envMaxLod", (float) (env.getLevels() - 1));
        }
        return instance;
    }

    @Override
    public Material[] getMaterials() {
        return new Material[]{carLit, carLitTex, carBlend, fxUnlit};
    }

    @Override
    public boolean needsDummyData(int attrib) {
        return false;
    }

    @Override
    public void destroyMaterials() {
        if (carLit != null) { engine.destroyMaterial(carLit); carLit = null; }
        if (carLitTex != null) { engine.destroyMaterial(carLitTex); carLitTex = null; }
        if (carBlend != null) { engine.destroyMaterial(carBlend); carBlend = null; }
        if (fxUnlit != null) { engine.destroyMaterial(fxUnlit); fxUnlit = null; }
    }

    @Override
    public void destroy() {
        // Materials are destroyed via destroyMaterials().
    }
}

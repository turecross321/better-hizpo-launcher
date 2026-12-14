#!/usr/bin/env node
/**
 * Launcher-specific build from the full, animated build206 export (metres, Y up, +Z forward).
 * npm ci --prefix tools/car-model
 * node tools/car-model/optimize_car_model.mjs --input full.glb --output lite.glb
 *
 * Meshoptimizer runs offline only. Output is core glTF 2.0 for FastMaterialProvider,
 * with float positions/normals, 16-bit indices and ordinary embedded JPEG/PNG.
 */
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile, writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import {parseArgs} from 'node:util';
import {ColorUtils, NodeIO, TextureInfo, VertexLayout} from '@gltf-transform/core';
import {KHRMaterialsClearcoat, KHRMaterialsUnlit} from '@gltf-transform/extensions';
import {MeshoptEncoder, MeshoptSimplifier} from 'meshoptimizer';
import sharp from 'sharp';
import validator from 'gltf-validator';

const {values: {input, output}} = parseArgs({options: {input: {type: 'string'}, output: {type: 'string'}}});
assert(input && output && resolve(input).toLowerCase() !== resolve(output).toLowerCase(),
    'Use --input full.glb --output lite.glb with distinct paths');
await Promise.all([MeshoptEncoder.ready, MeshoptSimplifier.ready]);
const io = new NodeIO().registerExtensions([KHRMaterialsClearcoat, KHRMaterialsUnlit])
    .setVertexLayout(VertexLayout.SEPARATE);
const source = await readFile(input);
const doc = await io.readBinary(source);
const root = doc.getRoot();
const nodes = new Map(root.listNodes().map(n => [n.getName(), n]));
// Prefer the original finish over a later copy on an engine or boot insert.
const materials = new Map(root.listMaterials().reverse().map(m => [m.getName(), m]));
// Both headlamp parts have identical PBR parameters. Keep the brighter
// onColor hint for external viewers (CarStageView supplies its own).
for (const m of root.listMaterials()) {
    if (m.getName() === 'light_head' && m.getExtras().onColor?.[0] === 1) materials.set('light_head', m);
}
const buffer = root.listBuffers()[0];
assert(!root.listSkins().length && nodes.has('rim15_FL') && materials.has('contact_shadow')
    && !materials.has('rim_silver'), 'Expected the full build206 export, not an already simplified car');

// CarStageView replaces both plates, adjusts the cover and drives every light_*
// (including separate clear/red lenses and opaque reflectors). Keep paint and
// all glazing out of the palette as well.
function protectedMaterial(m) {
    const name = m.getName();
    return m.getAlphaMode() !== 'OPAQUE' || name.startsWith('light_') ||
        ['paint', 'number_plate', 'lamp_cover', 'windscreen', 'glass', 'clear_lens'].includes(name);
}

// The app drives these transforms directly and applies clips by name. Preserve
// the hierarchy, sampler values and morph widths, even for the optional wipe.
function contract(scene) {
    const names = scene.listNodes().map(n => n.getName());
    const active = scene.listNodes().flatMap(n => n.getMesh()?.listPrimitives() ?? []);
    const mats = active.map(p => p.getMaterial().getName());
    const clips = scene.listAnimations().map(a => a.getName());
    assert.equal(clips.length, 10);
    assert(clips.includes('wipe'));
    for (const n of ['chassis', 'body', 'antenna', 'steer_FL', 'steer_FR',
        'wheel_FL', 'wheel_FR', 'wheel_RL', 'wheel_RR']) assert(names.includes(n), n);
    for (const n of ['door_left', 'door_right', 'bonnet', 'boot', 'window_left',
        'window_right', 'quarter_left', 'quarter_right', 'roof']) assert(clips.includes('open_' + n), n);
    for (const n of ['paint', 'windscreen', 'glass', 'lamp_cover', 'number_plate', 'light_head',
        'light_tail', 'light_brake', 'light_reverse', 'light_fog_front', 'light_fog_rear',
        'light_indicator_left', 'light_indicator_right']) assert(mats.includes(n), n);
    for (const name of ['light_indicator_left', 'light_indicator_right', 'light_tail', 'light_reverse']) {
        const modes = new Set(active.filter(p => p.getMaterial().getName() === name)
            .map(p => p.getMaterial().getAlphaMode()));
        assert(modes.has('OPAQUE') && modes.has('BLEND'), name + ' needs lens and reflector');
    }
    assert.equal(mats.filter(name => name === 'number_plate').length, 2);
    return {
        nodes: scene.listNodes().filter(n => !discard(n)).map(n => {
            const mesh = n.getMesh();
            const bindings = new Set((mesh?.listPrimitives() ?? []).map(p => p.getMaterial())
                .filter(protectedMaterial).map(m => [m.getName(), m.getAlphaMode()].join('/')));
            return [n.getName(), n.getParentNode()?.getName(), n.getMatrix(), mesh?.getWeights() ?? [],
                [...bindings].sort()];
        }),
        clips: scene.listAnimations().map(a => [a.getName(), a.listChannels().map(ch => {
            const s = ch.getSampler();
            return [ch.getTargetNode().getName(), ch.getTargetPath(), s.getInterpolation(),
                s.getInput().getArray(), s.getOutput().getArray()];
        })]),
    };
}
function discard(node) {
    // Scale-zero optional wheel set and the redundant baked shadow (CarStageView draws its own).
    return node.getName() === 'contact_shadow' ||
        (node.getName().startsWith('rim15_') && node.getScale().every(x => x === 0));
}
const original = contract(root);
summarize('Source', root, source);
for (const node of root.listNodes()) if (discard(node)) node.dispose();
for (const ext of root.listExtensionsUsed()) ext.dispose();

// The rims differ only by export rounding. The circular rear discs are the
// front discs mirrored in Z (including winding), centred within 0.1 mm of
// the axle. Compare every indexed corner before sharing a complete wheel.
function sameWheelPart(a, b, mirrorZ = false) {
    const ps = b.listPrimitives();
    return a.listPrimitives().length === ps.length && a.listPrimitives().every(p => {
        const q = ps.find(other => other.getMaterial() === p.getMaterial());
        if (!q || p.listTargets().length || q.listTargets().length) return false;
        // Compare indexed corners: the export sorts coincident vertices differently.
        const u = p.getIndices().getArray(), v = q.getIndices().getArray();
        return u.length === v.length && ['POSITION', 'NORMAL'].every(key => {
            const x = p.getAttribute(key).getArray(), y = q.getAttribute(key).getArray();
            const tolerance = mirrorZ ? .0002 : .000011;
            return u.every((id, i) => {
                const j = mirrorZ ? i + 2 - 2 * (i % 3) : i;
                const l = id * 3, r = v[j] * 3;
                return Math.abs(x[l] - y[r]) < tolerance && Math.abs(x[l+1] - y[r+1]) < tolerance &&
                    Math.abs(x[l+2] - (mirrorZ ? -y[r+2] : y[r+2])) < tolerance;
            });
        });
    });
}
for (const side of ['L', 'R']) {
    const front = nodes.get('rim16_F' + side), rear = nodes.get('rim16_R' + side);
    const frontWheel = front.getParentNode(), rearWheel = rear.getParentNode();
    if (sameWheelPart(front.getMesh(), rear.getMesh()) &&
        sameWheelPart(frontWheel.getMesh(), rearWheel.getMesh(), true)) {
        rear.setMesh(front.getMesh());
        rearWheel.setMesh(frontWheel.getMesh());
    }
}

// Match the launcher's studio lighting. Lamp names are also API keys. Only
// combine instances when the app drives them identically (never lens + reflector).
function finish(name, rgb, metal, rough) {
    const m = doc.createMaterial(name).setBaseColorFactor([...rgb, 1]).setMetallicFactor(metal).setRoughnessFactor(rough);
    materials.set(name, m);
    return m;
}
finish('rim_silver', [.60, .61, .64], .7, .4);
finish('tail_bowl', [.50, .018, .012], .85, .28);
const charcoal = finish('satin_charcoal', ColorUtils.hexToFactor(0x22252a, []), 0, .55);
for (const m of root.listMaterials()) {
    const name = m.getName();
    m.setDoubleSided(m.getAlphaMode() === 'BLEND' && /^(light_indicator_|light_tail|light_brake|clear_lens)/.test(name));
    if (name === 'paint') m.setRoughnessFactor(.22);
    if (name === 'light_tail') {
        if (m.getAlphaMode() === 'BLEND') m.setBaseColorFactor([.60, .006, .004, .50]);
        else m.setBaseColorFactor([.85, .05, .035, 1]).setRoughnessFactor(.22);
    }
    if (name === 'light_fog_front') m.setBaseColorFactor([.09, .10, .115, 1]).setMetallicFactor(.35).setRoughnessFactor(.12);
}
// PlateRenderer replaces the albedo at runtime. Keep a small fallback and its UVs
// to select car_lit_tex, but drop the unused normal map and its tangent stream.
materials.get('number_plate').setNormalTexture(null);
for (const [name, width] of [['number_plate', 256], ['detail_a', 384]]) {
    const tex = materials.get(name).getBaseColorTexture();
    const image = sharp(tex.getImage()).resize({width, withoutEnlargement: true});
    const plate = name === 'number_plate';
    tex.setImage(await (plate ? image.png({compressionLevel: 9}) : image.jpeg({quality: 84})).toBuffer())
        .setMimeType(plate ? 'image/png' : 'image/jpeg');
}

// Standard glTF PBR textures, sampled at the same texel centre in car_lit_tex.
// Only the colour map is sRGB. Nearest sampling without mipmaps keeps a silver
// rim and its matte tyre distinct even when the whole wheel is a few pixels.
const palette = finish('static_pbr', [1, 1, 1], 1, 1);
const swatches = new Map();
async function strip(bytes) {
    const png = await sharp(Buffer.from(bytes), {raw: {width: bytes.length / 3, height: 1, channels: 3}})
        .png().toBuffer();
    assert.deepEqual(await sharp(png).raw().toBuffer(), Buffer.from(bytes));
    return doc.createTexture().setImage(png).setMimeType('image/png');
}
function nearest(info) {
    info.setMagFilter(TextureInfo.MagFilter.NEAREST).setMinFilter(TextureInfo.MinFilter.NEAREST);
}
async function buildPalette() {
    const finishes = [...swatches.keys()];
    const byte = x => Math.round(x * 255);
    const rgb = finishes.flatMap(m => ColorUtils.convertLinearToSRGB(m.getBaseColorFactor(), []).map(byte));
    const orm = finishes.flatMap(m => [255, byte(m.getRoughnessFactor()), byte(m.getMetallicFactor())]);
    palette.setBaseColorTexture(await strip(rgb)).setMetallicRoughnessTexture(await strip(orm));
    nearest(palette.getBaseColorTextureInfo());
    nearest(palette.getMetallicRoughnessTextureInfo());
    // Both other users of car_lit_tex keep their scalar finishes. The gauges
    // wrap across UV boundaries and the live plate replaces only baseColorMap.
    const white = await strip([255, 255, 255]);
    for (const name of ['detail_a', 'number_plate']) {
        nearest(materials.get(name).setMetallicRoughnessTexture(white).getMetallicRoughnessTextureInfo());
    }
}

function surface(node, m) {
    const name = m.getName();
    if (name === 'detail_b') return materials.get('cabin_dark'); // repeating black carpet photograph
    if (node.startsWith('rim16_') && name === 'silver') return materials.get('rim_silver');
    if (name.startsWith('light_') && name !== 'light_head') return m;
    return materials.get(name);
}

// Absolute error in metres, then normal weight. Protect panel seams, glass
// edges, cabin silhouettes and small lettering separately from internal parts.
function budget(node, name, bay) {
    if (name === 'number_plate') return [.00045, .05];
    if (name === 'cap_lion' || name === 'dark') return [.001, .01];
    if (name === 'lion') return [.0015, .012];
    if (node.startsWith('rim16_')) return name === 'rubber' ? [.009, .018] : [.0028, .075];
    if (/^(wheel|knuckle)_/.test(node)) return [.013, .02];
    if (node.startsWith('wiper_')) return [.004, .012];
    if (bay) return [.019, .01];
    if (name === 'paint') return [node === 'boot' ? .002 : .004, .15, 'LockBorder'];
    if (name === 'glass' || name === 'windscreen') return [.0012, .08, 'LockBorder'];
    if (name === 'black_plastic' && node.startsWith('door_')) return [.0025, .05, 'LockBorder'];
    if (name === 'gloss_black' && node.startsWith('door_')) return [.0015, .05, 'LockBorder'];
    if (name === 'headlining' && node.startsWith('roof_')) return [.003, .06, 'LockBorder'];
    if (name.startsWith('light_') || /lens|lamp_cover/.test(name)) return [.004, .06];
    if (name === 'chrome' && node === 'boot') return [.0015, .025];
    if (name === 'black_plastic' && node === 'bonnet') return [.002, .035];
    if (name === 'black_plastic' && node === 'body') return [.006, .055];
    if (name === 'silver') return node.startsWith('door_') ? [.002, .04] : [.004, .06];
    if (name === 'detail_a') return [.003, .06];
    if (/^cabin|headlining/.test(name)) return [.007, .065];
    return [.009, .032];
}

// build206 adds the engine and boot after the purchased shell. Distinguish
// their second paint/silver/plastic/rubber batches by bounds, not material IDs.
function isInsert(name, position) {
    const zMin = position.getMin([])[2];
    if (name === 'paint' || name === 'silver') return zMin > .95;
    if (name === 'black_plastic') return zMin < -1.5;
    if (name === 'rubber') return zMin < -1.7;
    return /^(bay_dark|scuttle|cast_alloy|alloy|cap_yellow|cap_red|cap_blue|bottle|label|bronze|boot_trim|carpet)$/.test(name);
}

// Keep complete connected strips, never cut a simplified edge across a seal.
// build206 packs the antenna foot, windscreen surround, A-pillar seals and
// quarter sills into the same plastic primitive as the dashboard. Door belt
// seals likewise share a draw with the mirrors and interior door furniture.
function splitTrim(part, name, bay, pos, raw) {
    if (part === 'antenna' || (name === 'black_plastic' && /^(quarter|roof)_/.test(part))) {
        return [raw, []];
    }
    const body = part === 'body' && !bay && (name === 'black_plastic' || name === 'headlining');
    const door = part.startsWith('door_') && name === 'black_plastic';
    if (!body && !door) return [[], raw];

    const parent = Uint32Array.from({length: pos.length / 3}, (_, i) => i);
    function find(i) {
        while (parent[i] !== i) i = parent[i] = parent[parent[i]];
        return i;
    }
    for (let i = 0; i < raw.length; i += 3) {
        const a = find(raw[i]);
        parent[find(raw[i+1])] = a;
        parent[find(raw[i+2])] = a;
    }
    const bounds = new Map();
    for (let id = 0; id < parent.length; id++) {
        const key = find(id);
        if (!bounds.has(key)) bounds.set(key, {low: Infinity, high: -Infinity, rear: Infinity});
        const b = bounds.get(key), y = pos[3*id+1];
        b.low = Math.min(b.low, y);
        b.high = Math.max(b.high, y);
        b.rear = Math.min(b.rear, pos[3*id+2]);
    }
    const keep = [], rest = [];
    for (let i = 0; i < raw.length; i += 3) {
        const {low, high, rear} = bounds.get(find(raw[i]));
        // Door coordinates are relative to the hinge. Exclude the mirror.
        const trim = door ? low > .86 && rear < -1 :
            low > .92 && (high > 1.33 || low < 1.0);
        (trim ? keep : rest).push(raw[i], raw[i+1], raw[i+2]);
    }
    assert(keep.length, 'Missing window trim on ' + part + '/' + name);
    return [keep, rest];
}

// Weld UV-only splits after removing textures, but never weld across a
// shading edge, a retained UV seam, or a morph trajectory.
function weld(indices, pos, normal) {
    const seen = new Map(), remap = new Uint32Array(pos.length / 3);
    for (let i = 0; i < remap.length; i++) {
        const k = 3*i;
        const key = [pos[k], pos[k+1], pos[k+2], normal[k], normal[k+1], normal[k+2]].join();
        if (!seen.has(key)) seen.set(key, i);
        remap[i] = seen.get(key);
    }
    return indices.map(i => remap[i]);
}

// Signed agreement with the authored normals. A vertical end face on the
// rear roof's flat-shaded underside has zero agreement but nonzero area.
function alignment(pos, normal, a, b, c) {
    const u = pos[b]-pos[a], v = pos[b+1]-pos[a+1], w = pos[b+2]-pos[a+2];
    const l = pos[c]-pos[a], m = pos[c+1]-pos[a+1], n = pos[c+2]-pos[a+2];
    const nx = v*n-w*m, ny = w*l-u*n, nz = u*m-v*l;
    if (nx*nx + ny*ny + nz*nz < 1e-22) return NaN;
    const avg = k => (normal[a+k] + normal[b+k] + normal[c+k]) / 3;
    return nx*avg(0) + ny*avg(1) + nz*avg(2);
}
function checkFacing(part, pos, normal, ids) {
    for (let i = 0; i < ids.length; i += 3) {
        assert(alignment(pos, normal, ids[i]*3, ids[i+1]*3, ids[i+2]*3) >= 0,
            'Collapsed or inverted face on ' + part);
    }
}

// Correct backwards-wound procedural bay parts before enabling backface
// culling. Keep the floor/undertray for stunt views, remove downward-facing
// detail inside the bay, and isolate the recessed rear lamp bowls.
function faces(node, name, bay, pos, normal, indices) {
    const main = [], bowl = [];
    for (let i = 0; i < indices.length; i += 3) {
        const a = indices[i] * 3, b = indices[i+1] * 3, c = indices[i+2] * 3;
        const avg = (v, k) => (v[a+k] + v[b+k] + v[c+k]) / 3;
        const x = avg(pos, 0), y = avg(pos, 1), z = avg(pos, 2);
        const facing = alignment(pos, normal, a, b, c);
        if (Number.isNaN(facing)) continue;
        if (bay && z > 1 && z < 1.65 && Math.abs(x) < .57 && y > .32 && avg(normal, 1) < -.72) continue;
        const reverse = bay && facing < 0;
        const out = node === 'body' && name === 'chrome' && z < -1.2 && Math.abs(x) > .5 ? bowl : main;
        out.push(a/3, (reverse ? c : b)/3, (reverse ? b : c)/3);
    }
    return [main, bowl];
}

// The bulkhead and wing sheets in bays.py are built with the same winding
// on both sides. Face the paint into the bay and the liner into the wheel well.
function orientSheets(part, name, bay, pos, normal, indices) {
    if (!bay && part !== 'deck_flap') return;
    const flipped = new Set();
    for (let i = 0; i < indices.length; i += 3) {
        const a = indices[i]*3;
        const x = pos[a], z = pos[a+2];
        const flip = (name === 'scuttle' && normal[a+1] < -.5)
            || (name === 'black_plastic' && Math.abs(x) > .61 && z > .98 && normal[a+1] < -.94)
            || (name === 'paint' && Math.abs(z-1.02) < .001 && normal[a+2] < -.99)
            || (name === 'paint' && Math.abs(x) > .61 && x*normal[a] > .59)
            || (name === 'bay_dark' && Math.abs(x) > .63 && x*normal[a] < -.60);
        if (!flip) continue;
        for (let j = 0; j < 3; j++) flipped.add(indices[i+j]);
        [indices[i+1], indices[i+2]] = [indices[i+2], indices[i+1]];
    }
    for (const id of flipped) for (let k = 0; k < 3; k++) normal[id*3+k] *= -1;
}

// The front arch and inner wing are single sheets visible from both sides
// through the bonnet seam. Give only these strips a dark reverse face.
function archLiner(pos, normal, indices, wing) {
    const ids = [];
    for (let i = 0; i < indices.length; i += 3) {
        const id = indices[i]*3;
        const x = Math.abs(pos[id]), y = pos[id+1], z = pos[id+2];
        if (wing ? x > .79 && z > .69 && z < 1.24 && y > .32 && y < .85 : z > .8 && x > .59 && normal[id+1] < -.2) {
            ids.push(indices[i], indices[i+2], indices[i+1]);
        }
    }
    return {pos, normal: normal.map(n => -n), ids};
}

// A dark inner barrel stops the map showing through the open backs of the
// 16" rims. Reuse the tyre finish, behind the disc and caliper.
function wheelBacking(sign) {
    const pos = [], normal = [], ids = [], sides = 24;
    for (let i = 0; i < sides; i++) {
        const a = sign * i * 2 * Math.PI / sides;
        const y = Math.cos(a), z = Math.sin(a);
        pos.push(-sign * .035, .22*y, .22*z, sign * .085, .22*y, .22*z, -sign * .084, .257*y, .257*z);
        normal.push(sign, 0, 0, 0, -y, -z, -sign, 0, 0);
        const j = 3*i, k = 3*((i+1) % sides);
        if (i > 1) ids.push(0, j-3, j, 2, j+2, j-1);
        ids.push(j, j+1, k, k, j+1, k+1);
    }
    return {pos: new Float32Array(pos), normal: new Float32Array(normal), ids};
}

// build206 already stops the rear quarter panes just inside their slots.
// Do the same for the hidden part of the front glass, which would otherwise
// stick out of the tapered door edge when open. Keep all eight key poses.
function tuckGlass(pos, targets, originZ) {
    for (let i = 0; i < pos.length; i += 3) {
        const sill = .88 - .05 * (originZ + pos[i+2]);
        for (const delta of targets) delta[i+1] = Math.max(delta[i+1], sill - pos[i+1]);
    }
}

function reduce(indices, pos, normal, uv, [error, weight, flag]) {
    // Include UV error on the gauges and plate. Morph attributes are remapped
    // from the exact retained source vertices, never recomputed or interpolated.
    const stride = uv ? 5 : 3;
    const attr = uv ? new Float32Array(pos.length / 3 * stride) : normal;
    const weights = [weight, weight, weight];
    if (uv) {
        weights.push(.1, .1);
        for (let i = 0; i < pos.length / 3; i++) {
            attr.set(normal.subarray(i*3, i*3+3), i*5);
            attr.set(uv.subarray(i*2, i*2+2), i*5+3);
        }
    }
    const flags = ['ErrorAbsolute', ...(flag ? [flag] : ['Permissive', 'Prune'])];
    const [kept] = MeshoptSimplifier.simplifyWithAttributes(new Uint32Array(indices), pos, 3,
        attr, stride, weights, null, Math.min(36, indices.length), error, flags);
    return kept;
}

// Compact the merged draw in post-transform cache order, applying the identical
// vertex-fetch remap to every attribute and every morph target.
function emit(mesh, material, parts) {
    const prim = doc.createPrimitive().setMaterial(material);
    const ids = new Uint32Array(parts.reduce((sum, p) => sum + p.ids.length, 0));
    let at = 0, base = 0;
    for (const p of parts) {
        for (const v of p.ids) ids[at++] = base + v;
        base += p.pos.length / 3;
    }
    const [remap, count] = MeshoptEncoder.reorderMesh(ids, material.getAlphaMode() === 'OPAQUE', false);
    assert(count < 65536 && count > 0, 'Invalid 16-bit draw: ' + material.getName());
    function pack(select, size = 3) {
        const result = new Float32Array(count * size);
        let index = 0;
        for (const part of parts) {
            const src = select(part);
            assert(src.length === part.pos.length / 3 * size);
            for (let i = 0; i < src.length; i += size, index++) {
                const dst = remap[index];
                if (dst < count) result.set(src.subarray(i, i + size), dst * size);
            }
        }
        return doc.createAccessor().setType('VEC' + size).setArray(result).setBuffer(buffer);
    }
    prim.setIndices(doc.createAccessor().setType('SCALAR').setArray(new Uint16Array(ids)).setBuffer(buffer));
    prim.setAttribute('POSITION', pack(p => p.pos)).setAttribute('NORMAL', pack(p => p.normal));
    if (material === palette) {
        // Core glTF normalized USHORT2 is four bytes per vertex. Remap only
        // retained vertices, keeping each triangle on a single swatch.
        const uv = new Uint16Array(count * 2).fill(32768);
        let offset = 0;
        for (const p of parts) {
            const u = Math.round(65535 * (p.swatch + .5) / swatches.size);
            for (const v of p.ids) uv[2 * remap[offset + v]] = u;
            offset += p.pos.length / 3;
        }
        prim.setAttribute('TEXCOORD_0', doc.createAccessor().setType('VEC2').setNormalized(true)
            .setArray(uv).setBuffer(buffer));
    } else if (material.getBaseColorTexture()) prim.setAttribute('TEXCOORD_0', pack(p => p.uv, 2));
    for (let t = 0; t < mesh.getWeights().length; t++) {
        prim.addTarget(doc.createPrimitiveTarget().setAttribute('POSITION', pack(p => p.targets[t])));
    }
    mesh.addPrimitive(prim);
}

const batches = new Map();
for (const node of root.listNodes()) {
    const mesh = node.getMesh(), part = node.getName();
    if (!mesh || batches.has(mesh)) continue;
    const groups = new Map();
    batches.set(mesh, groups);
    function append(mat, geometry) {
        if (!geometry.ids.length) return;
        if (!protectedMaterial(mat) && !mat.getBaseColorTexture()) {
            assert(!mat.getMetallicRoughnessTexture() && mat.getEmissiveFactor().every(x => x === 0));
            if (!swatches.has(mat)) swatches.set(mat, swatches.size);
            geometry.swatch = swatches.get(mat);
            mat = palette;
        }
        if (!groups.has(mat)) groups.set(mat, []);
        groups.get(mat).push(geometry);
    }
    for (const p of mesh.listPrimitives()) {
        const m = p.getMaterial(), name = m.getName(), target = surface(part, m);
        const pos = p.getAttribute('POSITION').getArray(), normal = p.getAttribute('NORMAL').getArray();
        const uv = target.getBaseColorTexture() ? p.getAttribute('TEXCOORD_0').getArray() : null;
        const targets = p.listTargets().map(t => t.getAttribute('POSITION').getArray());
        assert(targets.length === mesh.getWeights().length);
        const bay = part === 'body' && isInsert(name, p.getAttribute('POSITION'));
        if (part === 'antenna') {
            for (let i = 0; i < pos.length; i++) pos[i] += .00115 * normal[i];
        }
        if (part.startsWith('window_')) tuckGlass(pos, targets, node.getWorldTranslation()[2]);
        const [trim, raw] = splitTrim(part, name, bay, pos, p.getIndices().getArray());
        if (trim.length) {
            checkFacing(part, pos, normal, trim);
            append(name === 'black_plastic' ? charcoal : target, {ids: trim, pos, normal, uv, targets});
        }
        const indices = !raw.length || uv || targets.length ? raw : weld(raw, pos, normal);
        const [main, bowl] = faces(part, name, bay, pos, normal, indices);
        orientSheets(part, name, bay, pos, normal, main);
        for (const [batch, mat] of [[main, target], [bowl, materials.get('tail_bowl')]]) {
            if (!batch.length) continue;
            const ids = reduce(batch, pos, normal, uv, budget(part, name, bay));
            if (!ids.length) continue;
            if (name === 'glass' || name === 'windscreen') checkFacing(part, pos, normal, ids);
            append(mat, {ids, pos, normal, uv, targets});
            if (part === 'body' && !bay && (name === 'rubber' || name === 'paint')) {
                append(materials.get('black_plastic'), archLiner(pos, normal, ids, name === 'paint'));
            }
        }
        for (const t of p.listTargets()) t.dispose();
        p.dispose();
    }
    if (part.startsWith('rim16_')) append(materials.get('rubber'), wheelBacking(part.endsWith('L') ? 1 : -1));
}

// Rims inherit wheel spin with an identity local transform. The calipers
// must never spin: front ones steer separately, rear ones share a fixed
// parent outside the sprung chassis. Retain all original node transforms.
const animated = new Set(root.listAnimations().flatMap(a => a.listChannels().map(ch => ch.getTargetNode())));
const folded = new Map();
function foldStatic(from, into, dx = 0) {
    assert(!animated.has(from) && !from.getMesh().getWeights().length && !into.getMesh().getWeights().length);
    const groups = batches.get(from.getMesh());
    if (groups) {
        assert(groups.size === 1 && groups.has(palette));
        for (const p of groups.get(palette)) {
            if (dx) for (let i = 0; i < p.pos.length; i += 3) p.pos[i] += dx;
            batches.get(into.getMesh()).get(palette).push(p);
        }
        folded.set(from.getMesh(), into.getMesh());
        batches.delete(from.getMesh());
    } else {
        // A shared rear rim is already part of the corresponding shared wheel.
        assert.equal(folded.get(from.getMesh()), into.getMesh());
    }
    from.setMesh(null);
}
for (const corner of ['FL', 'FR', 'RL', 'RR']) {
    const rim = nodes.get('rim16_' + corner), wheel = nodes.get('wheel_' + corner);
    assert.equal(rim.getParentNode(), wheel);
    assert.deepEqual(rim.getMatrix(), [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]);
    foldStatic(rim, wheel);
}
const left = nodes.get('knuckle_RL'), right = nodes.get('knuckle_RR');
assert.equal(left.getParentNode(), right.getParentNode());
assert(!animated.has(left));
for (const n of [left, right]) {
    assert.deepEqual(n.getRotation(), [0, 0, 0, 1]);
    assert.deepEqual(n.getScale(), [1, 1, 1]);
}
assert.deepEqual(left.getTranslation().slice(1), right.getTranslation().slice(1));
foldStatic(right, left, right.getTranslation()[0] - left.getTranslation()[0]);

await buildPalette();
for (const [mesh, groups] of batches) for (const [material, parts] of groups) emit(mesh, material, parts);
for (const mesh of root.listMeshes()) if (!batches.has(mesh)) {
    for (const p of mesh.listPrimitives()) p.dispose();
    mesh.dispose();
}
for (const item of [...root.listMaterials(), ...root.listTextures(), ...root.listAccessors()]) {
    if (item.listParents().every(parent => parent === root)) item.dispose();
}
const result = await io.writeBinary(doc);
const check = (await io.readBinary(result)).getRoot();
assert.deepEqual(contract(check), original);
assert.equal(check.listExtensionsUsed().length, 0);
const centres = new Set(Array.from(swatches.values(), i => Math.round(65535 * (i + .5) / swatches.size)));
const seen = new Set();
for (const mesh of check.listMeshes()) {
    const ps = mesh.listPrimitives();
    assert.equal(new Set(ps.map(p => p.getMaterial())).size, ps.length);
    for (const p of ps) {
        const ids = p.getIndices().getArray(), uv = p.getAttribute('TEXCOORD_0'), mat = p.getMaterial();
        assert(ids instanceof Uint16Array);
        assert.equal(!!uv, !!mat.getBaseColorTexture());
        assert.equal(!!uv, !!mat.getMetallicRoughnessTexture(), mat.getName());
        assert.equal(p.listTargets().length, mesh.getWeights().length);
        if (protectedMaterial(mat) || mat.getName() === 'detail_a') continue;
        assert.equal(mat.getName(), palette.getName());
        const coords = uv.getArray();
        assert(uv.getNormalized() && coords instanceof Uint16Array);
        for (let i = 0; i < ids.length; i += 3) {
            const u = coords[2*ids[i]];
            assert(centres.has(u) && u === coords[2*ids[i+1]] && u === coords[2*ids[i+2]],
                'Triangle crosses palette swatches on ' + mesh.getName());
            seen.add(u);
        }
    }
}
assert.deepEqual(seen, centres);
const report = await validator.validateBytes(result);
if (report.issues.numErrors || report.issues.numWarnings) throw Error(JSON.stringify(report.issues, null, 2));
console.log('Khronos glTF Validator: 0 errors, 0 warnings');
await writeFile(output, result);
summarize('Validated output', check, result);

function summarize(label, scene, bytes) {
    function count(meshes) {
        const ps = meshes.flatMap(m => m.listPrimitives());
        return {
            vertices: ps.reduce((n, p) => n + p.getAttribute('POSITION').getCount(), 0),
            triangles: ps.reduce((n, p) => n + p.getIndices().getCount() / 3, 0),
            primitives: ps.length,
            protected: ps.filter(p => protectedMaterial(p.getMaterial())).length,
        };
    }
    console.log(label, {
        bytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex'),
        stored: count(scene.listMeshes()),
        perNode: count(scene.listNodes().map(n => n.getMesh()).filter(Boolean)),
        nodes: scene.listNodes().length, meshes: scene.listMeshes().length,
        materials: scene.listMaterials().length, doubleSided: scene.listMaterials().filter(m => m.getDoubleSided()).length,
        textures: scene.listTextures().map(t => t.getSize().join('x')), animations: scene.listAnimations().length,
    });
}

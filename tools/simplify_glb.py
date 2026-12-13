#!/usr/bin/env python3
"""Makes a lite car model from a full export (usage: simplify_glb.py [src.glb [dst.glb]]).

The head unit's GPU is slow with triangles, so surfaces are simplified with meshoptimizer for as long
as they stay within a few millimetres of the original (about 1 cm is one pixel on its screen), taking
the shading normals into account so curved paint does not crinkle. Morphing and textured parts are
left alone. Needs: pip install numpy meshoptimizer
"""
import ctypes, json, struct, sys
from pathlib import Path
import numpy as np
from meshoptimizer._loader import lib

ROOT = Path(__file__).resolve().parent.parent
SRC = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "dump/model/car.orig.glb"
DST = Path(sys.argv[2]) if len(sys.argv) > 2 else ROOT / "launcher/app/src/main/assets/model/car.glb"

# How far the surface may move, in metres, by material. What is seen close up gets less.
ERROR = {"paint": 0.006, "chrome": 0.006, "silver": 0.005, "rubber": 0.025, "black_plastic": 0.0015,
         "cap_lion": 0.01, "lion": 0.005, "cabin_dark": 0.015, "glass": 0.006}
OTHER_ERROR = 0.01
# The ribs and lettering on the boot lid are only millimetres high, and the rear window sits close over
# its trim: simplified like the rest, ribs and letters smear and dark patches show through the glass
FINE_ERROR = 0.0008
LAMP_ERROR = 0.004
# Wheels and trim are exported faceted, which stops any simplification: they are joined by position
# alone and get new normals afterwards, kept sharp across edges bent more than CREASE. Not the rims:
# their shine depends on the exported normals.
REBUILT = {"rubber", "silver", "black_plastic", "cap_lion", "lion"}
CREASE = np.cos(np.radians(32))
LOCK_BORDER = 1  # meshopt_SimplifyLockBorder: a part's rim stays put, or hairline cracks open to its neighbours
ABSOLUTE = 4  # meshopt_SimplifyErrorAbsolute

# Called directly: the Python wrapper leaves the C argument types undeclared, which crashes
SIMPLIFY = lib.meshopt_simplifyWithAttributes
SIMPLIFY.restype = ctypes.c_size_t
SIMPLIFY.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_size_t, ctypes.c_void_p, ctypes.c_size_t,
                     ctypes.c_size_t, ctypes.c_void_p, ctypes.c_size_t, ctypes.c_void_p, ctypes.c_size_t,
                     ctypes.c_void_p, ctypes.c_size_t, ctypes.c_float, ctypes.c_uint, ctypes.c_void_p]

DTYPE = {5121: "<u1", 5123: "<u2", 5125: "<u4", 5126: "<f4"}
SIZE = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}

data = SRC.read_bytes()
jlen = struct.unpack("<I", data[12:16])[0]
g = json.loads(data[20:20 + jlen])
blob = data[28 + jlen:]
extra = []


def read(i):
    a = g["accessors"][i]
    v = g["bufferViews"][a["bufferView"]]
    dt, n = np.dtype(DTYPE[a["componentType"]]), SIZE[a["type"]]
    start = v.get("byteOffset", 0) + a.get("byteOffset", 0)
    stride = v.get("byteStride", n * dt.itemsize)
    data = blob if start < len(blob) else blob + b"".join(extra)  # or what accessor() has added
    raw = np.frombuffer(data, np.uint8, stride * (a["count"] - 1) + n * dt.itemsize, start)
    rows = np.lib.stride_tricks.sliding_window_view(raw, n * dt.itemsize)[::stride]
    return np.frombuffer(rows.tobytes(), dt).reshape(a["count"], n)


def accessor(array, kind, component, target, bounds=False):
    offset = len(blob) + sum(map(len, extra))
    raw = array.tobytes()
    extra.append(raw + b"\0" * (-len(raw) % 4))
    g["bufferViews"].append({"buffer": 0, "byteOffset": offset, "byteLength": len(raw), "target": target})
    a = {"bufferView": len(g["bufferViews"]) - 1, "componentType": component, "count": len(array), "type": kind}
    if bounds:
        a["min"], a["max"] = array.min(0).tolist(), array.max(0).tolist()
    g["accessors"].append(a)
    return len(g["accessors"]) - 1


def creased(pos, idx):
    """Normals from the faces around each vertex, splitting it where they disagree."""
    face = np.cross(pos[idx[:, 1]] - pos[idx[:, 0]], pos[idx[:, 2]] - pos[idx[:, 0]])  # length: area
    unit = face / np.maximum(np.linalg.norm(face, axis=1, keepdims=True), 1e-12)
    around = [[] for _ in pos]
    for t, corners in enumerate(idx):
        for c, v in enumerate(corners):
            around[v].append((t, c))
    new_pos, new_nrm, new_idx = [], [], idx.copy()
    for v, uses in enumerate(around):
        groups = []  # [summed normal, uses], largest faces first
        for t, c in sorted(uses, key=lambda use: -np.dot(face[use[0]], face[use[0]])):
            for group in groups:
                if np.dot(unit[t], group[0]) > CREASE * np.linalg.norm(group[0]):
                    group[0] += face[t]
                    group[1].append((t, c))
                    break
            else:
                groups.append([face[t].copy(), [(t, c)]])
        for total, members in groups:
            for t, c in members:
                new_idx[t, c] = len(new_pos)
            new_pos.append(pos[v])
            new_nrm.append(total / max(np.linalg.norm(total), 1e-12))
    return np.array(new_pos, np.float32), np.array(new_nrm, np.float32), new_idx


def simplify(prim, error, rebuild):
    pos = read(prim["attributes"]["POSITION"]).astype(np.float32)
    nrm = read(prim["attributes"]["NORMAL"]).astype(np.float32)
    idx = read(prim["indices"]).ravel().astype(np.uint32)
    # Join vertices that are the same to the eye; the export repeats most of them
    key = np.round(pos * 10000)
    if not rebuild:
        key = np.concatenate([key, np.round(nrm * 50)], axis=1)
    _, first, same = np.unique(key.astype(np.int32), axis=0, return_index=True, return_inverse=True)
    pos, nrm = np.ascontiguousarray(pos[first]), np.ascontiguousarray(nrm[first])
    idx = np.ascontiguousarray(same.ravel()[idx].astype(np.uint32))
    out = np.empty_like(idx)
    uints, floats = ctypes.POINTER(ctypes.c_uint), ctypes.POINTER(ctypes.c_float)
    weights = np.full(3, 0.0 if rebuild else 0.15, np.float32)
    floor = min(len(idx), max(36, len(idx) // 36 * 3))  # a small part must not vanish
    count = SIMPLIFY(out.ctypes.data_as(uints), idx.ctypes.data_as(uints), len(idx),
                     pos.ctypes.data_as(floats), len(pos), 12, nrm.ctypes.data_as(floats), 12,
                     weights.ctypes.data_as(floats), 3, None, floor, error,
                     ABSOLUTE if rebuild else ABSOLUTE | LOCK_BORDER, None)
    idx = out[:count].reshape(-1, 3)
    idx = idx[(idx[:, 0] != idx[:, 1]) & (idx[:, 1] != idx[:, 2]) & (idx[:, 0] != idx[:, 2])]
    used, idx = np.unique(idx, return_inverse=True)
    idx = idx.reshape(-1, 3)
    pos, nrm = pos[used], nrm[used]
    if rebuild:
        pos, nrm, idx = creased(pos, idx)
    idx = idx.ravel()
    itype, kind = (5123, "<u2") if len(pos) <= 65535 else (5125, "<u4")
    prim["indices"] = accessor(idx.astype(kind), "SCALAR", itype, 34963)
    prim["attributes"] = {"POSITION": accessor(pos.astype("<f4"), "VEC3", 5126, 34962, True),
                          "NORMAL": accessor(nrm.astype("<f4"), "VEC3", 5126, 34962)}


def count():
    prims = [p for n in g["nodes"] if "mesh" in n for p in g["meshes"][n["mesh"]]["primitives"]]
    return (sum(g["accessors"][p["indices"]]["count"] // 3 for p in prims),
            sum(g["accessors"][p["attributes"]["POSITION"]]["count"] for p in prims))


before = count()
rims = {n["mesh"] for n in g["nodes"] if n.get("name", "").startswith("rim16_")}
fine = {n["mesh"] for n in g["nodes"] if n.get("name") in ("boot", "roof_rear")}
for m, mesh in enumerate(g["meshes"]):
    for prim in mesh["primitives"]:
        name = g["materials"][prim["material"]]["name"]
        small = g["accessors"][prim["indices"]]["count"] < 600  # little to gain, and a rod or badge soon breaks
        if small or "targets" in prim or set(prim["attributes"]) != {"POSITION", "NORMAL"}:
            continue
        error = LAMP_ERROR if name.startswith("light_") else ERROR.get(name, OTHER_ERROR)
        if m in fine:
            error = FINE_ERROR
        simplify(prim, error, name in REBUILT and not (m in rims and name == "silver"))
after = count()

# The antenna is thinner than a pixel on the unit's screen, which draws as a broken line
ANTENNA_RADIUS = 0.009
for node in g["nodes"]:
    if node.get("name") == "antenna":
        for p in g["meshes"][node["mesh"]]["primitives"]:
            pos = read(p["attributes"]["POSITION"]).astype(np.float64)
            centre = pos.mean(0)
            axis = np.linalg.svd(pos - centre)[2][0]
            along = centre + np.outer((pos - centre) @ axis, axis)
            out = pos - along
            radius = np.linalg.norm(out, axis=1, keepdims=True)
            pos = along + out * np.maximum(radius, ANTENNA_RADIUS) / np.maximum(radius, 1e-9)
            p["attributes"]["POSITION"] = accessor(pos.astype("<f4"), "VEC3", 5126, 34962, True)

# Looks, tuned for the app's shaders and studio (launcher/materials, CarStageView).
# Rims get a silver of their own, less of a mirror: on a standing wheel a mirror shows the dark floor.
silver = next(i for i, m in enumerate(g["materials"]) if m["name"] == "silver")
g["materials"].append({**g["materials"][silver], "name": "rim_silver", "pbrMetallicRoughness":
                       {"baseColorFactor": [0.6, 0.61, 0.64, 1], "metallicFactor": 0.7, "roughnessFactor": 0.4}})
for m in rims:
    for p in g["meshes"][m]["primitives"]:
        if p["material"] == silver:
            p["material"] = len(g["materials"]) - 1
# Tail lamps. The lens is clear enough to show the reflector and bowl inside, which are red themselves:
# the app's blending cannot tint what is behind a lens, and silver through red looks pink.
def material(name, copy_of, colour, metallic, roughness):
    pbr = {"baseColorFactor": colour, "metallicFactor": metallic, "roughnessFactor": roughness}
    g["materials"].append({**copy_of, "name": name, "pbrMetallicRoughness": pbr})
    return len(g["materials"]) - 1


for node in g["nodes"]:
    if node.get("name") != "body":
        continue
    prims = g["meshes"][node["mesh"]]["primitives"]
    for p in list(prims):
        m = g["materials"][p["material"]]
        if m["name"] == "light_tail" and m.get("alphaMode") == "BLEND":
            p["material"] = material("light_tail", m, [0.6, 0.006, 0.004, 0.5], 0, 0.07)
        elif m["name"] == "light_tail":
            p["material"] = material("light_tail", m, [0.85, 0.05, 0.035, 1], 1, 0.22)
        elif m["name"] == "chrome":  # the part of it at the back corners is the lamps' bowls
            pos = read(p["attributes"]["POSITION"])
            idx = read(p["indices"]).reshape(-1, 3)
            centre = pos[idx].mean(1)
            bowl = (centre[:, 2] < -1.2) & (np.abs(centre[:, 0]) > 0.5)
            kind, itype = ("<u2", 5123) if len(pos) <= 65535 else ("<u4", 5125)
            p["indices"] = accessor(idx[~bowl].ravel().astype(kind), "SCALAR", itype, 34963)
            prims.append({**p, "material": material("tail_bowl", m, [0.5, 0.018, 0.012, 1], 0.85, 0.28),
                          "indices": accessor(idx[bowl].ravel().astype(kind), "SCALAR", itype, 34963)})
            print("tail bowl triangles", int(bowl.sum()), "of", len(idx))


# Keep only the buffer data something still points at
whole = blob + b"".join(extra)
used = []
for mesh in g["meshes"]:
    for p in mesh["primitives"]:
        used += [p["indices"], *p["attributes"].values()]
        for target in p.get("targets", []):
            used += target.values()
for a in g.get("animations", []):
    for s in a["samplers"]:
        used += [s["input"], s["output"]]
used = sorted(set(used))
assert not g.get("skins") and all("sparse" not in g["accessors"][i] for i in used)
views = sorted({g["accessors"][i]["bufferView"] for i in used}
               | {im["bufferView"] for im in g.get("images", []) if "bufferView" in im})
packed, new_views = bytearray(), []
for v in views:
    view = dict(g["bufferViews"][v])
    start = view.get("byteOffset", 0)
    view["byteOffset"] = len(packed)
    packed += whole[start:start + view["byteLength"]]
    packed += b"\0" * (-len(packed) % 4)
    new_views.append(view)
vmap = {v: n for n, v in enumerate(views)}
amap = {a: n for n, a in enumerate(used)}
g["accessors"] = [dict(g["accessors"][i], bufferView=vmap[g["accessors"][i]["bufferView"]]) for i in used]
for mesh in g["meshes"]:
    for p in mesh["primitives"]:
        p["indices"] = amap[p["indices"]]
        p["attributes"] = {k: amap[v] for k, v in p["attributes"].items()}
        if "targets" in p:
            p["targets"] = [{k: amap[v] for k, v in t.items()} for t in p["targets"]]
for a in g.get("animations", []):
    for s in a["samplers"]:
        s["input"], s["output"] = amap[s["input"]], amap[s["output"]]
for im in g.get("images", []):
    if "bufferView" in im:
        im["bufferView"] = vmap[im["bufferView"]]
g["bufferViews"], g["buffers"] = new_views, [{"byteLength": len(packed)}]

text = json.dumps(g, separators=(",", ":")).encode()
text += b" " * (-len(text) % 4)
DST.write_bytes(struct.pack("<III", 0x46546C67, 2, 28 + len(text) + len(packed))
                + struct.pack("<II", len(text), 0x4E4F534A) + text
                + struct.pack("<II", len(packed), 0x004E4942) + bytes(packed))
print(f"triangles {before[0]} -> {after[0]}, vertices {before[1]} -> {after[1]}, {DST.stat().st_size // 1024} KB")

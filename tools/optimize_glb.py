#!/usr/bin/env python3
"""Makes a GLB lighter for the head unit: shrinks textures larger than 1024 px and stores each
identical image only once, so it is decoded and uploaded to the GPU once. Needs Pillow.
Usage: python3 tools/optimize_glb.py model.glb   (rewrites the file in place; run after a new model export)"""
import hashlib
import io
import json
import struct
import sys

from PIL import Image

LARGEST = 1024  # the car is only about 450 px wide on screen

path = sys.argv[1]
data = open(path, "rb").read()
json_length = struct.unpack_from("<I", data, 12)[0]
gltf = json.loads(data[20:20 + json_length])
binary = data[20 + json_length + 8:]
views = gltf["bufferViews"]


def contents(view):
    start = view.get("byteOffset", 0)
    return binary[start:start + view["byteLength"]]


def shrunk(png):
    """The image scaled to fit LARGEST, or None if it fits already."""
    image = Image.open(io.BytesIO(png))
    if max(image.size) <= LARGEST:
        return None
    scale = LARGEST / max(image.size)
    size = tuple(max(1, round(side * scale)) for side in image.size)
    # Channel by channel: colours under transparent pixels matter where a material ignores alpha
    bands = [band.resize(size, Image.LANCZOS) for band in image.split()]
    out = io.BytesIO()
    Image.merge(image.mode, bands).save(out, "PNG", optimize=True)
    return out.getvalue()


images, seen, renumber, replaced = [], {}, {}, {}
for number, image in enumerate(gltf["images"]):
    original = contents(views[image["bufferView"]])
    key = hashlib.sha256(original).digest()
    if key not in seen:
        seen[key] = len(images)
        images.append(image)
        smaller = shrunk(original)
        if smaller:
            replaced[image["bufferView"]] = smaller
    renumber[number] = seen[key]
removed = len(gltf["images"]) - len(images)
if not removed and not replaced:
    sys.exit("nothing to do")
for texture in gltf["textures"]:
    texture["source"] = renumber[texture["source"]]

# Keep only the buffer views still referred to, and pack them again
used = sorted({a["bufferView"] for a in gltf["accessors"] if "bufferView" in a} | {i["bufferView"] for i in images})
assert not any("sparse" in a for a in gltf["accessors"]), "sparse accessors are not handled"
packed, new_views, new_index = bytearray(), [], {}
for old in used:
    packed += b"\0" * (-len(packed) % 4)
    new_index[old] = len(new_views)
    data_here = replaced.get(old) or contents(views[old])
    new_views.append({**views[old], "byteOffset": len(packed), "byteLength": len(data_here)})
    packed += data_here
packed += b"\0" * (-len(packed) % 4)
for item in gltf["accessors"] + images:
    if "bufferView" in item:
        item["bufferView"] = new_index[item["bufferView"]]
gltf.update(images=images, bufferViews=new_views, buffers=[{"byteLength": len(packed)}])

text = json.dumps(gltf, separators=(",", ":")).encode()
text += b" " * (-len(text) % 4)
with open(path, "wb") as out:
    out.write(struct.pack("<4sII", b"glTF", 2, 12 + 8 + len(text) + 8 + len(packed)))
    out.write(struct.pack("<I4s", len(text), b"JSON") + text)
    out.write(struct.pack("<I4s", len(packed), b"BIN\0") + packed)
print(f"shrank {len(replaced)} images, removed {removed} duplicates: {len(data)} -> {12 + 16 + len(text) + len(packed)} bytes")

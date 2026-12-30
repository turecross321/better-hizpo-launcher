#!/usr/bin/env python3
"""
Builds compact offline .hspd speed-limit packs from OpenStreetMap Overpass API.

Usage:
  python3 tools/speed_pack.py --bbox 59.18,17.85,59.42,18.25 --region se_stockholm -o dump/se_stockholm.hspd
"""
import argparse
import json
import math
import os
import re
import struct
import time
import urllib.parse
import urllib.request
import zlib

HALF_WORLD = 20037508.342789244
ZOOM = 14
QUANT_EXTENT = 4096.0
HEADER_SIZE = 68
MAGIC = 0x44505348  # "HSPD" LE
VERSION = 1

BIT_ONEWAY = 1 << 0
BIT_UNCERTAIN = 1 << 1
BIT_BIDIR_SPLIT = 1 << 2
BIT_PRIORITY_ROAD = 1 << 3

PRIORITY_ROAD_VALUES = {"designated", "yes", "yes_unposted"}

OVERPASS_URLS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
]

IMPLICIT_MAXSPEED = {
    "SE:urban": 50,
    "SE:rural": 70,
    "SE:motorway": 110,
    "SE:trunk": 90,
}

UNCERTAIN_VALUES = {"signals", "variable", "walk", "none"}


def lon_to_xm(lon):
    return lon * HALF_WORLD / 180.0


def lat_to_ym(lat):
    lat = max(-85.05112878, min(85.05112878, lat))
    s = math.sin(math.radians(lat))
    return HALF_WORLD * math.log((1.0 + s) / (1.0 - s)) / (2.0 * math.pi)


def lon_to_tile_x(lon):
    return int(math.floor((lon + 180.0) / 360.0 * (1 << ZOOM)))


def lat_to_tile_y(lat):
    r = math.radians(lat)
    return int(math.floor((1.0 - math.log(math.tan(r) + 1.0 / math.cos(r)) / math.pi) / 2.0 * (1 << ZOOM)))


def parse_maxspeed(val):
    if not val:
        return None
    v = val.strip()
    if v in IMPLICIT_MAXSPEED:
        return IMPLICIT_MAXSPEED[v]
    if v.lower() in UNCERTAIN_VALUES:
        return 0
    m = re.match(r"^(\d+)(?:\s*km/h)?$", v, re.IGNORECASE)
    if m:
        kph = int(m.group(1))
        return kph if 5 <= kph <= 250 else None
    m = re.match(r"^(\d+)\s*mph$", v, re.IGNORECASE)
    if m:
        kph = round(int(m.group(1)) * 1.60934)
        return kph if 5 <= kph <= 250 else None
    return None


def fetch_overpass(bbox):
    s, w, n, e = bbox
    query = f"""
[out:json][timeout:60];
(
  way["highway"]["maxspeed"]({s},{w},{n},{e});
  way["highway"]["maxspeed:forward"]({s},{w},{n},{e});
  way["highway"]["maxspeed:backward"]({s},{w},{n},{e});
  way["highway"]["priority_road"]({s},{w},{n},{e});
);
out body geom;
"""
    data = urllib.parse.urlencode({"data": query}).encode("utf-8")
    last_err = None
    for url in OVERPASS_URLS:
        try:
            req = urllib.request.Request(url, data=data, headers={"User-Agent": "hizpo-launcher/1.0"})
            with urllib.request.urlopen(req, timeout=75) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except Exception as ex:
            last_err = ex
    raise RuntimeError(f"Overpass fetch failed: {last_err}")


def load_pbf(pbf_path, bbox=None):
    import osmium

    elements = []
    class WayHandler(osmium.SimpleHandler):
        def way(self, w):
            tags = w.tags
            if "highway" not in tags:
                return
            if ("maxspeed" not in tags
                    and "maxspeed:forward" not in tags
                    and "maxspeed:backward" not in tags
                    and tags.get("priority_road", "").strip().lower() not in PRIORITY_ROAD_VALUES):
                return
            geom = []
            for n in w.nodes:
                if n.location.valid():
                    geom.append({"lat": n.location.lat, "lon": n.location.lon})
            if len(geom) < 2:
                return
            if bbox is not None:
                s, w_lon, n_lat, e_lon = bbox
                if not any(s <= pt["lat"] <= n_lat and w_lon <= pt["lon"] <= e_lon for pt in geom):
                    return
            elements.append({
                "type": "way",
                "tags": {k: v for k, v in tags},
                "geometry": geom,
            })

    WayHandler().apply_file(pbf_path, locations=True, idx="flex_mem")
    return elements


def encode_pack(elements, bbox, region_id, out_path):
    if bbox is not None:
        s, w, n, e = bbox
        min_tx = lon_to_tile_x(w)
        max_tx = lon_to_tile_x(e)
        min_ty = lat_to_tile_y(n)
        max_ty = lat_to_tile_y(s)
    else:
        all_lats = [pt["lat"] for el in elements for pt in el.get("geometry", ())]
        all_lons = [pt["lon"] for el in elements for pt in el.get("geometry", ())]
        if not all_lats:
            raise SystemExit("No speed-tagged ways found")
        min_tx = lon_to_tile_x(min(all_lons))
        max_tx = lon_to_tile_x(max(all_lons))
        min_ty = lat_to_tile_y(max(all_lats))
        max_ty = lat_to_tile_y(min(all_lats))

    tile_size_m = (2.0 * HALF_WORLD) / (1 << ZOOM)
    tiles = {}

    for el in elements:
        if el.get("type") != "way":
            continue
        geom = el.get("geometry") or []
        if len(geom) < 2:
            continue
        tags = el.get("tags") or {}
        oneway_tag = tags.get("oneway", "")
        oneway = oneway_tag in ("yes", "true", "1") or (
            tags.get("highway") == "motorway" and oneway_tag != "no"
        )
        uncertain = "maxspeed:conditional" in tags
        priority_road = tags.get("priority_road", "").strip().lower() in PRIORITY_ROAD_VALUES

        fwd = parse_maxspeed(tags.get("maxspeed:forward"))
        rev = parse_maxspeed(tags.get("maxspeed:backward"))
        base = parse_maxspeed(tags.get("maxspeed"))

        if fwd is None:
            fwd = base
        if rev is None:
            rev = base

        if fwd == 0 or rev == 0:
            uncertain = True
        if not uncertain and (fwd is None or fwd <= 0):
            if not priority_road:
                continue
            fwd = 0
            rev = 0

        flags = 0
        if oneway:
            flags |= BIT_ONEWAY
        if priority_road:
            flags |= BIT_PRIORITY_ROAD
        if uncertain:
            flags |= BIT_UNCERTAIN
            fwd = 0
            rev = 0
        elif not oneway and fwd > 0 and rev is not None and rev != fwd:
            flags |= BIT_BIDIR_SPLIT
        else:
            rev = 0

        pts_xm_ym = [(lon_to_xm(pt["lon"]), lat_to_ym(pt["lat"])) for pt in geom]
        w_min_x = min(p[0] for p in pts_xm_ym)
        w_max_x = max(p[0] for p in pts_xm_ym)
        w_min_y = min(p[1] for p in pts_xm_ym)
        w_max_y = max(p[1] for p in pts_xm_ym)

        t_x0 = max(min_tx, int(math.floor((w_min_x - 25.0 + HALF_WORLD) / tile_size_m)))
        t_x1 = min(max_tx, int(math.floor((w_max_x + 25.0 + HALF_WORLD) / tile_size_m)))
        t_y0 = max(min_ty, int(math.floor((HALF_WORLD - (w_max_y + 25.0)) / tile_size_m)))
        t_y1 = min(max_ty, int(math.floor((HALF_WORLD - (w_min_y - 25.0)) / tile_size_m)))

        for ty in range(t_y0, t_y1 + 1):
            for tx in range(t_x0, t_x1 + 1):
                tile_x0 = -HALF_WORLD + tx * tile_size_m
                tile_y0 = HALF_WORLD - ty * tile_size_m
                qpts = []
                for xm, ym in pts_xm_ym:
                    qx = int(round((xm - tile_x0) / tile_size_m * QUANT_EXTENT))
                    qy = int(round((tile_y0 - ym) / tile_size_m * QUANT_EXTENT))
                    qx = max(-32767, min(32767, qx))
                    qy = max(-32767, min(32767, qy))
                    qpts.append((qx, qy))
                tiles.setdefault((tx, ty), []).append((fwd, rev, flags, qpts))

    blobs = bytearray()
    index_entries = []
    for (tx, ty) in sorted(tiles.keys(), key=lambda k: ((k[0] << 32) | (k[1] & 0xFFFFFFFF))):
        ways = tiles[(tx, ty)]
        if len(ways) > 65535:
            ways = ways[:65535]
        raw = bytearray(struct.pack("<H", len(ways)))
        for fwd, rev, flags, qpts in ways:
            raw.extend(struct.pack("<BBBH", fwd & 0xFF, rev & 0xFF, flags & 0xFF, len(qpts)))
            for qx, qy in qpts:
                raw.extend(struct.pack("<hh", qx, qy))
        comp = zlib.compressobj(level=6, wbits=-zlib.MAX_WBITS)
        cbytes = comp.compress(bytes(raw)) + comp.flush()
        rel_off = len(blobs)
        blobs.extend(cbytes)
        key = (tx << 32) | (ty & 0xFFFFFFFF)
        index_entries.append((key, rel_off, len(cbytes)))

    index_entries.sort(key=lambda e: struct.unpack("<q", struct.pack("<Q", e[0]))[0])
    index_offset = HEADER_SIZE + len(blobs)
    region_bytes = region_id.encode("ascii")[:16].ljust(16, b"\x00")
    hdr = struct.pack(
        "<IIIq16siiiiiiQ",
        MAGIC,
        VERSION,
        0,
        int(time.time()),
        region_bytes,
        min_tx,
        min_ty,
        max_tx,
        max_ty,
        len(index_entries),
        len(index_entries),
        index_offset,
    )
    assert len(hdr) == HEADER_SIZE
    idx_buf = bytearray()
    for key, rel_off, clen in index_entries:
        idx_buf.extend(struct.pack("<QII", key, rel_off, clen))

    crc = zlib.crc32(hdr)
    crc = zlib.crc32(idx_buf, crc) & 0xFFFFFFFF

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(hdr)
        f.write(blobs)
        f.write(idx_buf)
        f.write(struct.pack("<I", crc))
    print(f"Wrote {out_path}: {len(index_entries)} tiles, {os.path.getsize(out_path)} bytes")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bbox", help="south,west,north,east (required for Overpass, optional for --pbf)")
    ap.add_argument("--pbf", help="input .osm.pbf file (requires pyosmium)")
    ap.add_argument("--region", required=True, help="regionId (<=16 ASCII chars)")
    ap.add_argument("-o", "--out", required=True, help="output .hspd file")
    args = ap.parse_args()
    bbox = None
    if args.bbox:
        bbox = [float(x) for x in args.bbox.split(",")]
        if len(bbox) != 4:
            raise SystemExit("Expected 4 comma-separated floats for --bbox")
    if args.pbf:
        elements = load_pbf(args.pbf, bbox)
    else:
        if bbox is None:
            raise SystemExit("--bbox is required when not using --pbf")
        elements = fetch_overpass(bbox).get("elements", [])
    encode_pack(elements, bbox, args.region, args.out)


if __name__ == "__main__":
    main()

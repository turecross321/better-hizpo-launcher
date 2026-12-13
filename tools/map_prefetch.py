#!/usr/bin/env python3
"""Loads map tiles on this computer and puts them in the head unit's tile cache, for places the unit will not have seen.

The unit has no SIM, and with a wireless Android Auto phone its Wi-Fi is the hotspot, so in the car it has no
internet: the driving view's map can only come from tiles it already holds. It fetches a ring of tiles around
wherever it is when it is online (at home, on Wi-Fi); this is for the rest.

    tools/map_prefetch.py --around 60.17 24.94 --radius-km 15          # a circle
    tools/map_prefetch.py --drives dump/drives/*.tsv --margin-km 5     # everywhere the recorder has been, plus a margin
    tools/map_prefetch.py --drives dump/drives/*.tsv --dry-run         # only count

Tiles are OpenFreeMap's (OpenStreetMap data, no key), zoom 14, kept in dump/maptiles on this computer and pushed to
the app's files (root shell). Needs the unit on ADB over Wi-Fi like the other tools.
"""
import argparse, concurrent.futures, json, math, os, re, subprocess, sys, urllib.request

Z = 14
URL = "https://tiles.openfreemap.org/planet/latest/%d/%d/%d.pbf"
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
CACHE = os.path.join(ROOT, "dump", "maptiles")
PKG = "dev.hizpo.launcher"


def tile_of(lat, lon):
    n = 2 ** Z
    x = int((lon + 180.0) / 360.0 * n)
    y = int((1.0 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2.0 * n)
    return max(0, min(n - 1, x)), max(0, min(n - 1, y))


def tile_km(lat):
    return 40075.0 * math.cos(math.radians(lat)) / (2 ** Z)


def tiles_around(lat, lon, radius_km):
    cx, cy = tile_of(lat, lon)
    r = int(math.ceil(radius_km / tile_km(lat)))
    return {(cx + dx, cy + dy) for dx in range(-r, r + 1) for dy in range(-r, r + 1)}


def tiles_from_drives(paths, margin_km):
    pts = set()
    for path in paths:
        with open(path, errors="replace") as f:
            for line in f:
                if "\tgps\t" not in line:
                    continue
                m = re.search(r"lat=(-?[\d.]+) lon=(-?[\d.]+)", line)
                if m:
                    pts.add(tile_of(float(m.group(1)), float(m.group(2))))
    if not pts:
        sys.exit("no GPS fixes found in the recordings")
    lat0 = 60.0  # only for the size of the margin in tiles; close enough at these latitudes
    r = int(math.ceil(margin_km / tile_km(lat0)))
    out = set()
    for x, y in pts:
        for dx in range(-r, r + 1):
            for dy in range(-r, r + 1):
                out.add((x + dx, y + dy))
    return out


def tiles_from_routes(paths, margin_km):
    out = set()
    for path in paths:
        with open(path, encoding="utf-8") as f:
            points = json.load(f)["polyline"]
        for a, b in zip(points, points[1:]):
            # Sample at less than half a tile so long geometry segments cannot skip tiles.
            length_km = math.hypot((b[0]-a[0])*111.32, (b[1]-a[1])*111.32*math.cos(math.radians(a[0])))
            count = max(1, math.ceil(length_km / (tile_km(a[0]) * .4)))
            for i in range(count + 1):
                t = i / count
                lat, lon = a[0]+t*(b[0]-a[0]), a[1]+t*(b[1]-a[1])
                out.update(tiles_around(lat, lon, margin_km))
    return out


def fetch(tile):
    x, y = tile
    path = os.path.join(CACHE, "%d_%d_%d.pbf" % (Z, x, y))
    if os.path.exists(path):
        return path, 0
    req = urllib.request.Request(URL % (Z, x, y), headers={"User-Agent": "hizpo-launcher-prefetch/1.0"})
    with urllib.request.urlopen(req, timeout=30) as r:
        data = r.read()
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.rename(tmp, path)
    return path, len(data)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--around", nargs=2, type=float, metavar=("LAT", "LON"))
    ap.add_argument("--radius-km", type=float, default=10.0)
    ap.add_argument("--drives", nargs="+", metavar="TSV")
    ap.add_argument("--routes", nargs="+", metavar="JSON", help="route corpus files")
    ap.add_argument("--margin-km", type=float, default=5.0)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--no-push", action="store_true", help="only fill dump/maptiles")
    args = ap.parse_args()

    tiles = set()
    if args.around:
        tiles |= tiles_around(args.around[0], args.around[1], args.radius_km)
    if args.drives:
        tiles |= tiles_from_drives(args.drives, args.margin_km)
    if args.routes:
        tiles |= tiles_from_routes(args.routes, args.margin_km)
    if not tiles:
        ap.error("give --around, --drives or --routes")
    missing = [t for t in tiles if not os.path.exists(os.path.join(CACHE, "%d_%d_%d.pbf" % (Z, t[0], t[1])))]
    print("%d tiles (%d not on this computer yet), about %d MB to fetch" % (len(tiles), len(missing), len(missing) * 60 // 1024))
    if args.dry_run:
        return
    os.makedirs(CACHE, exist_ok=True)
    done = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:  # polite: a few at a time
        for _, size in pool.map(fetch, sorted(missing)):
            done += 1
            if done % 25 == 0 or done == len(missing):
                print("  fetched %d / %d" % (done, len(missing)))
    if args.no_push:
        return
    unit = os.environ.get("HEAD_UNIT", "192.168.1.143") + ":5555"
    adb = ["adb", "-s", unit]
    subprocess.run(["adb", "connect", unit], check=True, stdout=subprocess.DEVNULL)
    uid = subprocess.run(adb + ["shell", "stat -c %u /data/data/" + PKG], check=True, capture_output=True, text=True).stdout.strip()
    stage = "/data/local/tmp/maptiles"
    subprocess.run(adb + ["shell", "rm -rf %s; mkdir -p %s" % (stage, stage)], check=True)
    files = [os.path.join(CACHE, "%d_%d_%d.pbf" % (Z, x, y)) for x, y in sorted(tiles)]
    # one push of the folder is much faster than one per file
    subprocess.run(adb + ["push", CACHE + "/.", stage], check=True, stdout=subprocess.DEVNULL)
    dest = "/data/data/%s/files/maptiles" % PKG
    subprocess.run(adb + ["shell", "mkdir -p %s && cp -n %s/*.pbf %s/ && chown -R %s:%s %s && chmod 660 %s/*.pbf && rm -rf %s"
                          % (dest, stage, dest, uid, uid, dest, dest, stage)], check=True)
    print("pushed to %s on the unit" % unit)


if __name__ == "__main__":
    main()

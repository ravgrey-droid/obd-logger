#!/usr/bin/env python3
"""
OSM → компактний файл «дорога → обмеження швидкості» для Sandero Logbook.

Використання:
    build.py roads.osm.pbf places.osm.pbf OUT_DIR LABEL [cams.osm.pbf]

roads.osm.pbf  — дороги (osmium tags-filter w/highway=...), з вузлами
places.osm.pbf — населені пункти (place=city,town,village,hamlet), з вузлами

Вихід (OUT_DIR):
    speedmap_<LABEL>.bin   — бінарний файл (формат нижче)
    speedmap_<LABEL>.zip   — він же в zip (так його качатиме застосунок) + speedcams_<LABEL>.csv
    speedcams_<LABEL>.csv  — камери контролю швидкості з OSM (highway=speed_camera):
                             lat,lon,maxspeed,direction,name
    stats_<LABEL>.json     — статистика
    stats_<LABEL>.md       — те саме для підсумку GitHub Actions

Формат v1 (усі цілі — varint, координати — градуси × 1e5, ~1 м):
    "SPDM" | версія=1
    кількість доріг
      для кожної: клас (байт) | ліміт км/год (байт, 0 = невідомо) | джерело (байт)
                  | кількість точок | lat0 lon0 (zigzag, абсолютні) | далі zigzag-дельти
    кількість полігонів населених пунктів
      для кожного: тип (байт) | кількість точок | точки як вище
    кількість точкових населених пунктів (без полігона)
      для кожного: тип (байт) | lat lon (zigzag)

Джерело ліміту: 1 — тег maxspeed, 2 — зона (zone:maxspeed / source:maxspeed / maxspeed:type),
                0 — невідомо (застосунок бере правило: у населеному пункті 50, поза ним 90,
                    автомагістраль 130, житлова зона 20).
"""
import json
import math
import os
import re
import struct
import sys
import zipfile
from collections import Counter

import osmium

HIGHWAY_CLASSES = [
    "motorway", "motorway_link", "trunk", "trunk_link", "primary", "primary_link",
    "secondary", "secondary_link", "tertiary", "tertiary_link",
    "unclassified", "residential", "living_street",
    "service",  # 14 — дворові проїзди, парковки (зб. 23): лише для мапи, ліміт і прив'язка їх не беруть
]
CLASS_ID = {c: i + 1 for i, c in enumerate(HIGHWAY_CLASSES)}
PLACE_ID = {"city": 1, "town": 2, "village": 3, "hamlet": 4}

# Українські зональні значення (OSM wiki: Default speed limits, UA)
ZONE = {
    "ua:urban": 50, "ua:rural": 90, "ua:motorway": 130, "ua:living_street": 20,
    "ua:trunk": 110, "ua:dual_carriageway": 110, "ua:zone20": 20, "ua:zone30": 30,
}

SIMPLIFY_M = 3.0  # допуск спрощення ліній, метри


def parse_speed(v):
    """'50' / '50 mph' / '50;70' / 'UA:urban' / 'walk' → км/год або None."""
    if not v:
        return None
    v = v.strip().lower()
    if v in ZONE:
        return ZONE[v]
    if v == "walk":
        return 5
    if v in ("none", "signals", "variable"):
        return None
    vals = []
    for part in re.split(r"[;|]", v):
        m = re.match(r"^\s*(\d+(?:\.\d+)?)\s*(mph|km/h|kmh)?\s*$", part)
        if m:
            x = float(m.group(1))
            if m.group(2) == "mph":
                x *= 1.609
            vals.append(int(round(x)))
    return min(vals) if vals else None


def limit_for(tags):
    s = parse_speed(tags.get("maxspeed"))
    if s:
        return s, 1
    fw, bw = parse_speed(tags.get("maxspeed:forward")), parse_speed(tags.get("maxspeed:backward"))
    if fw or bw:
        return min(x for x in (fw, bw) if x), 1
    for k in ("zone:maxspeed", "source:maxspeed", "maxspeed:type"):
        s = parse_speed(tags.get(k))
        if s:
            return s, 2
    return 0, 0


# ---------------- геометрія ----------------

def rdp(pts, eps_m):
    """Спрощення Дугласа–Пекера в локальних метрах (точки — (lat, lon) у градусах)."""
    if len(pts) < 3:
        return pts
    lat0 = math.radians(pts[0][0])
    kx = 111320.0 * math.cos(lat0)
    ky = 110540.0
    xy = [((p[1] - pts[0][1]) * kx, (p[0] - pts[0][0]) * ky) for p in pts]
    keep = [False] * len(pts)
    keep[0] = keep[-1] = True
    stack = [(0, len(pts) - 1)]
    while stack:
        a, b = stack.pop()
        ax, ay = xy[a]
        bx, by = xy[b]
        dx, dy = bx - ax, by - ay
        L = math.hypot(dx, dy)
        best, bi = -1.0, -1
        for i in range(a + 1, b):
            px, py = xy[i]
            d = abs(dy * px - dx * py + bx * ay - by * ax) / L if L > 0 else math.hypot(px - ax, py - ay)
            if d > best:
                best, bi = d, i
        if best > eps_m:
            keep[bi] = True
            stack.append((a, bi))
            stack.append((bi, b))
    return [p for p, k in zip(pts, keep) if k]


def length_km(pts):
    s = 0.0
    for (a1, o1), (a2, o2) in zip(pts, pts[1:]):
        s += math.hypot((o2 - o1) * 111.32 * math.cos(math.radians(a1)), (a2 - a1) * 110.54)
    return s


# ---------------- кодування ----------------

def varint(n, out):
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return


def zz(n):
    return (n << 1) ^ (n >> 63)


def put_points(pts, out):
    varint(len(pts), out)
    plat = plon = 0
    for i, (la, lo) in enumerate(pts):
        ila, ilo = int(round(la * 1e5)), int(round(lo * 1e5))
        if i == 0:
            varint(zz(ila), out)
            varint(zz(ilo), out)
        else:
            varint(zz(ila - plat), out)
            varint(zz(ilo - plon), out)
        plat, plon = ila, ilo


# ---------------- читання OSM ----------------

class Roads(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.items = []
        self.stats = Counter()
        self.km = Counter()
        self.limits = Counter()

    def way(self, w):
        hw = w.tags.get("highway")
        if hw not in CLASS_ID:
            return
        try:
            pts = [(n.lat, n.lon) for n in w.nodes if n.location.valid()]
        except osmium.InvalidLocationError:
            return
        if len(pts) < 2:
            return
        lim, src = limit_for(w.tags)
        km = length_km(pts)
        simp = rdp(pts, SIMPLIFY_M)
        self.items.append((CLASS_ID[hw], lim, src, simp))
        self.stats["ways"] += 1
        self.stats["points_raw"] += len(pts)
        self.stats["points"] += len(simp)
        key = {1: "tag", 2: "zone", 0: "none"}[src]
        self.stats["ways_" + key] += 1
        self.km["all"] += km
        self.km[key] += km
        if lim:
            self.limits[lim] += 1


class Places(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.polys = []
        self.points = []
        self.with_area = set()

    def area(self, a):
        t = PLACE_ID.get(a.tags.get("place"))
        if not t:
            return
        for outer in a.outer_rings():
            pts = [(n.lat, n.lon) for n in outer if n.location.valid()]
            if len(pts) >= 4:
                self.polys.append((t, rdp(pts, SIMPLIFY_M * 3)))
        self.with_area.add(a.tags.get("name", ""))

    def node(self, n):
        t = PLACE_ID.get(n.tags.get("place"))
        if t and n.location.valid():
            self.points.append((t, n.tags.get("name", ""), n.location.lat, n.location.lon))


class Cams(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.rows = []

    def node(self, n):
        if n.tags.get("highway") == "speed_camera" and n.location.valid():
            self.rows.append((
                round(n.location.lat, 6), round(n.location.lon, 6),
                parse_speed(n.tags.get("maxspeed")) or "",
                (n.tags.get("direction") or n.tags.get("camera:direction") or "").replace(",", " "),
                (n.tags.get("name") or n.tags.get("ref") or "").replace(",", " "),
            ))


def main():
    roads_pbf, places_pbf, out_dir, label = sys.argv[1:5]
    cams_pbf = sys.argv[5] if len(sys.argv) > 5 else None
    os.makedirs(out_dir, exist_ok=True)

    r = Roads()
    r.apply_file(roads_pbf, locations=True, idx="flex_mem")
    p = Places()
    p.apply_file(places_pbf, locations=True, idx="flex_mem")
    point_only = [(t, la, lo) for t, name, la, lo in p.points if name not in p.with_area]

    out = bytearray(b"SPDM")
    varint(1, out)
    varint(len(r.items), out)
    for cls, lim, src, pts in r.items:
        out += struct.pack("BBB", cls, lim, src)
        put_points(pts, out)
    varint(len(p.polys), out)
    for t, pts in p.polys:
        out.append(t)
        put_points(pts, out)
    varint(len(point_only), out)
    for t, la, lo in point_only:
        out.append(t)
        varint(zz(int(round(la * 1e5))), out)
        varint(zz(int(round(lo * 1e5))), out)

    binp = os.path.join(out_dir, f"speedmap_{label}.bin")
    with open(binp, "wb") as f:
        f.write(out)
    zipp = os.path.join(out_dir, f"speedmap_{label}.zip")
    cams = Cams()
    if cams_pbf:
        cams.apply_file(cams_pbf)
    camp = os.path.join(out_dir, f"speedcams_{label}.csv")
    with open(camp, "w") as f:
        f.write("lat,lon,maxspeed,direction,name\n")
        for r_ in cams.rows:
            f.write(",".join(str(x) for x in r_) + "\n")
    with zipfile.ZipFile(zipp, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        z.write(binp, os.path.basename(binp))
        z.write(camp, os.path.basename(camp))

    km = r.km
    st = {
        "label": label,
        "roads": r.stats["ways"],
        "roads_with_maxspeed_tag": r.stats["ways_tag"],
        "roads_with_zone": r.stats["ways_zone"],
        "roads_unknown": r.stats["ways_none"],
        "km_total": round(km["all"]),
        "km_tag_pct": round(100 * km["tag"] / km["all"], 1) if km["all"] else 0,
        "km_zone_pct": round(100 * km["zone"] / km["all"], 1) if km["all"] else 0,
        "points_raw": r.stats["points_raw"],
        "points_simplified": r.stats["points"],
        "place_polygons": len(p.polys),
        "place_points_only": len(point_only),
        "bin_bytes": os.path.getsize(binp),
        "zip_bytes": os.path.getsize(zipp),
        "top_limits": dict(r.limits.most_common(12)),
        "speed_cameras": len(cams.rows),
        "speed_cameras_with_maxspeed": sum(1 for c in cams.rows if c[2] != ""),
    }
    with open(os.path.join(out_dir, f"stats_{label}.json"), "w") as f:
        json.dump(st, f, ensure_ascii=False, indent=1)
    mb = lambda b: f"{b / 1048576:.1f} МБ"
    md = (
        f"### {label}\n"
        f"| Показник | Значення |\n|---|---|\n"
        f"| Доріг | {st['roads']:,} ({st['km_total']:,} км) |\n"
        f"| З тегом maxspeed | {st['roads_with_maxspeed_tag']:,} доріг, {st['km_tag_pct']} % довжини |\n"
        f"| З зоною (UA:urban тощо) | {st['roads_with_zone']:,} доріг, {st['km_zone_pct']} % довжини |\n"
        f"| Без даних (правило 50/90) | {st['roads_unknown']:,} доріг |\n"
        f"| Точок до / після спрощення | {st['points_raw']:,} / {st['points_simplified']:,} |\n"
        f"| Населені пункти: полігони / лише точки | {st['place_polygons']:,} / {st['place_points_only']:,} |\n"
        f"| **Розмір .bin** | **{mb(st['bin_bytes'])}** |\n"
        f"| **Розмір .zip** | **{mb(st['zip_bytes'])}** |\n"
        f"| Найчастіші ліміти | {st['top_limits']} |\n"
        f"| Камер швидкості (OSM) | {st['speed_cameras']} (з лімітом: {st['speed_cameras_with_maxspeed']}) |\n"
    )
    with open(os.path.join(out_dir, f"stats_{label}.md"), "w") as f:
        f.write(md)
    print(md)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Знаходить межу області (admin_level=4) в OSM і пише її як GeoJSON для `osmium extract -p`.

Використання: boundary.py adm4.osm.pbf "<частина назви>" out.geojson
Збіг шукається в name, name:uk, name:en (без урахування регістру).
"""
import json
import sys

import osmium


class Finder(osmium.SimpleHandler):
    def __init__(self, needles):
        super().__init__()
        self.needles = [n.lower() for n in needles]
        self.geo = osmium.geom.GeoJSONFactory()
        self.found = []

    def area(self, a):
        if a.tags.get("admin_level") != "4":
            return
        names = " | ".join(a.tags.get(k, "") for k in ("name", "name:uk", "name:en"))
        if any(n in names.lower() for n in self.needles):
            try:
                self.found.append((names, json.loads(self.geo.create_multipolygon(a))))
            except Exception as e:  # пошкоджена геометрія
                print("skip", names, e, file=sys.stderr)


def main():
    src, needle, out = sys.argv[1], sys.argv[2], sys.argv[3]
    needles = [s.strip() for s in needle.split(",") if s.strip()]
    f = Finder(needles)
    f.apply_file(src, locations=True)
    if not f.found:
        sys.exit(f"Межу не знайдено: {needles}")
    names, geom = f.found[0]
    print("Знайдено:", names)
    with open(out, "w") as fp:
        json.dump({"type": "Feature", "properties": {"name": names}, "geometry": geom}, fp)


if __name__ == "__main__":
    main()

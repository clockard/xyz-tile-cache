#!/usr/bin/env python3
"""System test of a deployed xyz-tile-cache (JWT mode, with the local Keycloak realm's test users).

Exercises the live API end to end: platform and CSP, layer CRUD and ACLs, every tile source type,
the elevation API and Cesium terrain, GeoTIFF uploads (DEM and imagery, auto-detected and forced),
a preload, an export/import round trip, offline mode and stats; then upstream politeness, cache
purges, MBTiles/PMTiles exports, personal API tokens and the offline geocoder (an uploaded
synthetic OSM extract, searched and reverse-geocoded through /nominatim, then exported in a zip
package, deleted and imported back). Prints PASS/FAIL per check and a
summary; exits non-zero if any check fails.

It creates only systest-* layers, preloads and geocoder areas and removes them at the end, and always switches
offline mode back off. It needs network access (live tile sources, AWS Terrain Tiles).

Usage (from the repo root, with the stack up: docker compose up -d && scripts/keycloak/setup.sh):

    python3 scripts/systest.py http://localhost:8383 http://localhost:8080 <dems-dir> <notdems-dir>

Requires the Python `requests` package.

Test data (GeoTIFFs; create once, anywhere outside the repo):

  <dems-dir>/rainier-south-1m-2km.tif      USGS 3DEP 1 m lidar, 2 km square south of Mt Rainier
  <dems-dir>/rainier-summit-10m-20km.tif   USGS 3DEP 10 m (1/3 arc-second) around the summit
  <notdems-dir>/rgb-photo.tif              3-band 8-bit image (any small RGB GeoTIFF)

  mkdir -p dems notdems
  docker run --rm -v "$PWD":/w -w /w alpine:3.24.4 sh -c '
    apk add -q --no-cache gdal gdal-tools >/dev/null
    gdal_translate -q -projwin 594000 5174000 596000 5172000 -co COMPRESS=DEFLATE -co PREDICTOR=3 \
      /vsicurl/https://prd-tnm.s3.amazonaws.com/StagedProducts/Elevation/1m/Projects/WA_CentralWildfire_D22/TIFF/USGS_1M_10_x59y518_WA_CentralWildfire_D22.tif \
      dems/rainier-south-1m-2km.tif
    gdal_translate -q -projwin -121.89 46.94 -121.63 46.76 -co COMPRESS=DEFLATE -co PREDICTOR=3 \
      /vsicurl/https://prd-tnm.s3.amazonaws.com/StagedProducts/Elevation/13/TIFF/current/n47w122/USGS_13_n47w122.tif \
      dems/rainier-summit-10m-20km.tif
    gdal_create -of GTiff -outsize 256 256 -bands 3 -burn 100 -burn 150 -burn 200 \
      -a_srs EPSG:4326 -a_ullr -121.8 46.8 -121.7 46.7 notdems/rgb-photo.tif'
"""
import gzip
import io
import json
import struct
import sys
import time
import zipfile

import requests

BASE, KC, DEMS, NOTDEMS = sys.argv[1:5]
results = []


def check(section, name, ok, detail=""):
    results.append((section, name, bool(ok), detail))
    print(f"{'PASS' if ok else 'FAIL'}  [{section}] {name}" + (f"  -- {detail}" if detail else ""))


def token(user):
    r = requests.post(
        f"{KC}/realms/xyz-tile-cache/protocol/openid-connect/token",
        data={"grant_type": "password", "client_id": "xyz-tile-cache", "username": user,
              "password": "password"}, timeout=15)
    r.raise_for_status()
    return {"Authorization": "Bearer " + r.json()["access_token"]}


ALICE, CAROL, DAN = token("alice"), token("carol"), token("dan")
S = requests.Session()


def get(path, headers=None, **kw):
    return S.get(BASE + path, headers=headers or {}, timeout=120, **kw)


def tile_xy(lat, lng, z):
    import math
    n = 2 ** z
    x = int((lng + 180) / 360 * n)
    y = int((1 - math.log(math.tan(math.radians(lat)) + 1 / math.cos(math.radians(lat))) / math.pi) / 2 * n)
    return x, y


def is_png(b):
    return b[:8] == b"\x89PNG\r\n\x1a\n"


def poll(path, headers, done=("DONE", "FAILED"), timeout=300):
    t0 = time.time()
    while time.time() - t0 < timeout:
        r = get(path, headers)
        if r.status_code == 200 and r.json().get("status") in done:
            return r.json()
        time.sleep(2)
    return get(path, headers).json()


created_layers, created_preloads, created_areas = [], [], []

# A tiny made-up town for the geocoder checks (OSM XML; the image's GDAL reads it like a PBF).
SYSTEST_OSM = """<?xml version="1.0" encoding="UTF-8"?>
<osm version="0.6" generator="systest">
<node id="1" version="1" lat="40.0000000" lon="-100.0000000"><tag k="place" v="town"/><tag k="name" v="Systestville"/></node>
<node id="2" version="1" lat="40.0000000" lon="-100.0100000"/>
<node id="3" version="1" lat="40.0000000" lon="-99.9900000"/>
<way id="10" version="1"><nd ref="2"/><nd ref="3"/><tag k="highway" v="residential"/><tag k="name" v="Probe Street"/></way>
<node id="4" version="1" lat="40.0003000" lon="-100.0010000"><tag k="amenity" v="cafe"/><tag k="name" v="Assertion Cafe"/><tag k="addr:housenumber" v="7"/></node>
</osm>
"""
try:
    # ── A. Platform ───────────────────────────────────────────────────────────
    sec = "platform"
    r = get("/actuator/health")
    check(sec, "actuator health UP", r.status_code == 200 and r.json().get("status") == "UP", r.text[:80])
    check(sec, "/health OK", get("/health").json() == {"status": "OK"})
    ac = get("/auth/config").json()
    check(sec, "auth config is jwt with issuer", ac.get("mode") == "jwt" and ac.get("issuerUri"), str(ac))
    check(sec, "offline is false", get("/config/offline").json().get("offline") is False)
    for p in ["/", "/js/main.js", "/js/view3d.js", "/js/toolbar.js", "/js/geocoder.js", "/vendor/manifest.json",
              "/vendor/cesium/Cesium.js", "/vendor/maplibre-gl/maplibre-gl.mjs", "/ol/ol.js"]:
        check(sec, f"GET {p} 200", get(p).status_code == 200)
    csp = get("/index.html").headers.get("Content-Security-Policy", "")
    check(sec, "CSP header (script-src self, keycloak in connect-src)",
          "script-src 'self' 'wasm-unsafe-eval'" in csp and "connect-src 'self' http://localhost:8080" in csp, csp[:120])
    check(sec, "actuator prometheus needs admin", get("/actuator/prometheus").status_code == 401
          and get("/actuator/prometheus", ALICE).status_code == 200)

    # ── B. Layers CRUD + ACL ──────────────────────────────────────────────────
    sec = "layers"
    anon_layers = {l["id"] for l in get("/layers").json()}
    check(sec, "anonymous GET /layers", len(anon_layers) > 10, f"{len(anon_layers)} layers")
    osm = {"id": "systest-osm", "name": "Systest OSM", "sourceType": "XYZ", "maxZoom": 19,
           "urlTemplate": "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
           "headers": {"Referer": "https://www.osmap.us/"}}
    check(sec, "POST /layers without token -> 401", S.post(BASE + "/layers", json=osm).status_code == 401)
    check(sec, "POST /layers as dan (no admin) -> 403", S.post(BASE + "/layers", json=osm, headers=DAN).status_code == 403)
    r = S.post(BASE + "/layers", json=osm, headers=ALICE)
    check(sec, "POST /layers as alice -> 201", r.status_code == 201, r.text[:100])
    created_layers.append("systest-osm")
    r = S.post(BASE + "/layers", json=osm, headers=ALICE)
    check(sec, "duplicate id -> 409 with {\"error\": ...}", r.status_code == 409
          and r.headers.get("Content-Type", "").startswith("application/json")
          and bool(r.json().get("error")), r.text[:100])
    check(sec, "invalid id -> 400", S.post(BASE + "/layers", json={**osm, "id": "../x"}, headers=ALICE).status_code == 400)
    check(sec, "invalid sourceResolution -> 400", S.post(BASE + "/layers", json={**osm, "id": "systest-badres",
          "sourceInfo": {"encoding": "terrarium", "sourceResolution": {"min": 30, "max": 3}}}, headers=ALICE).status_code == 400)
    check(sec, "invalid encoding -> 400", S.post(BASE + "/layers", json={**osm, "id": "systest-badenc",
          "sourceInfo": {"encoding": "rgb"}}, headers=ALICE).status_code == 400)
    r = S.put(BASE + "/layers/systest-osm", json={**osm, "name": "Systest OSM renamed"}, headers=ALICE)
    check(sec, "PUT /layers/{id} -> 200 and renamed", r.status_code == 200 and
          any(l["id"] == "systest-osm" and l["name"] == "Systest OSM renamed" for l in get("/layers").json()))
    r = get("/tilesZXY/systest-osm/3/1/2.png")
    check(sec, "new layer serves a tile", r.status_code == 200 and is_png(r.content), r.headers.get("Content-Type"))
    priv = {**osm, "id": "systest-private", "name": "Systest private", "allowedGroups": ["team-imagery"]}
    check(sec, "POST private layer -> 201", S.post(BASE + "/layers", json=priv, headers=ALICE).status_code == 201)
    created_layers.append("systest-private")
    t = "/tilesZXY/systest-private/2/1/1.png"
    check(sec, "private tile: anonymous 401", get(t).status_code == 401)
    check(sec, "private tile: dan 403", get(t, DAN).status_code == 403)
    check(sec, "private tile: carol (team-imagery) 200", get(t, CAROL).status_code == 200)
    check(sec, "private tile: alice (admin) 200", get(t, ALICE).status_code == 200)
    check(sec, "private layer hidden from anonymous /layers",
          "systest-private" not in {l["id"] for l in get("/layers").json()}
          and "systest-private" in {l["id"] for l in get("/layers", CAROL).json()})

    # ── C. Tiles across source types ──────────────────────────────────────────
    sec = "tiles"
    for name, path in [("XYZ osm (ZXY)", "/tilesZXY/osm/4/2/5.png"),
                       ("XYZ osm (ZYX)", "/tilesZYX/osm/4/5/2.png"),
                       ("WMTS REST topo", "/tilesZXY/topo/5/5/11.png"),
                       ("WMTS KVP imagery-wmts", "/tilesZXY/imagery-wmts/5/5/11.png"),
                       ("STYLE seascape (rendered)", "/tilesZXY/seascape/3/1/2.png"),
                       ("PMTiles protomaps light flavor", "/tilesZXY/protomaps/3/1/2.png?style=light")]:
        r = get(path)
        ct = r.headers.get("Content-Type", "")
        check(sec, name, r.status_code == 200 and ct.startswith("image/") and len(r.content) > 100,
              f"{r.status_code} {ct} {len(r.content)}B")
    r = get("/tilesZXY/protomaps/3/1/2.pbf")
    check(sec, "PMTiles protomaps vector tile", r.status_code == 200 and len(r.content) > 100,
          f"{r.status_code} {r.headers.get('Content-Type')} {r.headers.get('Content-Encoding')}")
    check(sec, "out-of-range coordinate -> 404", get("/tilesZXY/osm/2/9/0.png").status_code == 404)
    check(sec, "above maxZoom -> 404", get("/tilesZXY/osm/23/0/0.png").status_code == 404)
    check(sec, "unknown layer -> 404", get("/tilesZXY/no-such-layer/1/0/0.png").status_code == 404)
    check(sec, "Cache-Control on tiles", "max-age" in get("/tilesZXY/osm/4/2/5.png").headers.get("Cache-Control", ""))
    tj = get("/layers/osm/tilejson").json()
    check(sec, "TileJSON osm", tj.get("tilejson") == "3.0.0" and tj["tiles"][0].endswith("/tilesZXY/osm/{z}/{x}/{y}.png"))
    r = get("/wmts/1.0.0/WMTSCapabilities.xml")
    check(sec, "WMTS capabilities", r.status_code == 200 and b"<Capabilities" in r.content and b"osm" in r.content)
    st = get("/layers/protomaps/styles").json()
    check(sec, "protomaps flavors listed", "light" in st.get("styles", []), str(st))

    # ── D. Elevation API + terrain ────────────────────────────────────────────
    sec = "elevation"
    r = S.get(BASE + "/v1/terrain?locations=46.8523,-121.7603|36.0544,-112.14", timeout=60)
    js = r.json() if r.ok else {}
    els = [x["elevation"] for x in js.get("results", [])]
    check(sec, "GET /v1 two points (raw '|')", r.status_code == 200 and len(els) == 2
          and 4300 < els[0] < 4400 and 2000 < els[1] < 2200, str(els))
    r = S.post(BASE + "/v1/terrain", json={"locations": [[46.8523, -121.7603], {"lat": 36.0544, "lng": -112.14}],
                                          "interpolation": "cubic"}, timeout=60)
    check(sec, "POST /v1 JSON (anonymous)", r.status_code == 200 and len(r.json()["results"]) == 2)
    r = S.post(BASE + "/v1/terrain", data={"locations": "46.8523,-121.7603"}, timeout=60)
    check(sec, "POST /v1 form", r.status_code == 200 and r.json()["results"][0]["elevation"] > 4000)
    r = get("/v1/terrain", params={"locations": "46.80,-121.90|46.90,-121.60", "samples": "5"})
    check(sec, "path with samples=5", r.status_code == 200 and len(r.json()["results"]) == 5)
    r = get("/v1/terrain", params={"locations": "_p~iF~ps|U_ulLnnqC_mqNvxq`@", "format": "geojson"})
    check(sec, "polyline + geojson", r.status_code == 200 and r.json().get("type") == "FeatureCollection"
          and len(r.json()["features"]) == 3)
    r = get("/v1/terrain", params={"locations": "1,1", "interpolation": "spline"})
    check(sec, "bad interpolation -> 400 INVALID_REQUEST", r.status_code == 400 and r.json()["status"] == "INVALID_REQUEST")
    r = get("/v1/no-such-dataset", params={"locations": "1,1"})
    check(sec, "unknown dataset -> 400", r.status_code == 400)
    r = get("/v1/osm", params={"locations": "1,1"})
    check(sec, "non-DEM layer -> 400", r.status_code == 400)
    r = get("/v1/terrain", params={"locations": "|".join(["1,1"] * 101)})
    check(sec, "over maxLocations -> 400", r.status_code == 400, r.json().get("error", "")[:60])
    ds = {d["name"]: d for d in get("/datasets").json()["results"]}
    t = ds.get("terrain", {})
    check(sec, "/datasets lists terrain with its properties", t.get("encoding") == "terrarium"
          and t.get("max_zoom") == 15 and t.get("display_name") and 4.7 < t.get("resolution", 0) < 4.8, str(t))
    if "source_resolution" in t:  # configured on the layer (application.yml default: 3-90 m)
        check(sec, "terrain source_resolution is a valid range",
              0 < t["source_resolution"]["min"] <= t["source_resolution"]["max"], str(t["source_resolution"]))
    lj = get("/layers/terrain/terrain/layer.json").json()
    check(sec, "terrain layer.json", lj.get("format") == "quantized-mesh-1.0" and lj.get("projection") == "EPSG:3857"
          and lj.get("version") == "1.2.0", f"version {lj.get('version')}")
    r = get("/layers/terrain/terrain/9/82/333.terrain",
            {"Accept": "application/vnd.quantized-mesh;extensions=octvertexnormals"})
    # requests already undoes Content-Encoding: gzip; decompress only if still gzipped.
    body = gzip.decompress(r.content) if r.content[:2] == b"\x1f\x8b" else r.content
    check(sec, "terrain tile sent gzip-encoded", r.headers.get("Content-Encoding") == "gzip")
    lo, hi = struct.unpack_from("<ff", body, 24)
    check(sec, "terrain tile (gzip, normals, heights)", r.status_code == 200 and "octvertexnormals" in
          r.headers.get("Content-Type", "") and -500 < lo < hi < 6000, f"{lo:.0f}..{hi:.0f} m (Puget Sound to Cascades)")
    r = get("/layers/terrain/terrain/0/0/0.terrain")
    raw = gzip.decompress(r.content) if r.content[:2] == b"\x1f\x8b" else r.content
    nverts = struct.unpack_from("<I", raw, 88)[0]
    check(sec, "zoom-0 mesh subdivided (round globe)", nverts > 100, f"{nverts} vertices")

    # ── E. GeoTIFF uploads ────────────────────────────────────────────────────
    sec = "geotiff"

    def upload(name, path, headers=ALICE, **params):
        with open(path, "rb") as f:
            return S.post(BASE + "/layers/geotiff", headers=headers, data={"name": name, **params},
                          files={"file": (path.rsplit("/", 1)[1], f, "image/tiff")}, timeout=600)

    with open(f"{DEMS}/rainier-south-1m-2km.tif", "rb") as f:
        r = S.post(BASE + "/layers/geotiff", data={"name": "systest-anon"},
                   files={"file": ("x.tif", f, "image/tiff")}, timeout=60)
    check(sec, "upload without token -> 401", r.status_code == 401)
    r = upload("systest-dem", f"{DEMS}/rainier-south-1m-2km.tif")
    created_layers.append("systest-dem")
    det = r.headers.get("X-GeoTIFF-Detected", "")
    check(sec, "DEM auto-detected as elevation", r.status_code == 201 and det.startswith("elevation;")
          and r.json().get("encoding") == "terrarium", f"{r.status_code} {det} maxZoom={r.json().get('maxZoom') if r.ok else ''}")
    r = get("/v1/systest-dem,terrain", params={"locations": "46.7055,-121.7576|46.85,-121.76"})
    res = r.json().get("results", []) if r.ok else []
    check(sec, "/v1 on uploaded DEM with terrain fallback", len(res) == 2 and res[0]["dataset"] == "systest-dem"
          and 800 < res[0]["elevation"] < 1600 and res[1]["dataset"] == "terrain", str([(x["dataset"], x["elevation"]) for x in res]))
    d = {x["name"]: x for x in get("/datasets").json()["results"]}.get("systest-dem", {})
    sr = d.get("source_resolution", {})
    check(sec, "uploaded DEM reports its native resolution (~1 m)", 0.9 < sr.get("min", 0) == sr.get("max") < 1.1, str(sr))
    at = {x["name"]: x for x in get("/datasets", params={"location": "46.7055,-121.7576"}).json()["results"]}
    check(sec, "/datasets?location inside the lidar lists it and terrain", {"systest-dem", "terrain"} <= set(at)
          and at["systest-dem"]["resolution"] < at["terrain"]["resolution"],
          str({k: (v.get("zoom"), v["resolution"]) for k, v in at.items()}))
    far = {x["name"] for x in get("/datasets", params={"location": "0.5,10.5"}).json()["results"]}
    check(sec, "/datasets?location elsewhere leaves the lidar out", "systest-dem" not in far and "terrain" in far, str(sorted(far)))
    tj = get("/layers/systest-dem/tilejson").json()
    check(sec, "DEM TileJSON has encoding", tj.get("encoding") == "terrarium", str(tj.get("maxzoom")))
    tx, ty = tile_xy(46.7055, -121.7576, 14)
    r = get(f"/layers/systest-dem/terrain/14/{tx}/{(1 << 14) - 1 - ty}.terrain")  # TMS row
    check(sec, "Cesium mesh from uploaded DEM", r.status_code == 200 and len(r.content) > 100, f"{r.status_code} {len(r.content)}B")
    r = upload("Systest RGB photo", f"{NOTDEMS}/rgb-photo.tif", id="systest-img")
    created_layers.append("systest-img")
    det = r.headers.get("X-GeoTIFF-Detected", "")
    check(sec, "RGB auto-detected as imagery", r.status_code == 201 and det.startswith("imagery;")
          and "encoding" not in r.json(), det)
    check(sec, "upload with id + display name", r.status_code == 201 and r.json().get("id") == "systest-img"
          and r.json().get("name") == "Systest RGB photo", r.text[:80])
    ix, iy = tile_xy(46.75, -121.75, 11)
    r = get(f"/tilesZXY/systest-img/11/{ix}/{iy}.png")
    check(sec, "imagery layer serves tiles", r.status_code == 200 and is_png(r.content), f"{r.status_code}")
    check(sec, "/v1 on imagery layer -> 400", get("/v1/systest-img", params={"locations": "46.75,-121.75"}).status_code == 400)
    r = upload("systest-dem10", f"{DEMS}/rainier-summit-10m-20km.tif", elevation="true", encoding="mapbox")
    created_layers.append("systest-dem10")
    check(sec, "forced elevation=true, encoding=mapbox", r.status_code == 201 and r.json().get("encoding") == "mapbox"
          and r.headers.get("X-GeoTIFF-Detected") == "elevation; requested")
    r = get("/v1/systest-dem10", params={"locations": "46.8523,-121.7603"})
    check(sec, "Rainier summit from uploaded 10 m DEM", r.ok and 4300 < r.json()["results"][0]["elevation"] < 4400,
          str(r.json()["results"][0]["elevation"]) if r.ok else r.text[:80])
    r = upload("systest-dem-as-img", f"{DEMS}/rainier-south-1m-2km.tif", elevation="false")
    created_layers.append("systest-dem-as-img")
    check(sec, "forced elevation=false (greyscale imagery)", r.status_code == 201 and "encoding" not in r.json()
          and r.headers.get("X-GeoTIFF-Detected") == "imagery; requested")
    with open(__file__, "rb") as f:  # any non-GeoTIFF will do
        r = S.post(BASE + "/layers/geotiff", headers=ALICE, data={"name": "systest-garbage"},
                   files={"file": ("garbage.tif", f, "image/tiff")}, timeout=60)
    check(sec, "non-GeoTIFF upload -> 422", r.status_code == 422, r.text[:80])

    # ── F. Preload ────────────────────────────────────────────────────────────
    sec = "preload"
    body = {"name": "systest-preload", "boundingBox": {"north": 46.9, "south": 46.8, "east": -121.7, "west": -121.8},
            "maxZoom": 8, "layers": ["systest-osm", "terrain"]}
    check(sec, "POST /preloads as dan -> 403", S.post(BASE + "/preloads", json=body, headers=DAN).status_code == 403)
    r = S.post(BASE + "/preloads", json=body, headers=ALICE)
    check(sec, "POST /preloads -> 202", r.status_code == 202, r.text[:80])
    if r.status_code == 202:
        pid = r.json()["id"]
        created_preloads.append(pid)
        p = poll(f"/preloads/{pid}", ALICE)
        prog = p.get("progress") or {}
        check(sec, "preload DONE with all tiles", p.get("status") == "DONE" and prog.get("completedTiles") == prog.get("totalTiles")
              and prog.get("failedTiles") == 0, f"{p.get('status')} {prog}")
        check(sec, "preload listed", pid in [x["id"] for x in get("/preloads", ALICE).json()])

    # ── G. Export / import round trip ─────────────────────────────────────────
    sec = "export/import"
    r = S.post(BASE + "/export", json={"layers": ["systest-dem", "systest-osm"],
                                        "boundingBox": {"north": 46.9, "south": 46.6, "east": -121.6, "west": -121.9},
                                        "maxZoom": 15}, headers=ALICE)
    check(sec, "POST /export -> 202", r.status_code == 202, r.text[:80])
    zip_bytes = None
    if r.status_code == 202:
        eid = r.json()["id"]
        e = poll(f"/exports/{eid}", ALICE)
        check(sec, "export DONE", e.get("status") == "DONE", str(e)[:120])
        d = get(f"/exports/{eid}/download", ALICE)
        check(sec, "download zip", d.status_code == 200 and d.headers.get("Content-Type", "").startswith("application/zip"))
        zip_bytes = d.content
        names = zipfile.ZipFile(io.BytesIO(zip_bytes)).namelist()
        dem_tiles = [n for n in names if n.startswith("systest-dem/") and n.endswith(".png")]
        osm_tiles = [n for n in names if n.startswith("systest-osm/") and n.endswith(".png")]
        lj = json.loads(zipfile.ZipFile(io.BytesIO(zip_bytes)).read("systest-dem/layer.json"))
        check(sec, "zip has both layers + layer.json (with encoding)", dem_tiles and osm_tiles and lj.get("encoding") == "terrarium",
              f"{len(dem_tiles)} DEM tiles, {len(osm_tiles)} osm tiles, {len(zip_bytes)//1024} KiB")
        check(sec, "job removed after download", get(f"/exports/{eid}", ALICE).status_code == 404)
    if zip_bytes:
        check(sec, "DELETE systest-dem", S.delete(BASE + "/layers/systest-dem", headers=ALICE).status_code in (200, 204))
        check(sec, "deleted DEM no longer a dataset",
              get("/v1/systest-dem", params={"locations": "46.7055,-121.7576"}).status_code == 400)
        r = S.post(BASE + "/import", headers=DAN, files={"file": ("e.zip", zip_bytes, "application/zip")})
        check(sec, "import as dan -> 403", r.status_code == 403)
        r = S.post(BASE + "/import", headers=ALICE, files={"file": ("e.zip", zip_bytes, "application/zip")}, timeout=300)
        ij = r.json() if r.ok else {}
        check(sec, "import as alice re-creates the DEM layer", r.status_code == 200 and "systest-dem" in ij.get("layersAdded", [])
              and ij.get("tilesWritten", 0) > 0, str(ij))
        r = get("/v1/systest-dem", params={"locations": "46.7055,-121.7576"})
        check(sec, "imported DEM answers /v1 again", r.ok and 800 < r.json()["results"][0]["elevation"] < 1600,
              r.text[:100])

    # ── H. Offline mode ───────────────────────────────────────────────────────
    sec = "offline"
    check(sec, "PUT /config/offline as dan -> 403", S.put(BASE + "/config/offline", json={"offline": True}, headers=DAN).status_code == 403)
    r = S.put(BASE + "/config/offline", json={"offline": True}, headers=ALICE)
    check(sec, "go offline", r.status_code == 200 and get("/config/offline").json()["offline"] is True)
    try:
        check(sec, "cached tile still served offline", get("/tilesZXY/systest-osm/3/1/2.png").status_code == 200)
        check(sec, "uncached tile 404 offline", get("/tilesZXY/systest-osm/18/100/100.png").status_code == 404)
        r = get("/v1/systest-dem", params={"locations": "46.7055,-121.7576"})
        check(sec, "uploaded DEM answers /v1 offline", r.ok and r.json()["results"][0]["elevation"] > 800)
        r = get("/v1/terrain", params={"locations": "46.85,-121.75"})
        check(sec, "preloaded terrain answers /v1 offline (z8 fallback)", r.ok and r.json()["results"][0]["elevation"],
              r.text[:100])
    finally:
        S.put(BASE + "/config/offline", json={"offline": False}, headers=ALICE)
    check(sec, "back online", get("/config/offline").json()["offline"] is False)

    # ── I. Stats ──────────────────────────────────────────────────────────────
    sec = "stats"
    s = get("/stats", ALICE).json()
    check(sec, "/stats totals and per-layer entries", s.get("cachedTiles", 0) > 0 and any(l["name"] == "systest-dem" for l in s["layers"]),
          f"cachedTiles={s.get('cachedTiles')} served={s.get('tilesServedByInstance')}")
    check(sec, "/stats hides private layer from anonymous",
          not any(l["name"] == "systest-private" for l in get("/stats").json()["layers"]))

    # ── J. Upstream politeness (roadmap 2) ────────────────────────────────────
    sec = "politeness"
    osm_layer = next((l for l in get("/layers").json() if l["id"] == "osm"), {})
    check(sec, "bundled osm layer forbids preloads", (osm_layer.get("policy") or {}).get("preloadAllowed") is False,
          str(osm_layer.get("policy")))
    r = S.post(BASE + "/preloads", json={**body, "name": "systest-osm-bulk", "layers": ["osm"]}, headers=ALICE)
    check(sec, "preload of osm -> 400", r.status_code == 400, r.text[:100])
    s = get("/stats", ALICE).json()
    check(sec, "/stats reports upstream counters",
          all("upstreamRequests" in l and "upstreamThrottled" in l for l in s["layers"]))

    # ── K. Purge (roadmap 1) ──────────────────────────────────────────────────
    sec = "purge"
    check(sec, "purge as dan -> 403", S.delete(BASE + "/layers/systest-osm/tiles", headers=DAN).status_code == 403)
    before = next((l["cachedTiles"] for l in get("/stats", ALICE).json()["layers"] if l["name"] == "systest-osm"), 0)
    r = S.delete(BASE + "/layers/systest-osm/tiles", params={"bbox": "-121.8,46.8,-121.7,46.9", "minZoom": 8},
                 headers=ALICE)
    check(sec, "DELETE /layers/{id}/tiles?bbox -> 202", r.status_code == 202, r.text[:100])
    if r.status_code == 202:
        job = poll(f"/layers/systest-osm/tiles/purges/{r.json()['id']}", ALICE)
        after = next((l["cachedTiles"] for l in get("/stats", ALICE).json()["layers"] if l["name"] == "systest-osm"), 0)
        check(sec, "purge DONE and inventory shrank", job.get("status") == "DONE" and after == before - job.get("deletedTiles", -1),
              f"deleted {job.get('deletedTiles')}, {before} -> {after}")
    check(sec, "purge of an uploaded LOCAL layer -> 400",
          S.delete(BASE + "/layers/systest-img/tiles", headers=ALICE).status_code == 400)

    # ── L. MBTiles / PMTiles export (roadmap 3) ───────────────────────────────
    sec = "archive export"
    for fmt, ctype, magic in (("pmtiles", "application/vnd.pmtiles", b"PMTiles"),
                              ("mbtiles", "application/vnd.sqlite3", b"SQLite format 3")):
        r = S.post(BASE + "/export", json={"layers": ["systest-osm"], "format": fmt, "maxZoom": 6}, headers=ALICE)
        check(sec, f"POST /export format={fmt} -> 202", r.status_code == 202, r.text[:80])
        if r.status_code == 202:
            eid = r.json()["id"]
            poll(f"/exports/{eid}", ALICE)
            d = get(f"/exports/{eid}/download", ALICE)
            check(sec, f"{fmt} download is one {fmt} file",
                  d.status_code == 200 and d.headers.get("Content-Type", "").startswith(ctype) and d.content.startswith(magic),
                  f"{d.status_code} {d.headers.get('Content-Type')} {len(d.content)}B")

    # ── M. Personal API tokens (roadmap 5) ────────────────────────────────────
    sec = "api tokens"
    r = S.post(BASE + "/api-tokens", json={"name": "systest", "lifetimeDays": 1}, headers=CAROL)
    check(sec, "carol creates a token", r.status_code == 201, r.text[:80])
    carol_token = r.json().get("token", "") if r.ok else ""
    r = S.post(BASE + "/api-tokens", json={"name": "systest", "lifetimeDays": 1}, headers=DAN)
    dan_token = r.json().get("token", "") if r.ok else ""
    alice_token = (S.post(BASE + "/api-tokens", json={"name": "systest", "lifetimeDays": 1}, headers=ALICE).json()
                   .get("token", ""))
    t = "/tilesZXY/systest-private/3/1/2.png"
    check(sec, "carol's token reads her group's private layer (?key=)", get(t, params={"key": carol_token}).status_code == 200)
    check(sec, "dan's token is refused like dan (403)", get(t, {"X-API-Key": dan_token}).status_code == 403)
    check(sec, "a bad token -> 401", get(t, {"Authorization": "Bearer xyz_bad"}).status_code == 401)
    check(sec, "a token cannot manage tokens", get("/api-tokens", params={"key": carol_token}).status_code == 403)
    tj = get("/layers/systest-private/tilejson", params={"key": carol_token}).json()
    check(sec, "TileJSON carries the key into tile URLs", tj.get("tiles", [""])[0].endswith("?key=" + carol_token))
    for tok, who in ((carol_token, CAROL), (dan_token, DAN)):
        if tok:
            S.delete(BASE + f"/api-tokens/{tok[4:20]}", headers=who)
    check(sec, "revoked token -> 401", get(t, params={"key": carol_token}).status_code == 401)

    if alice_token:
        S.delete(BASE + f"/api-tokens/{alice_token[4:20]}", headers=ALICE)

    # ── N. Offline geocoder (/nominatim) ──────────────────────────────────────
    sec = "geocoder"
    r = get("/nominatim/status", params={"format": "json"})
    check(sec, "GET /nominatim/status json", r.status_code == 200 and r.json().get("status") in (0, 700), r.text[:80])
    area = {"id": "systest-geo", "name": "Systest geocoder", "source": "PBF_UPLOAD"}
    check(sec, "POST /geocoder/areas without token -> 401",
          S.post(BASE + "/geocoder/areas", json=area).status_code == 401)
    check(sec, "POST /geocoder/areas as dan (no admin) -> 403",
          S.post(BASE + "/geocoder/areas", json=area, headers=DAN).status_code == 403)
    r = S.post(BASE + "/geocoder/areas", json=area, headers=ALICE)
    check(sec, "POST /geocoder/areas as alice -> 201", r.status_code == 201, r.text[:100])
    created_areas.append("systest-geo")
    r = S.post(BASE + "/geocoder/areas/systest-geo/upload", headers=ALICE,
               files={"file": ("systest.osm", SYSTEST_OSM.encode(), "application/xml")})
    check(sec, "upload OSM extract -> 202", r.status_code == 202, r.text[:100])
    a = poll("/geocoder/areas/systest-geo", ALICE, done=("READY", "FAILED"), timeout=120)
    check(sec, "area built (GDAL OSM driver in the image)", a.get("status") == "READY" and a.get("featureCount") == 3,
          f"{a.get('status')} {a.get('featureCount')} {a.get('error') or ''}")
    r = get("/nominatim/search", params={"q": "Assertion Cafe", "format": "jsonv2", "addressdetails": 1})
    hit = r.json()[0] if r.status_code == 200 and r.json() else {}
    check(sec, "search finds the cafe with its address",
          hit.get("category") == "amenity" and hit.get("address", {}).get("road") == "Probe Street"
          and hit.get("address", {}).get("town") == "Systestville", json.dumps(hit)[:160])
    r = get("/nominatim/reverse", params={"lat": "40.00005", "lon": "-100.005", "format": "jsonv2"})
    check(sec, "reverse finds the street", r.status_code == 200 and r.json().get("name") == "Probe Street", r.text[:120])
    r = get("/nominatim/lookup", params={"osm_ids": "W10,N4"})
    check(sec, "lookup by OSM id", r.status_code == 200 and [p.get("name") for p in r.json()] == ["Probe Street", "Assertion Cafe"],
          r.text[:120])
    check(sec, "bad format -> 400", get("/nominatim/search", params={"q": "x", "format": "xml"}).status_code == 400)
    srcs = {x["id"]: x for x in get("/geocoder/sources").json()}
    check(sec, "GET /geocoder/sources lists the connectors",
          {"PBF_URL", "PBF_UPLOAD", "VECTOR_TILES"} <= set(srcs) and srcs["PBF_UPLOAD"]["inputs"] == ["file"], str(sorted(srcs)))
    r = S.post(BASE + "/geocoder/areas/preview", json={"source": "PBF_URL"}, headers=ALICE)
    check(sec, "preview explains a missing URL", r.status_code == 200 and r.json().get("error") == "pbfUrl is required.", r.text[:100])
    # An area for a preload is a request of its own (POST /preloads has no geocode option).
    r = S.post(BASE + "/geocoder/areas", headers=ALICE,
               json={"source": "VECTOR_TILES", "vectorLayerId": "systest-none", "preloadId": "systest-no-such-preload"})
    check(sec, "POST /geocoder/areas for an unknown preload -> 400", r.status_code == 400 and "preloadId" in r.text, r.text[:100])

    # Areas travel in zip packages: export the area by name, delete it, import it back.
    def cafe_found():
        r = get("/nominatim/search", params={"q": "Assertion Cafe", "format": "jsonv2"})
        return r.status_code == 200 and any(p.get("name") == "Assertion Cafe" for p in r.json())

    r = S.post(BASE + "/export", headers=ALICE,
               json={"layers": ["systest-osm"], "format": "mbtiles", "geocoderAreas": ["systest-geo"]})
    check(sec, "export of an area as mbtiles -> 400", r.status_code == 400, r.text[:100])
    r = S.post(BASE + "/export", headers=ALICE,
               json={"layers": ["systest-osm"], "geocoderAreas": ["systest-no-such-area"]})
    check(sec, "export of an unknown area -> 404", r.status_code == 404, r.text[:100])

    def export_zip(areas):
        r = S.post(BASE + "/export", headers=ALICE, json={"layers": ["systest-osm"], "geocoderAreas": areas})
        if r.status_code != 202:
            return None, r.text[:100]
        e = poll(f"/exports/{r.json()['id']}", ALICE)
        d = get(f"/exports/{r.json()['id']}/download", ALICE)
        return (d.content, "") if e.get("status") == "DONE" and d.status_code == 200 else (None, str(e)[:120])

    plain, detail = export_zip([])
    check(sec, "zip export with geocoderAreas [] carries no area",
          plain and not [n for n in zipfile.ZipFile(io.BytesIO(plain)).namelist() if n.startswith("_geocoder/")], detail)
    geo_zip, detail = export_zip(["systest-geo"])
    names = zipfile.ZipFile(io.BytesIO(geo_zip)).namelist() if geo_zip else []
    index_files = [n for n in names if n.startswith("_geocoder/systest-geo/index/")]
    check(sec, "zip export carries the named area and its index",
          "_geocoder/systest-geo/area.json" in names and index_files, detail or f"{len(index_files)} index files")
    if geo_zip:
        check(sec, "DELETE the area", S.delete(BASE + "/geocoder/areas/systest-geo", headers=ALICE).status_code in (200, 204))
        check(sec, "deleted area no longer answers search", not cafe_found())
        r = S.post(BASE + "/import", headers=ALICE, files={"file": ("g.zip", geo_zip, "application/zip")}, timeout=300)
        check(sec, "import of the package -> 200", r.status_code == 200, r.text[:160])
        a = get("/geocoder/areas/systest-geo", ALICE)
        aj = a.json() if a.status_code == 200 else {}
        check(sec, "imported area is READY with its places", aj.get("status") == "READY" and aj.get("featureCount") == 3,
              f"{a.status_code} {aj.get('status')} {aj.get('featureCount')}")
        check(sec, "imported area answers search again", cafe_found())
finally:
    # ── Cleanup ──────────────────────────────────────────────────────────────
    S.put(BASE + "/config/offline", json={"offline": False}, headers=ALICE)
    for aid in created_areas:
        S.delete(BASE + f"/geocoder/areas/{aid}", headers=ALICE)
    for pid in created_preloads:
        S.delete(BASE + f"/preloads/{pid}", headers=ALICE)
    for lid in created_layers:
        S.delete(BASE + f"/layers/{lid}", headers=ALICE)
    left = {l["id"] for l in get("/layers", ALICE).json()} & set(created_layers)
    print(f"cleanup: layers left {sorted(left) or 'none'}")

passed = sum(1 for r in results if r[2])
print(f"\n{passed}/{len(results)} checks passed")
for sec, name, ok, detail in results:
    if not ok:
        print(f"  FAILED [{sec}] {name}  {detail}")
sys.exit(0 if passed == len(results) else 1)

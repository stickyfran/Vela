#!/usr/bin/env python3
"""Build, upgrade, and inspect regional SQLite Transit Pack v2 files for Vela Maps.

Commands:
  upgrade-stm <in.sqlite.gz> <out.sqlite.gz>
      Projects stop_variants onto variant polylines to compute monotonic seq and
      cum_dist_m, adds Pack v2 metadata/profile tables, and writes gzipped SQLite.

  from-gtfs <gtfs.zip> <out.sqlite.gz> --pack-id <id> --agency <name> [--timezone <tz>]
      Converts a standard GTFS archive into the exact same SQLite Transit Pack v2 format.

  inspect <pack.sqlite.gz>
      Prints schema version, row counts, coverage bbox, and monotonic sequence checks.
"""

from __future__ import annotations

import argparse
import csv
import datetime
import gzip
import hashlib
import io
import math
import os
import sqlite3
import statistics
import sys
import tempfile
import zipfile
import zlib
from collections import defaultdict

SCHEMA_VERSION = "2"
METERS_PER_DEG_LAT = 111_320.0

HIGH_FREQ_STM_LINES = {
    "2", "14", "17", "21", "60", "64", "71", "76", "77", "79",
    "100", "102", "103", "104", "105", "106", "109", "110", "111", "112",
    "113", "116", "117", "121", "125", "127", "128", "130", "137", "141",
    "142", "143", "144", "145", "147", "148", "149", "150", "151", "157",
    "158", "161", "163", "169", "174", "175", "180", "181", "183", "185",
    "186", "187", "188", "191", "192", "195", "199",
    "300", "306", "316", "328", "329", "330", "370", "396",
    "402", "404", "405", "407", "409", "427", "456", "494", "495",
    "505", "522", "524", "526", "538", "546", "582",
}

STM_PALETTE = [
    "#0072BC", "#00897B", "#E53935", "#5E35B1",
    "#D81B60", "#F57C00", "#0277BD", "#388E3C",
]

# TimeBucket ids matching core TimeBucket enum:
# 0 WEEKDAY_AM_PEAK, 1 WEEKDAY_MIDDAY, 2 WEEKDAY_PM_PEAK,
# 3 WEEKDAY_NIGHT, 4 WEEKEND_DAY, 5 WEEKEND_NIGHT.
SUBURBAN_PROFILES = [
    (0, 1200, 28.0),
    (1, 1500, 32.0),
    (2, 1200, 27.0),
    (3, 2400, 36.0),
    (4, 1800, 33.0),
    (5, 2700, 37.0),
]
EXPRESS_PROFILES = [
    (0, 720, 20.0),
    (1, 960, 24.0),
    (2, 720, 18.5),
    (3, 1800, 27.0),
    (4, 1200, 24.5),
    (5, 2100, 28.0),
]
LOCAL_PROFILES = [
    (0, 900, 15.5),
    (1, 1200, 18.5),
    (2, 900, 14.5),
    (3, 2100, 22.0),
    (4, 1500, 19.0),
    (5, 2400, 23.0),
]
HIGH_FREQ_PROFILES = [
    (0, 420, 14.0),
    (1, 540, 17.5),
    (2, 420, 13.0),
    (3, 1200, 21.5),
    (4, 660, 18.5),
    (5, 1500, 22.0),
]
DEFAULT_URBAN_PROFILES = [
    (0, 600, 14.5),
    (1, 780, 18.0),
    (2, 600, 13.5),
    (3, 1500, 22.0),
    (4, 900, 19.0),
    (5, 1800, 22.5),
]

SCHEMA_DDL = """
CREATE TABLE pack_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE stops (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    is_suburban INTEGER NOT NULL DEFAULT 0,
    lines_csv TEXT NOT NULL DEFAULT ''
);

CREATE TABLE variants (
    variant_id TEXT PRIMARY KEY,
    line TEXT NOT NULL,
    way TEXT NOT NULL,
    origin TEXT NOT NULL,
    destination TEXT NOT NULL,
    is_suburban INTEGER NOT NULL DEFAULT 0,
    mode TEXT NOT NULL DEFAULT 'BUS',
    color_hex TEXT NOT NULL DEFAULT '#0072BC',
    polyline BLOB
);

CREATE TABLE stop_variants (
    stop_id TEXT NOT NULL,
    variant_id TEXT NOT NULL,
    seq INTEGER NOT NULL,
    cum_dist_m INTEGER NOT NULL,
    PRIMARY KEY (stop_id, variant_id)
);

CREATE TABLE variant_profiles (
    variant_id TEXT NOT NULL,
    bucket INTEGER NOT NULL,
    headway_s INTEGER NOT NULL,
    speed_kmh REAL NOT NULL,
    sample_count INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (variant_id, bucket)
);

CREATE TABLE segment_profiles (
    variant_id TEXT NOT NULL,
    seq INTEGER NOT NULL,
    bucket INTEGER NOT NULL,
    duration_s INTEGER NOT NULL,
    sample_count INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (variant_id, seq, bucket)
);
"""

INDEX_DDL = """
CREATE INDEX idx_stops_lat_lon ON stops(lat, lon);
CREATE INDEX idx_variants_line ON variants(line);
CREATE INDEX idx_sv_stop ON stop_variants(stop_id);
CREATE INDEX idx_sv_variant_seq ON stop_variants(variant_id, seq);
"""


def _java_string_hash(s: str) -> int:
    h = 0
    for ch in s:
        h = (31 * h + ord(ch)) & 0xFFFFFFFF
    if h >= 0x80000000:
        h -= 0x100000000
    return h


def stm_line_color(line: str) -> str:
    clean = line.strip().upper()
    if clean.startswith("D"):
        return "#E53935"
    if clean.startswith("L"):
        return "#00897B"
    if clean.startswith("E"):
        return "#6A1B9A"
    if clean.startswith("G"):
        return "#F57C00"
    if clean.startswith("CE"):
        return "#1565C0"
    if len(clean) >= 4 and clean[0].isdigit():
        return "#2E7D32"
    return STM_PALETTE[(_java_string_hash(clean) & 0x7FFFFFFF) % len(STM_PALETTE)]


def stm_profiles_for(line: str, is_suburban: int) -> list[tuple[int, int, float]]:
    if is_suburban:
        return SUBURBAN_PROFILES
    clean = line.strip().upper()
    if clean.startswith(("D", "E")):
        return EXPRESS_PROFILES
    if clean.startswith("L"):
        return LOCAL_PROFILES
    if clean in HIGH_FREQ_STM_LINES:
        return HIGH_FREQ_PROFILES
    return DEFAULT_URBAN_PROFILES


def encode_varint(n: int, out: bytearray) -> None:
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            break


def encode_polyline(points: list[tuple[float, float]]) -> bytes | None:
    if len(points) < 2:
        return None
    buf = bytearray()
    prev_lat = 0
    prev_lng = 0
    for lat, lng in points:
        ilat = int(round(lat * 1_000_000))
        ilng = int(round(lng * 1_000_000))
        dlat = ilat - prev_lat
        dlng = ilng - prev_lng
        prev_lat = ilat
        prev_lng = ilng
        zz_lat = (dlat << 1) ^ (dlat >> 63)
        zz_lng = (dlng << 1) ^ (dlng >> 63)
        encode_varint(zz_lat, buf)
        encode_varint(zz_lng, buf)
    return zlib.compress(bytes(buf), level=6)


def decode_polyline(blob: bytes | None) -> list[tuple[float, float]]:
    if not blob:
        return []
    raw = zlib.decompress(blob)
    pts: list[tuple[float, float]] = []
    i = 0
    n = len(raw)
    lat = 0
    lng = 0
    while i < n:
        shift = 0
        v1 = 0
        while i < n:
            b = raw[i]
            i += 1
            v1 |= (b & 0x7F) << shift
            if not (b & 0x80):
                break
            shift += 7
        if i >= n:
            break
        shift = 0
        v2 = 0
        while i < n:
            b = raw[i]
            i += 1
            v2 |= (b & 0x7F) << shift
            if not (b & 0x80):
                break
            shift += 7
        lat += (v1 >> 1) ^ -(v1 & 1)
        lng += (v2 >> 1) ^ -(v2 & 1)
        pts.append((lat / 1e6, lng / 1e6))
    return pts


def dist_meters(a_lat: float, a_lng: float, b_lat: float, b_lng: float) -> float:
    m_per_lng = METERS_PER_DEG_LAT * math.cos(math.radians((a_lat + b_lat) * 0.5))
    dx = (b_lng - a_lng) * m_per_lng
    dy = (b_lat - a_lat) * METERS_PER_DEG_LAT
    return math.hypot(dx, dy)


def prepare_polyline_segments(poly: list[tuple[float, float]]):
    """Precomputes local equirectangular segment vectors and cumulative distances."""
    ref_lat = poly[0][0]
    ref_lng = poly[0][1]
    m_per_lng = METERS_PER_DEG_LAT * math.cos(math.radians(ref_lat))
    xy = [((lng - ref_lng) * m_per_lng, (lat - ref_lat) * METERS_PER_DEG_LAT) for lat, lng in poly]
    segs = []
    cum = 0.0
    for i in range(len(xy) - 1):
        ax, ay = xy[i]
        bx, by = xy[i + 1]
        dx = bx - ax
        dy = by - ay
        len_sq = dx * dx + dy * dy
        seg_len = math.sqrt(len_sq)
        segs.append((ax, ay, dx, dy, len_sq, seg_len, cum))
        cum += seg_len
    return ref_lat, ref_lng, m_per_lng, segs


def project_stop_onto_prepared(lat: float, lng: float, prepared) -> tuple[float, float]:
    """Returns (cum_dist_m, perp_dist_m) for a stop projected onto a prepared polyline."""
    ref_lat, ref_lng, m_per_lng, segs = prepared
    px = (lng - ref_lng) * m_per_lng
    py = (lat - ref_lat) * METERS_PER_DEG_LAT
    best_perp_sq = float("inf")
    best_cum = 0.0
    for ax, ay, dx, dy, len_sq, seg_len, cum_start in segs:
        if len_sq < 1e-6:
            cx, cy = ax, ay
            along = 0.0
        else:
            t = ((px - ax) * dx + (py - ay) * dy) / len_sq
            if t < 0.0:
                t = 0.0
            elif t > 1.0:
                t = 1.0
            cx = ax + t * dx
            cy = ay + t * dy
            along = t * seg_len
        ex = px - cx
        ey = py - cy
        d_sq = ex * ex + ey * ey
        if d_sq < best_perp_sq:
            best_perp_sq = d_sq
            best_cum = cum_start + along
    return best_cum, math.sqrt(best_perp_sq)


def write_gzip_sqlite(src_sqlite_path: str, out_gz_path: str) -> None:
    out_dir = os.path.dirname(os.path.abspath(out_gz_path))
    os.makedirs(out_dir, exist_ok=True)
    fd, tmp_gz = tempfile.mkstemp(prefix="pack_", suffix=".sqlite.gz", dir=out_dir)
    os.close(fd)
    try:
        with open(src_sqlite_path, "rb") as raw, open(tmp_gz, "wb") as out_f:
            with gzip.GzipFile(filename="", mode="wb", compresslevel=9, mtime=0, fileobj=out_f) as gz:
                while True:
                    chunk = raw.read(1024 * 1024)
                    if not chunk:
                        break
                    gz.write(chunk)
        os.replace(tmp_gz, out_gz_path)
    finally:
        if os.path.exists(tmp_gz):
            os.unlink(tmp_gz)


def read_gzip_or_raw_sqlite(path: str, dest_sqlite_path: str) -> None:
    with open(path, "rb") as f:
        magic = f.read(2)
    if magic == b"\x1f\x8b":
        with gzip.open(path, "rb") as gz, open(dest_sqlite_path, "wb") as out_f:
            while True:
                chunk = gz.read(1024 * 1024)
                if not chunk:
                    break
                out_f.write(chunk)
    else:
        with open(path, "rb") as src, open(dest_sqlite_path, "wb") as dst:
            while True:
                chunk = src.read(1024 * 1024)
                if not chunk:
                    break
                dst.write(chunk)


def upgrade_stm(in_path: str, out_path: str) -> None:
    with tempfile.TemporaryDirectory(prefix="vela_stm_upgrade_") as tmpdir:
        in_db_path = os.path.join(tmpdir, "in.sqlite")
        out_db_path = os.path.join(tmpdir, "out.sqlite")
        read_gzip_or_raw_sqlite(in_path, in_db_path)

        src = sqlite3.connect(in_db_path)
        dst = sqlite3.connect(out_db_path)
        try:
            dst.executescript(SCHEMA_DDL)

            stops_rows = src.execute(
                "SELECT id, name, lat, lon, is_suburban, lines_csv FROM stops"
            ).fetchall()
            stop_coords = {r[0]: (float(r[2]), float(r[3])) for r in stops_rows}
            dst.executemany(
                "INSERT INTO stops (id, name, lat, lon, is_suburban, lines_csv) VALUES (?, ?, ?, ?, ?, ?)",
                stops_rows,
            )

            min_lat = min(r[2] for r in stops_rows)
            max_lat = max(r[2] for r in stops_rows)
            min_lng = min(r[3] for r in stops_rows)
            max_lng = max(r[3] for r in stops_rows)

            sv_by_variant: dict[str, list[str]] = defaultdict(list)
            for stop_id, variant_id in src.execute("SELECT stop_id, variant_id FROM stop_variants"):
                if stop_id in stop_coords:
                    sv_by_variant[variant_id].append(stop_id)

            variants_rows = src.execute(
                "SELECT variant_id, line, way, origin, destination, is_suburban, polyline FROM variants"
            ).fetchall()

            sv_inserts: list[tuple[str, str, int, int]] = []
            variant_inserts = []
            profile_inserts = []
            projected_total = 0
            le_50m = 0
            le_150m = 0
            gt_150m = 0

            for vid, line, way, origin, dest, is_sub, blob in variants_rows:
                color = stm_line_color(line)
                variant_inserts.append((vid, line, way, origin, dest, is_sub, "BUS", color, blob))
                for bucket, headway_s, speed_kmh in stm_profiles_for(line, int(is_sub or 0)):
                    profile_inserts.append((vid, bucket, headway_s, speed_kmh, 0))

                stop_ids = sv_by_variant.get(vid, [])
                if not stop_ids:
                    continue
                poly = decode_polyline(blob)
                if len(poly) >= 2:
                    prepared = prepare_polyline_segments(poly)
                    projected = []
                    for sid in stop_ids:
                        lat, lng = stop_coords[sid]
                        cum_m, perp_m = project_stop_onto_prepared(lat, lng, prepared)
                        projected.append((cum_m, sid))
                        projected_total += 1
                        if perp_m <= 50.0:
                            le_50m += 1
                        if perp_m <= 150.0:
                            le_150m += 1
                        else:
                            gt_150m += 1
                    projected.sort(key=lambda item: (item[0], item[1]))
                    prev_cum = 0
                    for seq, (cum_m, sid) in enumerate(projected):
                        ic = max(prev_cum, int(round(cum_m)))
                        prev_cum = ic
                        sv_inserts.append((sid, vid, seq, ic))
                else:
                    # Fallback if polyline missing: preserve deterministic order by lat/lng distance chain.
                    ordered = sorted(stop_ids)
                    prev_pt = stop_coords[ordered[0]]
                    cum_m = 0.0
                    for seq, sid in enumerate(ordered):
                        pt = stop_coords[sid]
                        if seq > 0:
                            cum_m += dist_meters(prev_pt[0], prev_pt[1], pt[0], pt[1])
                        prev_pt = pt
                        sv_inserts.append((sid, vid, seq, int(round(cum_m))))

            dst.executemany(
                "INSERT INTO variants (variant_id, line, way, origin, destination, is_suburban, mode, color_hex, polyline) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                variant_inserts,
            )
            dst.executemany(
                "INSERT INTO stop_variants (stop_id, variant_id, seq, cum_dist_m) VALUES (?, ?, ?, ?)",
                sv_inserts,
            )
            dst.executemany(
                "INSERT INTO variant_profiles (variant_id, bucket, headway_s, speed_kmh, sample_count) VALUES (?, ?, ?, ?, ?)",
                profile_inserts,
            )

            built_at = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
            meta = [
                ("schema_version", SCHEMA_VERSION),
                ("pack_id", "stm_uy"),
                ("agency", "STM Montevideo"),
                ("timezone", "America/Montevideo"),
                ("min_lat", f"{min_lat:.6f}"),
                ("max_lat", f"{max_lat:.6f}"),
                ("min_lng", f"{min_lng:.6f}"),
                ("max_lng", f"{max_lng:.6f}"),
                ("built_at", built_at),
                ("source", "stm_uy"),
            ]
            dst.executemany("INSERT INTO pack_meta (key, value) VALUES (?, ?)", meta)
            dst.executescript(INDEX_DDL)
            dst.commit()
            dst.execute("VACUUM")
            dst.execute("ANALYZE")
            dst.commit()
        finally:
            src.close()
            dst.close()

        write_gzip_sqlite(out_db_path, out_path)
        size_bytes = os.path.getsize(out_path)
        print(
            f"Upgraded STM pack -> {out_path} ({size_bytes} bytes gzipped): "
            f"projected {projected_total} stop_variants "
            f"(<=50m: {le_50m}, <=150m: {le_150m}, >150m: {gt_150m})"
        )


def _gtfs_mode(route_type: str) -> str:
    return {
        "0": "TRAM",
        "1": "SUBWAY",
        "2": "TRAIN",
        "3": "BUS",
        "4": "FERRY",
        "11": "BUS",
        "12": "TRAIN",
    }.get(route_type.strip(), "BUS")


def _parse_gtfs_time(text: str) -> int | None:
    parts = text.strip().split(":")
    if len(parts) != 3:
        return None
    try:
        h, m, s = int(parts[0]), int(parts[1]), int(parts[2])
        return h * 3600 + m * 60 + s
    except ValueError:
        return None


def _buckets_for_time(sec_of_day: int, runs_weekday: bool, runs_weekend: bool) -> list[int]:
    hour = (sec_of_day // 3600) % 24
    out: list[int] = []
    if runs_weekday:
        if 7 <= hour <= 9:
            out.append(0)
        elif 10 <= hour <= 15:
            out.append(1)
        elif 16 <= hour <= 19:
            out.append(2)
        else:
            out.append(3)
    if runs_weekend:
        if 7 <= hour <= 20:
            out.append(4)
        else:
            out.append(5)
    return out


def _open_gtfs_csv(zf: zipfile.ZipFile, name: str):
    names = {os.path.basename(n): n for n in zf.namelist()}
    target = names.get(name)
    if not target:
        return None
    return csv.DictReader(io.TextIOWrapper(zf.open(target), encoding="utf-8-sig", newline=""))


def from_gtfs(gtfs_zip: str, out_path: str, pack_id: str, agency: str, timezone: str) -> None:
    with zipfile.ZipFile(gtfs_zip, "r") as zf:
        stops_reader = _open_gtfs_csv(zf, "stops.txt")
        routes_reader = _open_gtfs_csv(zf, "routes.txt")
        trips_reader = _open_gtfs_csv(zf, "trips.txt")
        stop_times_reader = _open_gtfs_csv(zf, "stop_times.txt")
        if not (stops_reader and routes_reader and trips_reader and stop_times_reader):
            raise SystemExit("GTFS zip missing one of stops.txt, routes.txt, trips.txt, stop_times.txt")

        stops: dict[str, tuple[str, float, float]] = {}
        for row in stops_reader:
            sid = (row.get("stop_id") or "").strip()
            if not sid:
                continue
            lat = float(row["stop_lat"])
            lon = float(row["stop_lon"])
            name = (row.get("stop_name") or sid).strip()
            stops[sid] = (name, lat, lon)

        routes: dict[str, dict[str, str]] = {}
        for row in routes_reader:
            rid = (row.get("route_id") or "").strip()
            if not rid:
                continue
            short_name = (row.get("route_short_name") or row.get("route_long_name") or rid).strip()
            raw_color = (row.get("route_color") or "").strip().lstrip("#")
            color_hex = f"#{raw_color.upper()}" if len(raw_color) == 6 else stm_line_color(short_name)
            routes[rid] = {
                "line": short_name,
                "mode": _gtfs_mode(row.get("route_type") or "3"),
                "color": color_hex,
            }

        service_days: dict[str, tuple[bool, bool]] = {}
        cal_reader = _open_gtfs_csv(zf, "calendar.txt")
        if cal_reader:
            for row in cal_reader:
                svid = (row.get("service_id") or "").strip()
                wd = any((row.get(d) or "0").strip() == "1" for d in ("monday", "tuesday", "wednesday", "thursday", "friday"))
                we = any((row.get(d) or "0").strip() == "1" for d in ("saturday", "sunday"))
                service_days[svid] = (wd, we)

        trips: dict[str, dict[str, str]] = {}
        for row in trips_reader:
            tid = (row.get("trip_id") or "").strip()
            if not tid:
                continue
            trips[tid] = {
                "route_id": (row.get("route_id") or "").strip(),
                "service_id": (row.get("service_id") or "").strip(),
                "direction_id": (row.get("direction_id") or "0").strip(),
                "headsign": (row.get("trip_headsign") or "").strip(),
                "shape_id": (row.get("shape_id") or "").strip(),
            }

        freq_by_trip: dict[str, list[tuple[int, int, int]]] = defaultdict(list)
        freq_reader = _open_gtfs_csv(zf, "frequencies.txt")
        if freq_reader:
            for row in freq_reader:
                tid = (row.get("trip_id") or "").strip()
                s = _parse_gtfs_time(row.get("start_time") or "")
                e = _parse_gtfs_time(row.get("end_time") or "")
                h = int(float(row.get("headway_secs") or 0))
                if tid and s is not None and e is not None and h > 0:
                    freq_by_trip[tid].append((s, e, h))

        shapes: dict[str, list[tuple[int, float, float]]] = defaultdict(list)
        shapes_reader = _open_gtfs_csv(zf, "shapes.txt")
        if shapes_reader:
            for row in shapes_reader:
                shid = (row.get("shape_id") or "").strip()
                if not shid:
                    continue
                seq = int(float(row.get("shape_pt_sequence") or 0))
                shapes[shid].append((seq, float(row["shape_pt_lat"]), float(row["shape_pt_lon"])))
        shape_pts: dict[str, list[tuple[float, float]]] = {
            shid: [(lat, lon) for _, lat, lon in sorted(vals, key=lambda x: x[0])]
            for shid, vals in shapes.items()
        }

        trip_stops: dict[str, list[tuple[int, str, int | None, int | None]]] = defaultdict(list)
        for row in stop_times_reader:
            tid = (row.get("trip_id") or "").strip()
            sid = (row.get("stop_id") or "").strip()
            if tid not in trips or sid not in stops:
                continue
            seq = int(float(row.get("stop_sequence") or 0))
            arr = _parse_gtfs_time(row.get("arrival_time") or "")
            dep = _parse_gtfs_time(row.get("departure_time") or "")
            trip_stops[tid].append((seq, sid, arr, dep))

    # Group trips into canonical variants by (route_id, direction_id, stop_id_tuple).
    variant_groups: dict[tuple[str, str, tuple[str, ...]], list[str]] = defaultdict(list)
    for tid, st_list in trip_stops.items():
        if len(st_list) < 2:
            continue
        st_list.sort(key=lambda x: x[0])
        tmeta = trips[tid]
        sig = (tmeta["route_id"], tmeta["direction_id"], tuple(x[1] for x in st_list))
        variant_groups[sig].append(tid)

    if not variant_groups:
        raise SystemExit("No valid multi-stop variants found in GTFS archive")

    lines_by_stop: dict[str, set[str]] = defaultdict(set)
    variant_inserts = []
    sv_inserts = []
    profile_inserts = []
    seg_inserts = []

    for sig, tids in sorted(variant_groups.items(), key=lambda kv: (kv[0][0], kv[0][1], kv[0][2])):
        route_id, direction_id, stop_tuple = sig
        rmeta = routes.get(route_id, {"line": route_id, "mode": "BUS", "color": stm_line_color(route_id)})
        line = rmeta["line"]
        digest = hashlib.sha1(("|".join(stop_tuple)).encode("utf-8")).hexdigest()[:8]
        vid = f"{pack_id}:{route_id}_{direction_id}_{digest}"
        first_trip = trips[tids[0]]
        headsign = first_trip["headsign"] or stops[stop_tuple[-1]][0]
        origin_name = stops[stop_tuple[0]][0]

        poly_pts = shape_pts.get(first_trip["shape_id"])
        if not poly_pts or len(poly_pts) < 2:
            poly_pts = [(stops[sid][1], stops[sid][2]) for sid in stop_tuple]
        poly_blob = encode_polyline(poly_pts)

        # Compute cumulative distance for each stop in canonical order.
        cum_dists: list[int] = []
        if poly_pts and len(poly_pts) >= 2:
            prepared = prepare_polyline_segments(poly_pts)
            prev_c = 0
            for sid in stop_tuple:
                lat, lon = stops[sid][1], stops[sid][2]
                c_m, _ = project_stop_onto_prepared(lat, lon, prepared)
                ic = max(prev_c, int(round(c_m)))
                prev_c = ic
                cum_dists.append(ic)
        else:
            cum_f = 0.0
            for i, sid in enumerate(stop_tuple):
                if i > 0:
                    p_sid = stop_tuple[i - 1]
                    cum_f += dist_meters(stops[p_sid][1], stops[p_sid][2], stops[sid][1], stops[sid][2])
                cum_dists.append(int(round(cum_f)))

        for seq, sid in enumerate(stop_tuple):
            sv_inserts.append((sid, vid, seq, cum_dists[seq]))
            lines_by_stop[sid].add(line)

        variant_inserts.append((
            vid, line, direction_id, origin_name, headsign, 0,
            rmeta["mode"], rmeta["color"], poly_blob,
        ))

        # Aggregate departures, headways, speeds, and segment durations per bucket.
        deps_by_bucket: dict[int, list[int]] = defaultdict(list)
        freq_hw_by_bucket: dict[int, list[int]] = defaultdict(list)
        seg_durs_by_bucket: dict[tuple[int, int], list[int]] = defaultdict(list)
        speeds_by_bucket: dict[int, list[float]] = defaultdict(list)

        for tid in tids:
            st_list = sorted(trip_stops[tid], key=lambda x: x[0])
            wd, we = service_days.get(trips[tid]["service_id"], (True, True))
            if not wd and not we:
                wd, we = True, True
            first_dep = st_list[0][3] if st_list[0][3] is not None else st_list[0][2]
            last_arr = st_list[-1][2] if st_list[-1][2] is not None else st_list[-1][3]

            if tid in freq_by_trip:
                for fs, fe, fh in freq_by_trip[tid]:
                    mid = (fs + fe) // 2
                    for b in _buckets_for_time(mid, wd, we):
                        freq_hw_by_bucket[b].append(fh)
            elif first_dep is not None:
                for b in _buckets_for_time(first_dep, wd, we):
                    deps_by_bucket[b].append(first_dep)

            if first_dep is not None:
                buckets = _buckets_for_time(first_dep, wd, we)
                total_dist = cum_dists[-1] - cum_dists[0]
                if last_arr is not None and last_arr > first_dep and total_dist > 0:
                    spd_kmh = (total_dist / (last_arr - first_dep)) * 3.6
                    if 4.0 <= spd_kmh <= 140.0:
                        for b in buckets:
                            speeds_by_bucket[b].append(spd_kmh)
                for i in range(len(st_list) - 1):
                    t0 = st_list[i][3] if st_list[i][3] is not None else st_list[i][2]
                    t1 = st_list[i + 1][2] if st_list[i + 1][2] is not None else st_list[i + 1][3]
                    if t0 is not None and t1 is not None and t1 > t0:
                        dur = t1 - t0
                        if 5 <= dur <= 7200:
                            for b in buckets:
                                seg_durs_by_bucket[(i, b)].append(dur)

        for bucket in range(6):
            hw_vals = freq_hw_by_bucket.get(bucket, [])
            if hw_vals:
                headway_s = int(round(statistics.median(hw_vals)))
                samples = len(hw_vals)
            else:
                deps = sorted(set(deps_by_bucket.get(bucket, [])))
                gaps = [b - a for a, b in zip(deps, deps[1:]) if 60 <= (b - a) <= 10800]
                if gaps:
                    headway_s = int(round(statistics.median(gaps)))
                    samples = len(deps)
                else:
                    headway_s = DEFAULT_URBAN_PROFILES[bucket][1]
                    samples = len(deps)

            spds = speeds_by_bucket.get(bucket, [])
            speed_kmh = round(statistics.median(spds), 2) if spds else DEFAULT_URBAN_PROFILES[bucket][2]
            profile_inserts.append((vid, bucket, headway_s, speed_kmh, samples))

        for (seq, bucket), durs in seg_durs_by_bucket.items():
            seg_inserts.append((vid, seq, bucket, int(round(statistics.median(durs))), len(durs)))

    min_lat = min(v[1] for v in stops.values())
    max_lat = max(v[1] for v in stops.values())
    min_lng = min(v[2] for v in stops.values())
    max_lng = max(v[2] for v in stops.values())

    stop_inserts = [
        (sid, name, lat, lon, 0, ",".join(sorted(lines_by_stop.get(sid, set()))))
        for sid, (name, lat, lon) in stops.items()
    ]

    with tempfile.TemporaryDirectory(prefix="vela_gtfs_pack_") as tmpdir:
        out_db_path = os.path.join(tmpdir, "out.sqlite")
        dst = sqlite3.connect(out_db_path)
        try:
            dst.executescript(SCHEMA_DDL)
            dst.executemany(
                "INSERT INTO stops (id, name, lat, lon, is_suburban, lines_csv) VALUES (?, ?, ?, ?, ?, ?)",
                stop_inserts,
            )
            dst.executemany(
                "INSERT INTO variants (variant_id, line, way, origin, destination, is_suburban, mode, color_hex, polyline) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                variant_inserts,
            )
            dst.executemany(
                "INSERT INTO stop_variants (stop_id, variant_id, seq, cum_dist_m) VALUES (?, ?, ?, ?)",
                sv_inserts,
            )
            dst.executemany(
                "INSERT INTO variant_profiles (variant_id, bucket, headway_s, speed_kmh, sample_count) VALUES (?, ?, ?, ?, ?)",
                profile_inserts,
            )
            dst.executemany(
                "INSERT INTO segment_profiles (variant_id, seq, bucket, duration_s, sample_count) VALUES (?, ?, ?, ?, ?)",
                seg_inserts,
            )
            built_at = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
            meta = [
                ("schema_version", SCHEMA_VERSION),
                ("pack_id", pack_id),
                ("agency", agency),
                ("timezone", timezone),
                ("min_lat", f"{min_lat:.6f}"),
                ("max_lat", f"{max_lat:.6f}"),
                ("min_lng", f"{min_lng:.6f}"),
                ("max_lng", f"{max_lng:.6f}"),
                ("built_at", built_at),
                ("source", os.path.basename(gtfs_zip)),
            ]
            dst.executemany("INSERT INTO pack_meta (key, value) VALUES (?, ?)", meta)
            dst.executescript(INDEX_DDL)
            dst.commit()
            dst.execute("VACUUM")
            dst.execute("ANALYZE")
            dst.commit()
        finally:
            dst.close()

        write_gzip_sqlite(out_db_path, out_path)
        print(
            f"Built GTFS pack -> {out_path} ({os.path.getsize(out_path)} bytes gzipped): "
            f"{len(stop_inserts)} stops, {len(variant_inserts)} variants, "
            f"{len(sv_inserts)} stop_variants, {len(seg_inserts)} segment_profiles"
        )


def inspect_pack(path: str) -> None:
    with tempfile.TemporaryDirectory(prefix="vela_pack_inspect_") as tmpdir:
        db_path = os.path.join(tmpdir, "pack.sqlite")
        read_gzip_or_raw_sqlite(path, db_path)
        con = sqlite3.connect(db_path)
        try:
            tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            meta = dict(con.execute("SELECT key, value FROM pack_meta").fetchall()) if "pack_meta" in tables else {}
            print(f"File: {path} ({os.path.getsize(path)} bytes)")
            print(f"Schema version: {meta.get('schema_version', '1 (legacy)')}")
            if meta:
                for k in ("pack_id", "agency", "timezone", "min_lat", "max_lat", "min_lng", "max_lng", "built_at", "source"):
                    if k in meta:
                        print(f"  {k}: {meta[k]}")
            for tbl in ("stops", "variants", "stop_variants", "variant_profiles", "segment_profiles"):
                if tbl in tables:
                    cnt = con.execute(f"SELECT COUNT(*) FROM {tbl}").fetchone()[0]
                    print(f"Table {tbl}: {cnt} rows")
            if "stop_variants" in tables:
                cols = {r[1] for r in con.execute("PRAGMA table_info(stop_variants)")}
                if "seq" in cols and "cum_dist_m" in cols:
                    bad_seq = con.execute(
                        """
                        SELECT COUNT(*) FROM (
                            SELECT variant_id, seq, cum_dist_m,
                                   LAG(seq) OVER (PARTITION BY variant_id ORDER BY seq) AS prev_seq,
                                   LAG(cum_dist_m) OVER (PARTITION BY variant_id ORDER BY seq) AS prev_dist
                            FROM stop_variants
                        )
                        WHERE (prev_seq IS NOT NULL AND seq != prev_seq + 1)
                           OR (prev_dist IS NOT NULL AND cum_dist_m < prev_dist)
                        """
                    ).fetchone()[0]
                    print(f"Monotonic sequence anomalies: {bad_seq}")
                    if bad_seq > 0:
                        sys.exit(1)
        finally:
            con.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Build/upgrade/inspect Vela Transit Pack v2 files.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_up = sub.add_parser("upgrade-stm", help="Upgrade STM v1 sqlite(.gz) to Pack v2")
    p_up.add_argument("input", help="Input v1 sqlite or sqlite.gz")
    p_up.add_argument("output", help="Output v2 sqlite.gz (may equal input)")

    p_gtfs = sub.add_parser("from-gtfs", help="Build Pack v2 from a GTFS zip archive")
    p_gtfs.add_argument("gtfs_zip", help="Input GTFS .zip file")
    p_gtfs.add_argument("output", help="Output v2 sqlite.gz")
    p_gtfs.add_argument("--pack-id", required=True, help="Pack identifier, e.g. amba_subte")
    p_gtfs.add_argument("--agency", required=True, help="Display agency name")
    p_gtfs.add_argument("--timezone", default="America/Argentina/Buenos_Aires", help="IANA timezone")

    p_ins = sub.add_parser("inspect", help="Inspect a Transit Pack file")
    p_ins.add_argument("pack", help="Input sqlite or sqlite.gz")

    args = parser.parse_args(argv)
    if args.cmd == "upgrade-stm":
        upgrade_stm(args.input, args.output)
    elif args.cmd == "from-gtfs":
        from_gtfs(args.gtfs_zip, args.output, args.pack_id, args.agency, args.timezone)
    elif args.cmd == "inspect":
        inspect_pack(args.pack)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

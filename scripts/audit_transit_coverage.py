#!/usr/bin/env python3
"""Audit public transit coverage on Transitous (MOTIS) for Argentina & Uruguay.

Measures per-city:
  1. Stop density via GET /api/v1/map/stops (grid cells across bbox)
  2. Departure health via GET /api/v1/stoptimes (future departures + realtime ratio + modes)
  3. Routing success via GET /api/v1/plan (representative O-D pairs)

Emits a static JSON manifest matching the proposed Vela `transit-coverage.json`
schema so the app can decide when to disable the WebDirectionsFetcher WebView.

Usage:
    python3 scripts/audit_transit_coverage.py
    python3 scripts/audit_transit_coverage.py --out docs/transit-coverage-ar-uy.json
    python3 scripts/audit_transit_coverage.py --cities buenos-aires-amba montevideo
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import math
import statistics
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any

BASE_URL = "https://api.transitous.org"
USER_AGENT = "VelaMapsCoverageAudit/0.1 (+https://github.com/stickyfran/Vela)"
REQUEST_DELAY_S = 0.25
TIMEOUT_S = 15

# Default region definitions for Argentina & Uruguay.
REGIONS: list[dict[str, Any]] = [
    {
        "id": "buenos-aires-amba",
        "name": "Buenos Aires / AMBA",
        "country": "AR",
        "bbox": [-34.72, -58.58, -34.52, -58.32],  # [south, west, north, east]
        "grid": (2, 2),
        "dataStatus": "ready_with_token",
        "sources": [
            {
                "kind": "gtfs_and_rt_api",
                "url": "https://data.buenosaires.gob.ar/dataset/api-transporte-publico",
                "notes": "Colectivos + Subte (requiere token gratuito)",
            },
            {
                "kind": "subway_gtfs",
                "url": "https://mobilitydatabase.org/feeds/gtfs/mdb-6",
            },
            {
                "kind": "rail_gtfs",
                "url": "https://mobilitydatabase.org/feeds/gtfs/mdb-647",
            },
        ],
        "od_pairs": [
            ("Obelisco -> Palermo", (-34.6037, -58.3816), (-34.5889, -58.4305)),
            ("Retiro -> Constitucion", (-34.5913, -58.3749), (-34.6279, -58.3816)),
            ("Belgrano -> Puerto Madero", (-34.5627, -58.4583), (-34.6085, -58.3627)),
            ("Caballito -> Aeroparque", (-34.6186, -58.4426), (-34.5592, -58.4156)),
            ("Once -> San Telmo", (-34.6098, -58.4063), (-34.6215, -58.3731)),
            ("Liniers -> Plaza de Mayo", (-34.6396, -58.5269), (-34.6083, -58.3712)),
        ],
    },
    {
        "id": "montevideo",
        "name": "Montevideo",
        "country": "UY",
        "bbox": [-34.93, -56.28, -34.80, -56.05],
        "grid": (2, 2),
        "dataStatus": "open_data_available",
        "sources": [
            {
                "kind": "stm_open_data",
                "url": "https://catalogodatos.gub.uy/group/transporte?page=2",
                "notes": "Lineas y recorridos STM actualizados (sep 2026)",
            }
        ],
        "od_pairs": [
            ("Plaza Independencia -> Pocitos", (-34.9065, -56.1997), (-34.9102, -56.1506)),
            ("Tres Cruces -> Ciudad Vieja", (-34.8943, -56.1669), (-34.9062, -56.2082)),
            ("Carrasco -> Centro", (-34.8886, -56.0604), (-34.9058, -56.1886)),
            ("Prado -> Punta Carretas", (-34.8617, -56.2055), (-34.9226, -56.1592)),
            ("Aeropuerto Carrasco -> Tres Cruces", (-34.8384, -56.0308), (-34.8943, -56.1669)),
        ],
    },
    {
        "id": "mar-del-plata",
        "name": "Mar del Plata",
        "country": "AR",
        "bbox": [-38.07, -57.62, -37.94, -57.51],
        "grid": (2, 2),
        "dataStatus": "needs_conversion",
        "sources": [
            {
                "kind": "stops_geojson",
                "url": "https://datos.mardelplata.gob.ar/?q=dataset/paradas-de-colectivo",
                "lastUpdated": "2019-04-26",
            },
            {
                "kind": "routes_geojson",
                "url": "https://datos.mardelplata.gob.ar/?q=dataset/recorridos-de-colectivos",
                "lastUpdated": "2019-03-01",
            },
            {
                "kind": "rail_gtfs",
                "url": "https://mobilitydatabase.org/feeds/gtfs/mdb-647",
            },
        ],
        "od_pairs": [
            ("Casino -> Puerto", (-38.0055, -57.5426), (-38.0445, -57.5469)),
            ("Terminal Ferroautomotora -> Playa Grande", (-37.9912, -57.5625), (-38.0273, -57.5305)),
            ("Constitucion -> Centro", (-37.9693, -57.5482), (-38.0005, -57.5562)),
            ("Universidad -> Mogotes", (-38.0029, -57.5718), (-38.0725, -57.5433)),
        ],
    },
    {
        "id": "cordoba",
        "name": "Cordoba",
        "country": "AR",
        "bbox": [-31.47, -64.26, -31.35, -64.12],
        "grid": (2, 2),
        "dataStatus": "stale",
        "sources": [
            {
                "kind": "gtfs_static_stale",
                "url": "https://gobiernoabierto.cordoba.gob.ar/data/datos-abiertos/categoria/transporte-urbano/gtfs-de-la-ciudada-de-cordoba/3319",
                "lastUpdated": "2023-03-16",
            }
        ],
        "od_pairs": [
            ("Plaza San Martin -> Ciudad Universitaria", (-31.4167, -64.1833), (-31.4383, -64.1886)),
            ("Terminal -> Cerro de las Rosas", (-31.4234, -64.1725), (-31.3665, -64.2345)),
            ("Nueva Cordoba -> Alta Cordoba", (-31.4275, -64.1881), (-31.3924, -64.1843)),
            ("Patio Olmos -> Arguello", (-31.4198, -64.1882), (-31.3526, -64.2449)),
        ],
    },
    {
        "id": "rosario",
        "name": "Rosario",
        "country": "AR",
        "bbox": [-33.01, -60.73, -32.89, -60.60],
        "grid": (2, 2),
        "dataStatus": "missing",
        "sources": [
            {
                "kind": "web_planner",
                "url": "http://infomapa.rosario.gov.ar/emapa/mapa.htm?inicio=dialog_como_llego",
            }
        ],
        "od_pairs": [
            ("Monumento -> Terminal", (-32.9477, -60.6305), (-32.9378, -60.6746)),
            ("Pellegrini y Oroño -> La Florida", (-32.9564, -60.6545), (-32.8855, -60.6952)),
            ("Centro -> Fisherton", (-32.9468, -60.6393), (-32.9277, -60.7276)),
            ("Pichincha -> Ciudad Universitaria", (-32.9367, -60.6562), (-32.9597, -60.6285)),
        ],
    },
    {
        "id": "bahia-blanca",
        "name": "Bahia Blanca",
        "country": "AR",
        "bbox": [-38.76, -62.32, -38.67, -62.22],
        "grid": (2, 2),
        "dataStatus": "needs_conversion",
        "sources": [
            {
                "kind": "routes_csv",
                "url": "https://datos.bahia.gob.ar/dataset?organization=movilidad-urbana-transporte",
                "lastUpdated": "2024-07-24",
            }
        ],
        "od_pairs": [
            ("Plaza Rivadavia -> UNS Alem", (-38.7183, -62.2663), (-38.7024, -62.2699)),
            ("Terminal -> Villa Mitre", (-38.7267, -62.2564), (-38.7260, -62.2446)),
            ("Centro -> Ingeniero White", (-38.7183, -62.2663), (-38.7867, -62.2696)),
        ],
    },
]


def http_get_json(path: str, params: dict[str, Any] | None = None) -> tuple[Any | None, float, str | None]:
    url = BASE_URL + path
    if params:
        url += "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept": "application/json"})
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT_S) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            elapsed_ms = (time.monotonic() - t0) * 1000.0
            return json.loads(raw), elapsed_ms, None
    except urllib.error.HTTPError as e:
        elapsed_ms = (time.monotonic() - t0) * 1000.0
        return None, elapsed_ms, f"HTTP {e.code}"
    except Exception as e:  # noqa: BLE001
        elapsed_ms = (time.monotonic() - t0) * 1000.0
        return None, elapsed_ms, f"{type(e).__name__}: {e}"


def fetch_grid_stops(bbox: list[float], grid: tuple[int, int]) -> tuple[list[dict[str, Any]], int, int, list[str]]:
    south, west, north, east = bbox
    rows, cols = grid
    d_lat = (north - south) / rows
    d_lng = (east - west) / cols
    seen: dict[str, dict[str, Any]] = {}
    cells_with_stops = 0
    errors: list[str] = []

    for r in range(rows):
        for c in range(cols):
            cs = south + r * d_lat
            cn = cs + d_lat
            cw = west + c * d_lng
            ce = cw + d_lng
            data, _, err = http_get_json(
                "/api/v1/map/stops",
                {"min": f"{cs:.5f},{cw:.5f}", "max": f"{cn:.5f},{ce:.5f}"},
            )
            time.sleep(REQUEST_DELAY_S)
            if err is not None:
                errors.append(f"map/stops[{r},{c}]: {err}")
                continue
            if isinstance(data, list) and data:
                cells_with_stops += 1
                for stop in data:
                    if isinstance(stop, dict) and stop.get("stopId"):
                        seen[stop["stopId"]] = stop

    return list(seen.values()), cells_with_stops, rows * cols, errors


def pick_sample_stops(stops: list[dict[str, Any]], bbox: list[float], max_stops: int = 8) -> list[dict[str, Any]]:
    if not stops:
        return []
    # Deduplicate by parentId/stopId so hubs aren't sampled repeatedly.
    unique: dict[str, dict[str, Any]] = {}
    for st in stops:
        key = st.get("parentId") or st.get("stopId")
        if key and key not in unique:
            unique[key] = st
    pool = list(unique.values())
    if len(pool) <= max_stops:
        return pool

    # Prefer a spread near the city center and evenly across the list.
    c_lat = (bbox[0] + bbox[2]) / 2.0
    c_lng = (bbox[1] + bbox[3]) / 2.0
    pool.sort(key=lambda s: math.hypot(s.get("lat", 0.0) - c_lat, s.get("lon", 0.0) - c_lng))
    step = max(1, len(pool) // max_stops)
    return [pool[i] for i in range(0, len(pool), step)][:max_stops]


def audit_stoptimes(stops: list[dict[str, Any]]) -> dict[str, Any]:
    if not stops:
        return {
            "sampledStops": 0,
            "stopsWithDepartures": 0.0,
            "realtimeRatio": 0.0,
            "modes": [],
            "totalDeparturesSampled": 0,
            "errors": [],
        }

    with_deps = 0
    total_deps = 0
    rt_deps = 0
    modes: set[str] = set()
    errors: list[str] = []

    for st in stops:
        stop_id = st.get("parentId") or st.get("stopId")
        data, _, err = http_get_json("/api/v1/stoptimes", {"stopId": stop_id, "n": 10})
        time.sleep(REQUEST_DELAY_S)
        if err is not None:
            errors.append(f"stoptimes[{stop_id}]: {err}")
            continue
        stop_times = data.get("stopTimes", []) if isinstance(data, dict) else []
        if stop_times:
            with_deps += 1
        for t in stop_times:
            total_deps += 1
            if t.get("realTime"):
                rt_deps += 1
            mode = t.get("mode")
            if mode:
                modes.add(str(mode).upper())

    return {
        "sampledStops": len(stops),
        "stopsWithDepartures": round(with_deps / len(stops), 3),
        "realtimeRatio": round((rt_deps / total_deps) if total_deps else 0.0, 3),
        "modes": sorted(modes),
        "totalDeparturesSampled": total_deps,
        "errors": errors,
    }


def audit_plan(od_pairs: list[tuple[str, tuple[float, float], tuple[float, float]]]) -> dict[str, Any]:
    if not od_pairs:
        return {"testedPairs": 0, "planSuccessRate": 0.0, "p50LatencyMs": None, "p95LatencyMs": None, "details": []}

    ok = 0
    latencies: list[float] = []
    details: list[dict[str, Any]] = []
    transit_modes = {"BUS", "COACH", "TRAM", "SUBWAY", "METRO", "RAIL", "REGIONAL_RAIL", "FERRY"}

    for label, (olat, olng), (dlat, dlng) in od_pairs:
        data, elapsed_ms, err = http_get_json(
            "/api/v1/plan",
            {
                "fromPlace": f"{olat:.5f},{olng:.5f}",
                "toPlace": f"{dlat:.5f},{dlng:.5f}",
                "transitModes": "TRANSIT",
                "numItineraries": 3,
            },
        )
        time.sleep(REQUEST_DELAY_S)
        latencies.append(elapsed_ms)
        itins = data.get("itineraries", []) if isinstance(data, dict) else []
        transit_itins = [
            it
            for it in itins
            if any(str(leg.get("mode", "")).upper() in transit_modes for leg in it.get("legs", []))
        ]
        success = len(transit_itins) > 0
        if success:
            ok += 1
        entry: dict[str, Any] = {
            "route": label,
            "ok": success,
            "itinerariesTotal": len(itins),
            "itinerariesTransit": len(transit_itins),
            "latencyMs": round(elapsed_ms),
        }
        if transit_itins:
            first = transit_itins[0]
            dur = first.get("duration")
            if isinstance(dur, (int, float)):
                entry["firstDurationMin"] = round(dur / 60.0, 1)
            entry["firstModes"] = sorted(
                {str(leg.get("mode", "")).upper() for leg in first.get("legs", []) if leg.get("mode")}
            )
        if err:
            entry["error"] = err
        details.append(entry)

    lat_sorted = sorted(latencies)
    p50 = round(statistics.median(lat_sorted)) if lat_sorted else None
    p95_idx = min(len(lat_sorted) - 1, math.ceil(0.95 * len(lat_sorted)) - 1) if lat_sorted else 0
    p95 = round(lat_sorted[p95_idx]) if lat_sorted else None

    return {
        "testedPairs": len(od_pairs),
        "planSuccessRate": round(ok / len(od_pairs), 3),
        "p50LatencyMs": p50,
        "p95LatencyMs": p95,
        "details": details,
    }


def decide_policy(stops_count: int, stops_with_deps: float, plan_success: float) -> str:
    if plan_success >= 0.90 and stops_with_deps >= 0.80:
        return "transitous_only"
    if stops_count > 0 and (plan_success > 0.0 or stops_with_deps > 0.0):
        return "transitous_with_fallback"
    return "webview_only"


def audit_region(region: dict[str, Any]) -> dict[str, Any]:
    print(f"==> Auditing {region['name']} ({region['id']})...", file=sys.stderr)
    stops, cells_with_stops, total_cells, stop_errors = fetch_grid_stops(region["bbox"], region["grid"])
    sample = pick_sample_stops(stops, region["bbox"])
    dep_stats = audit_stoptimes(sample)
    plan_stats = audit_plan(region["od_pairs"])

    policy = decide_policy(len(stops), dep_stats["stopsWithDepartures"], plan_stats["planSuccessRate"])
    result = {
        "id": region["id"],
        "name": region["name"],
        "country": region["country"],
        "bbox": region["bbox"],
        "dataStatus": region["dataStatus"],
        "sources": region["sources"],
        "stopsFound": len(stops),
        "gridCellsWithStops": f"{cells_with_stops}/{total_cells}",
        "sampledStops": dep_stats["sampledStops"],
        "stopsWithDepartures": dep_stats["stopsWithDepartures"],
        "realtimeRatio": dep_stats["realtimeRatio"],
        "hasRealtime": dep_stats["realtimeRatio"] > 0.0,
        "modes": dep_stats["modes"],
        "planSuccessRate": plan_stats["planSuccessRate"],
        "p50LatencyMs": plan_stats["p50LatencyMs"],
        "p95LatencyMs": plan_stats["p95LatencyMs"],
        "policy": policy,
        "planDetails": plan_stats["details"],
        "errors": stop_errors + dep_stats["errors"],
    }
    print(
        f"    stops={len(stops)} ({cells_with_stops}/{total_cells} cells) "
        f"deps={dep_stats['stopsWithDepartures']:.0%} rt={dep_stats['realtimeRatio']:.0%} "
        f"plan={plan_stats['planSuccessRate']:.0%} -> {policy}",
        file=sys.stderr,
    )
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit Transitous coverage for AR/UY.")
    parser.add_argument("--out", default="docs/transit-coverage-ar-uy.json", help="Output JSON path")
    parser.add_argument("--cities", nargs="*", help="Subset of region IDs to audit")
    args = parser.parse_args()

    selected = REGIONS
    if args.cities:
        wanted = set(args.cities)
        selected = [r for r in REGIONS if r["id"] in wanted]
        if not selected:
            print(f"No matching region IDs in {args.cities}", file=sys.stderr)
            return 2

    regions_out = [audit_region(r) for r in selected]
    manifest = {
        "generatedAt": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "source": BASE_URL,
        "regions": regions_out,
    }

    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2, ensure_ascii=False)
        f.write("\n")

    print(f"Wrote {args.out}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

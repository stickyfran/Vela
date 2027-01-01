# On-Device Frequency-RAPTOR, Transitous Ranking, and AR/UY Collector Blueprint

This document covers Vela Maps' Moovit-style transit routing architecture on `feature/transporte-ya`, the shared SQLite Transit Pack v2 format, verified open transit data sources across Argentina and Uruguay, and the design for a future server-side live-GPS travel-time collector.

## 1. Two-Layer Routing Architecture

1. **Part B: On-device Frequency-RAPTOR + Live GPS ETA re-ranking (`:core/transit/raptor/`)**
   - Used first whenever a bundled regional SQLite Transit Pack v2 covers both origin and destination (starting with Montevideo STM + metropolitan suburban lines in `app/src/main/assets/stm_uy.sqlite.gz`).
   - Runs purely in memory on the JVM with zero WebView overhead and millisecond latency, preventing crashes and stutter on low-RAM devices.
   - Performs an exact Round-1 direct scan followed by Rounds 1-3 Multi-Criteria Frequency-RAPTOR (up to 2 transfers) using generalized cost weights tuned per `routePref`:
     - `0` (Balanced): `walkWeight = 1.8`, `waitWeight = 1.5`, `transferPenalty = 360 s`, `maxAccessWalk = 950 m`, `maxTransferWalk = 350 m`.
     - `2` (Fewer transfers): `walkWeight = 1.6`, `waitWeight = 1.4`, `transferPenalty = 900 s`, `maxAccessWalk = 1100 m`, `maxTransferWalk = 350 m`.
     - `3` (Less walking): `walkWeight = 3.2`, `waitWeight = 1.4`, `transferPenalty = 300 s`, `maxAccessWalk = 550 m` (widens if no stops found), `maxTransferWalk = 220 m`.
   - Applies mode comfort biases (`SUBWAY -90 s`, `TRAIN -60 s`, `TRAM -30 s`, `BUS 0 s`), street-adjusted walk timing (`dist * 1.25 / 1.3 m/s`), direct-walk sanity filtering, anti-loop line checks, and same-line variant deduplication.
   - **Live ETA re-ranking:** When `timeMode == 0` ("Leave now"), approaching vehicles are matched onto candidate variants (by exact `variantSuffix` when available, otherwise tight `<= 120 m` line fallback) and projected onto `cum_dist_m`. The nominal `headway / 2` first wait is replaced by the real ETA, surfacing a live-clock diff (`scheduledText`) on the boarding stop when it differs by 60 s or more.
   - **Exact route geometry:** Winning ride legs slice the variant's stored real polyline between `cum_dist_m[boardSeq]` and `cum_dist_m[alightSeq]` using interpolated endpoints (`TransitGeometry.slicePolyline`).

2. **Part A: Upgraded Transitous (MOTIS v2) Client + `TransitRanker`**
   - When no local pack covers the trip (or Google is off / walk-only / empty), Vela calls `Transitous.plan(...)` with `numItineraries = 8` (up from 5) and optional `routePref`.
   - When `routePref == 3` (Less walking), requests add `maxPreTransitTime=600&maxPostTransitTime=600` and retry once unconstrained if empty (for suburban trips with longer walks to stops).
   - `maxTransfers=0` is intentionally avoided on `/api/v1/plan` because MOTIS v1 interprets it as zero transit legs.
   - `TransitRanker` applies the same generalized-cost weights, collapses near-duplicate line sequences departing within 180 s, and selects Pareto-diverse trade-offs (best balanced, fastest, fewest transfers, least walking) while leaving `TransitOrder` untouched for exact-contract callers.

## 2. Transit Pack v2 Schema

Both `upgrade-stm` and `from-gtfs` in `scripts/build_transit_pack.py` emit identical gzipped SQLite files (`schema_version = 2`):

```sql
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
```

- **Polyline encoding:** zlib-compressed LEB128 varints of ZigZag-encoded `(dlat, dlng)` deltas quantized to `1e-6` degrees (matching `MontevideoStmClient.decodePolyline`).
- **Time buckets (`bucket` column, matching `TimeBucket` enum):**
  - `0` `WEEKDAY_AM_PEAK`: Mon-Fri 07:00-09:59
  - `1` `WEEKDAY_MIDDAY`: Mon-Fri 10:00-15:59
  - `2` `WEEKDAY_PM_PEAK`: Mon-Fri 16:00-19:59
  - `3` `WEEKDAY_NIGHT`: Mon-Fri 20:00-06:59
  - `4` `WEEKEND_DAY`: Sat-Sun 07:00-20:59
  - `5` `WEEKEND_NIGHT`: Sat-Sun 21:00-06:59
- **App asset upgrades:** `VelaApp.kt` stores `stm_uy.version` beside the unpacked `filesDir/stm_uy.sqlite`. Incrementing `stmPackVersion` forces a clean `resetDb()` and re-extraction on existing installs.
- **Montevideo STM v2 metrics:** `10,234` stops, `1,889` variants, `71,798` stop-variant mappings (`99.5%` within 50 m of polyline, `99.9%` within 150 m, `0` sequence anomalies), `11,334` bucket profiles (`sample_count = 0` heuristic priors ready to be replaced by empirical data).

### Building or Upgrading Packs

```bash
# Upgrade an STM v1 sqlite(.gz) in place
python3 scripts/build_transit_pack.py upgrade-stm app/src/main/assets/stm_uy.sqlite.gz app/src/main/assets/stm_uy.sqlite.gz

# Convert any GTFS zip archive into a Transit Pack v2
python3 scripts/build_transit_pack.py from-gtfs city_gtfs.zip out_pack.sqlite.gz \
  --pack-id city_id --agency "City Transit" --timezone America/Argentina/Buenos_Aires

# Inspect schema version, row counts, bbox, and monotonic stop order
python3 scripts/build_transit_pack.py inspect app/src/main/assets/stm_uy.sqlite.gz
```

## 3. Verified Open Transit Data Sources (Argentina & Uruguay)

| Region | Static Stops / Routes / Schedules | Live GPS / Arrivals | Status & Notes |
| --- | --- | --- | --- |
| **Montevideo & Metro (UY)** | `app/src/main/assets/stm_uy.sqlite.gz` (STM urban + suburban CSV/SHP from `catalogodatos.gub.uy`) | `https://feed.montevideobus.app/v1/stm-online` (no auth GeoJSON) | Active in app via Pack v2 + Frequency-RAPTOR. Missing from Transitous because STM publishes CSV/SHP, not GTFS. |
| **Uruguay Interdepartamental (UY)** | MTOP GTFS on `catalogodatos.gub.uy` (`gtfs_20260921.zip`) | None standard | Active in Transitous `feeds/uy.json` (`MTOP-interdepartamental`). |
| **Buenos Aires / AMBA (AR)** | Transporte YA cached stops/routes, BA Data (`data.buenosaires.gob.ar`), Mobility Database `mdb-6` (Subte) and `mdb-647` (Trenes Argentinos) | Transporte YA `/v2/countries/ar/colectivos/vehiclePositions` | Transitous `feeds/ar.json` currently carries only `Trenes-Argentinos-AMBA` (`extend-calendar: true`). BA Data API/GTFS feeds are suspended/under review; Mobility Database retains historical archives. Issue `#1892` closed expired buses/subte feeds. |
| **Cordoba (AR)** | Gobierno Abierto (`gobiernoabierto.cordoba.gob.ar` GTFS dataset `3319` + stops/routes) | Tu Bondi (`micronauta4.dnsalias.net/web/urbano/?conf=cbaciudad`) | Static GTFS exists but calendar is stale; needs periodic re-calendaring or collector-measured profiles. |
| **Mendoza (AR)** | MendoTran (`mendotran.mendoza.gov.ar`), historical `avilaton/tptmdz-data` | MendoTran OneBusAway (`mendotran.oba.visionblo.com`) | Active real-time arrival portal; good candidate for a future pack adapter. |
| **Mar del Plata (AR)** | Cuándo Llega municipal routes/stops | `appsvr.mardelplata.gob.ar/cuando/index.html` | Municipal portal active; no official GTFS published on Transitous. |
| **Rosario (AR)** | Municipal open stops/routes / MOVI | Municipal arrival services | Fragmented format; OSM `public_transport` v2 can bootstrap base geometry. |
| **Fallback (National)** | OpenStreetMap `public_transport` v2 relations + Transitous (`api.transitous.org`) | Feed-dependent | Useful for bootstrapping route geometry where municipal GTFS is missing. |

## 4. Future Live-GPS Travel-Time Collector Server Blueprint

Because `TransitNetwork` and `TransitPackSqliteLoader` already read `variant_profiles` and `segment_profiles` keyed by `(variant_id, seq, bucket)`, a future collector server can dramatically improve ETA accuracy across every hour and day of the week without changing the app routing algorithm.

### Pipeline Stages

1. **Poller (every 15-30 s per region)**
   - Ingests live vehicle snapshots (`stm-online` GeoJSON for Montevideo, Transporte YA `vehiclePositions` for AMBA, plus future OneBusAway/municipal adapters).
   - Stores raw observations `(collected_at, pack_id, vehicle_id, line, variant_suffix, lat, lng, speed_kmh)` in a rolling time-series table (PostgreSQL/TimescaleDB or daily SQLite shards, retaining 30-90 days).
   - Deduplicates unchanged vehicle timestamps to avoid inflating stationary counts.

2. **Map-Matching & Progress Tracking**
   - Loads the same canonical Pack v2 variants (`stops`, `stop_variants`, `polyline`).
   - Projects each ping onto the variant's polyline using the same equirectangular projection as `TransitGeometry.kt` to obtain `(variant_id, s_m, perp_dist_m)`.
   - Rejects GPS pings with `perp_dist_m > 120 m` (detours, depots, GPS jumps) and rejects vehicles outside the active direction/order (`s_m` decreasing by more than 40 m).

3. **Stop-Passage Detection & Headway Measurement**
   - Tracks per-vehicle state `(last_seq, last_s_m, last_ts)`. When a vehicle crosses `cum_dist_m[seq]` between two consecutive pings within `<= 120 s`, interpolates the exact crossing timestamp `t_cross[vehicle, seq]`.
   - Emits a segment observation `(variant_id, seq, bucket, duration_s = t_cross[seq+1] - t_cross[seq])` whenever `5 <= duration_s <= 1800` and the vehicle did not park at a terminal/depot.
   - Records inter-arrival headways at key anchor stops `(t_cross[v_n, seq] - t_cross[v_{n-1}, seq])` per `(variant_id, bucket)`, filtering gaps outside `60..7200 s`.

4. **Robust Aggregation & Outlier Rejection**
   - For each `(variant_id, seq, bucket)` with at least `N >= 10` observations:
     - Computes **P50 (median)** for typical travel time and **P75** for conservative buffer scoring (or stores P50 in `duration_s` and P75 in a future column).
     - Drops extreme outliers outside `[P10, P90]` or implausible speeds (`< 3 km/h` stall or `> 100 km/h` urban jump).
   - For each `(variant_id, bucket)`, computes median headway (`headway_s`), median commercial speed (`speed_kmh`), and total valid `sample_count`.
   - Retains heuristic priors (`sample_count = 0`) wherever observed sample count is still below threshold.

5. **Weekly Dual Export**
   - **Export A (Vela Transit Pack v2):** Writes updated `variant_profiles` and `segment_profiles` into a fresh `*.sqlite.gz` (plus a tiny JSON manifest with `pack_id`, `version`, `sha256`, `url`, `built_at`), so the app can either bundle updated packs or download regional updates delta-style in the future.
   - **Export B (Standard GTFS `.zip`):** Generates valid `agency.txt`, `stops.txt`, `routes.txt`, `trips.txt`, `stop_times.txt`, `frequencies.txt`, `calendar.txt`, and `shapes.txt` from the canonical variants and median bucket profiles so feeds can also be submitted upstream to Transitous / MOTIS for everyone.

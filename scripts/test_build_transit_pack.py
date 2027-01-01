"""Unit tests for scripts/build_transit_pack.py."""

import gzip
import os
import sqlite3
import tempfile
import unittest
import zipfile

import build_transit_pack as btp


class BuildTransitPackTest(unittest.TestCase):
    def test_polyline_round_trip(self):
        pts = [
            (38.544012, -121.740511),
            (38.545123, -121.730112),
            (38.546999, -121.719004),
        ]
        blob = btp.encode_polyline(pts)
        self.assertIsNotNone(blob)
        decoded = btp.decode_polyline(blob)
        self.assertEqual(len(decoded), len(pts))
        for (alat, alng), (blat, blng) in zip(pts, decoded):
            self.assertAlmostEqual(alat, blat, places=5)
            self.assertAlmostEqual(alng, blng, places=5)

    def test_upgrade_stm_v1_to_v2(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            v1_db = os.path.join(tmpdir, "v1.sqlite")
            v1_gz = os.path.join(tmpdir, "v1.sqlite.gz")
            out_gz = os.path.join(tmpdir, "v2.sqlite.gz")

            con = sqlite3.connect(v1_db)
            con.executescript(
                """
                CREATE TABLE stops (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, lat REAL NOT NULL,
                    lon REAL NOT NULL, is_suburban INTEGER NOT NULL DEFAULT 0,
                    lines_csv TEXT NOT NULL DEFAULT ''
                );
                CREATE TABLE variants (
                    variant_id TEXT PRIMARY KEY, line TEXT NOT NULL, way TEXT NOT NULL,
                    origin TEXT NOT NULL, destination TEXT NOT NULL,
                    is_suburban INTEGER NOT NULL DEFAULT 0, polyline BLOB
                );
                CREATE TABLE stop_variants (
                    stop_id TEXT NOT NULL, variant_id TEXT NOT NULL,
                    PRIMARY KEY (stop_id, variant_id)
                );
                """
            )
            poly_pts = [
                (38.5440, -121.7400),
                (38.5440, -121.7300),
                (38.5440, -121.7200),
            ]
            # Insert stops out of order to ensure seq sorts by cumulative distance.
            con.executemany(
                "INSERT INTO stops VALUES (?, ?, ?, ?, ?, ?)",
                [
                    ("mvd:3", "East", 38.5440, -121.7202, 0, "121"),
                    ("mvd:1", "West", 38.5440, -121.7398, 0, "121"),
                    ("mvd:2", "Mid", 38.5441, -121.7300, 0, "121"),
                ],
            )
            con.execute(
                "INSERT INTO variants VALUES (?, ?, ?, ?, ?, ?, ?)",
                ("u:1", "121", "A", "West", "East", 0, btp.encode_polyline(poly_pts)),
            )
            con.executemany(
                "INSERT INTO stop_variants VALUES (?, ?)",
                [("mvd:3", "u:1"), ("mvd:1", "u:1"), ("mvd:2", "u:1")],
            )
            con.commit()
            con.close()

            btp.write_gzip_sqlite(v1_db, v1_gz)
            btp.upgrade_stm(v1_gz, out_gz)

            v2_db = os.path.join(tmpdir, "v2.sqlite")
            btp.read_gzip_or_raw_sqlite(out_gz, v2_db)
            out = sqlite3.connect(v2_db)
            meta = dict(out.execute("SELECT key, value FROM pack_meta").fetchall())
            self.assertEqual(meta["schema_version"], "2")
            self.assertEqual(meta["pack_id"], "stm_uy")

            sv = out.execute(
                "SELECT stop_id, seq, cum_dist_m FROM stop_variants WHERE variant_id = 'u:1' ORDER BY seq"
            ).fetchall()
            self.assertEqual([r[0] for r in sv], ["mvd:1", "mvd:2", "mvd:3"])
            self.assertEqual([r[1] for r in sv], [0, 1, 2])
            self.assertLess(sv[0][2], sv[1][2])
            self.assertLess(sv[1][2], sv[2][2])

            profs = out.execute("SELECT COUNT(*) FROM variant_profiles WHERE variant_id = 'u:1'").fetchone()[0]
            self.assertEqual(profs, 6)
            out.execute("SELECT COUNT(*) FROM segment_profiles").fetchone()
            out.close()

    def test_from_gtfs_builds_v2_pack(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            gtfs_zip = os.path.join(tmpdir, "gtfs.zip")
            out_gz = os.path.join(tmpdir, "davis.sqlite.gz")

            with zipfile.ZipFile(gtfs_zip, "w") as zf:
                zf.writestr(
                    "stops.txt",
                    "stop_id,stop_name,stop_lat,stop_lon\n"
                    "S1,West,38.5440,-121.7400\n"
                    "S2,Mid,38.5440,-121.7300\n"
                    "S3,East,38.5440,-121.7200\n",
                )
                zf.writestr(
                    "routes.txt",
                    "route_id,route_short_name,route_type,route_color\n"
                    "R1,42A,3,0072BC\n",
                )
                zf.writestr(
                    "calendar.txt",
                    "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday\n"
                    "WD,1,1,1,1,1,0,0\n",
                )
                zf.writestr(
                    "trips.txt",
                    "route_id,service_id,trip_id,direction_id,trip_headsign,shape_id\n"
                    "R1,WD,T1,0,East,SH1\n"
                    "R1,WD,T2,0,East,SH1\n",
                )
                zf.writestr(
                    "stop_times.txt",
                    "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n"
                    "T1,08:00:00,08:00:00,S1,1\n"
                    "T1,08:04:00,08:04:00,S2,2\n"
                    "T1,08:08:00,08:08:00,S3,3\n"
                    "T2,08:15:00,08:15:00,S1,1\n"
                    "T2,08:19:00,08:19:00,S2,2\n"
                    "T2,08:23:00,08:23:00,S3,3\n",
                )
                zf.writestr(
                    "shapes.txt",
                    "shape_id,shape_pt_lat,shape_pt_lon,shape_pt_sequence\n"
                    "SH1,38.5440,-121.7400,1\n"
                    "SH1,38.5440,-121.7300,2\n"
                    "SH1,38.5440,-121.7200,3\n",
                )

            btp.from_gtfs(gtfs_zip, out_gz, pack_id="test_davis", agency="Unitrans", timezone="America/Los_Angeles")

            db_path = os.path.join(tmpdir, "out.sqlite")
            with gzip.open(out_gz, "rb") as gz, open(db_path, "wb") as f:
                f.write(gz.read())
            con = sqlite3.connect(db_path)
            meta = dict(con.execute("SELECT key, value FROM pack_meta").fetchall())
            self.assertEqual(meta["schema_version"], "2")
            self.assertEqual(meta["pack_id"], "test_davis")
            self.assertEqual(con.execute("SELECT COUNT(*) FROM stops").fetchone()[0], 3)
            self.assertEqual(con.execute("SELECT COUNT(*) FROM variants").fetchone()[0], 1)
            self.assertEqual(con.execute("SELECT COUNT(*) FROM stop_variants").fetchone()[0], 3)
            # AM peak bucket 0 should have inferred 900s headway from T1 (08:00) and T2 (08:15).
            hw = con.execute("SELECT headway_s FROM variant_profiles WHERE bucket = 0").fetchone()[0]
            self.assertEqual(hw, 900)
            seg_dur = con.execute("SELECT duration_s, sample_count FROM segment_profiles WHERE seq = 0 AND bucket = 0").fetchone()
            self.assertEqual(seg_dur, (240, 2))
            con.close()


if __name__ == "__main__":
    unittest.main()

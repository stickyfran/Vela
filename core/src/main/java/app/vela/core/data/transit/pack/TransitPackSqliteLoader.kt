package app.vela.core.data.transit.pack

import android.database.sqlite.SQLiteDatabase
import app.vela.core.model.LatLng
import app.vela.core.model.TransitMode
import app.vela.core.transit.raptor.BucketProfile
import app.vela.core.transit.raptor.RaptorPattern
import app.vela.core.transit.raptor.RaptorStop
import app.vela.core.transit.raptor.TimeBucket
import app.vela.core.transit.raptor.TransitNetwork
import java.time.ZoneId
import java.util.Locale

/**
 * Loads a regional Transit Pack v2 SQLite database into a pure-JVM [TransitNetwork]
 * for on-device Frequency-RAPTOR routing and live GPS arrival projection.
 */
object TransitPackSqliteLoader {
    private data class VariantMeta(
        val variantId: String,
        val line: String,
        val headsign: String,
        val isSuburban: Boolean,
        val mode: TransitMode,
        val colorHex: String,
    )

    private data class StopSeqEntry(
        val stopIdx: Int,
        val seq: Int,
        val cumDistM: Int,
    )

    fun load(
        database: SQLiteDatabase,
        defaultColorForLine: (String) -> String,
    ): TransitNetwork? {
        if (!hasTable(database, "pack_meta")) return null
        val meta = HashMap<String, String>()
        runCatching {
            database.rawQuery("SELECT key, value FROM pack_meta", null).use { c ->
                while (c.moveToNext()) {
                    val k = c.getString(0) ?: continue
                    val v = c.getString(1) ?: continue
                    meta[k] = v
                }
            }
        }.onFailure { return null }

        val schemaVersion = meta["schema_version"]?.toIntOrNull() ?: 0
        if (schemaVersion < 2) return null

        val stops = ArrayList<RaptorStop>(10_500)
        val stopIndex = HashMap<String, Int>(16_384)
        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLng = Double.POSITIVE_INFINITY
        var maxLng = Double.NEGATIVE_INFINITY

        runCatching {
            database.rawQuery("SELECT id, name, lat, lon, is_suburban FROM stops", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: id
                    val lat = c.getDouble(2)
                    val lon = c.getDouble(3)
                    val isSub = c.getInt(4) != 0
                    val idx = stops.size
                    stopIndex[id] = idx
                    stops.add(RaptorStop(id = id, name = name, lat = lat, lng = lon, isSuburban = isSub))
                    if (lat < minLat) minLat = lat
                    if (lat > maxLat) maxLat = lat
                    if (lon < minLng) minLng = lon
                    if (lon > maxLng) maxLng = lon
                }
            }
        }.onFailure { return null }
        if (stops.isEmpty()) return null

        val variantColumns = tableColumns(database, "variants")
        val hasMode = "mode" in variantColumns
        val hasColor = "color_hex" in variantColumns
        val variantSql = buildString {
            append("SELECT variant_id, line, origin, destination, is_suburban")
            append(if (hasMode) ", mode" else ", 'BUS'")
            append(if (hasColor) ", color_hex" else ", ''")
            append(" FROM variants")
        }

        val variantMetas = LinkedHashMap<String, VariantMeta>(2_048)
        runCatching {
            database.rawQuery(variantSql, null).use { c ->
                while (c.moveToNext()) {
                    val vid = c.getString(0) ?: continue
                    val line = c.getString(1)?.trim().orEmpty()
                    if (line.isEmpty()) continue
                    val origin = c.getString(2)?.trim().orEmpty()
                    val dest = c.getString(3)?.trim().orEmpty()
                    val isSub = c.getInt(4) != 0
                    val mode = parseMode(c.getString(5))
                    val rawColor = c.getString(6)?.trim().orEmpty()
                    val color = rawColor.ifBlank { defaultColorForLine(line) }
                    val headsign = dest.ifBlank { origin }
                    variantMetas[vid] = VariantMeta(vid, line, headsign, isSub, mode, color)
                }
            }
        }.onFailure { return null }

        val svByVariant = HashMap<String, ArrayList<StopSeqEntry>>(variantMetas.size * 2)
        runCatching {
            database.rawQuery(
                "SELECT variant_id, stop_id, seq, cum_dist_m FROM stop_variants ORDER BY variant_id, seq",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val vid = c.getString(0) ?: continue
                    val sid = c.getString(1) ?: continue
                    val stopIdx = stopIndex[sid] ?: continue
                    val seq = c.getInt(2)
                    val cumDist = c.getInt(3)
                    svByVariant.getOrPut(vid) { ArrayList(32) }.add(StopSeqEntry(stopIdx, seq, cumDist))
                }
            }
        }.onFailure { return null }

        val profilesByVariant = HashMap<String, Array<BucketProfile?>>(variantMetas.size * 2)
        if (hasTable(database, "variant_profiles")) {
            runCatching {
                database.rawQuery(
                    "SELECT variant_id, bucket, headway_s, speed_kmh, sample_count FROM variant_profiles",
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val vid = c.getString(0) ?: continue
                        val bucket = c.getInt(1)
                        if (bucket !in 0 until TimeBucket.COUNT) continue
                        val hw = c.getInt(2)
                        val spd = c.getDouble(3)
                        val cnt = c.getInt(4)
                        val arr = profilesByVariant.getOrPut(vid) { arrayOfNulls(TimeBucket.COUNT) }
                        arr[bucket] = BucketProfile(hw, spd, cnt)
                    }
                }
            }
        }

        val segOverridesByVariant = HashMap<String, Array<IntArray?>>()
        if (hasTable(database, "segment_profiles")) {
            runCatching {
                database.rawQuery(
                    "SELECT variant_id, seq, bucket, duration_s FROM segment_profiles WHERE duration_s > 0",
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val vid = c.getString(0) ?: continue
                        val entries = svByVariant[vid] ?: continue
                        val segCount = entries.size - 1
                        val seq = c.getInt(1)
                        val bucket = c.getInt(2)
                        val dur = c.getInt(3)
                        if (segCount <= 0 || seq !in 0 until segCount || bucket !in 0 until TimeBucket.COUNT) continue
                        val byBucket = segOverridesByVariant.getOrPut(vid) { arrayOfNulls(TimeBucket.COUNT) }
                        val arr = byBucket[bucket] ?: IntArray(segCount).also { byBucket[bucket] = it }
                        arr[seq] = dur
                    }
                }
            }
        }

        val agency = meta["agency"].orEmpty()
        val packId = meta["pack_id"].orEmpty().ifBlank { "pack" }
        val zoneId = runCatching { ZoneId.of(meta["timezone"] ?: "UTC") }.getOrElse { ZoneId.of("UTC") }
        val patterns = ArrayList<RaptorPattern>(variantMetas.size)

        for ((vid, vm) in variantMetas) {
            val entries = svByVariant[vid] ?: continue
            if (entries.size < 2) continue
            entries.sortBy { it.seq }
            val stopIndices = IntArray(entries.size)
            val cumDistM = IntArray(entries.size)
            var prevDist = 0
            for (i in entries.indices) {
                stopIndices[i] = entries[i].stopIdx
                val d = maxOf(prevDist, entries[i].cumDistM)
                cumDistM[i] = d
                prevDist = d
            }
            patterns.add(
                RaptorPattern(
                    variantId = vm.variantId,
                    line = vm.line,
                    headsign = vm.headsign,
                    mode = vm.mode,
                    colorHex = vm.colorHex,
                    isSuburban = vm.isSuburban,
                    agency = agency,
                    stopIndices = stopIndices,
                    cumDistM = cumDistM,
                    profiles = profilesByVariant[vid] ?: arrayOfNulls(TimeBucket.COUNT),
                    segmentDurationSec = segOverridesByVariant[vid],
                ),
            )
        }
        if (patterns.isEmpty()) return null

        val metaMinLat = meta["min_lat"]?.toDoubleOrNull() ?: minLat
        val metaMaxLat = meta["max_lat"]?.toDoubleOrNull() ?: maxLat
        val metaMinLng = meta["min_lng"]?.toDoubleOrNull() ?: minLng
        val metaMaxLng = meta["max_lng"]?.toDoubleOrNull() ?: maxLng

        return TransitNetwork(
            packId = packId,
            agency = agency,
            zoneId = zoneId,
            minLat = metaMinLat,
            maxLat = metaMaxLat,
            minLng = metaMinLng,
            maxLng = metaMaxLng,
            stops = stops,
            patterns = patterns,
        )
    }

    fun readPolyline(
        database: SQLiteDatabase,
        variantId: String,
        decode: (ByteArray) -> List<LatLng>,
    ): List<LatLng>? {
        return runCatching {
            database.rawQuery(
                "SELECT polyline FROM variants WHERE variant_id = ?",
                arrayOf(variantId),
            ).use { c ->
                if (c.moveToFirst()) {
                    val blob = c.getBlob(0) ?: return@use null
                    decode(blob).takeIf { it.size >= 2 }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun hasTable(database: SQLiteDatabase, name: String): Boolean = runCatching {
        database.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
            arrayOf(name),
        ).use { it.moveToFirst() }
    }.getOrDefault(false)

    private fun tableColumns(database: SQLiteDatabase, table: String): Set<String> {
        val cols = HashSet<String>()
        runCatching {
            database.rawQuery("PRAGMA table_info($table)", null).use { c ->
                while (c.moveToNext()) {
                    c.getString(1)?.let(cols::add)
                }
            }
        }
        return cols
    }

    private fun parseMode(raw: String?): TransitMode = when (raw?.trim()?.uppercase(Locale.ROOT)) {
        "SUBWAY", "METRO" -> TransitMode.SUBWAY
        "TRAIN", "RAIL" -> TransitMode.TRAIN
        "TRAM" -> TransitMode.TRAM
        "FERRY" -> TransitMode.FERRY
        else -> TransitMode.BUS
    }
}

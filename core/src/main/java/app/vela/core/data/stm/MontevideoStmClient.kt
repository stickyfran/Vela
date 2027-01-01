package app.vela.core.data.stm

import android.database.sqlite.SQLiteDatabase
import app.vela.core.data.transit.Transitous
import app.vela.core.data.transit.pack.TransitPackSqliteLoader
import app.vela.core.data.transporteya.TransporteYaClient
import app.vela.core.model.LatLng
import app.vela.core.model.StopDeparture
import app.vela.core.model.StopDepartureLine
import app.vela.core.model.StopDepartures
import app.vela.core.model.TransitItinerary
import app.vela.core.model.TransitMode
import app.vela.core.model.distanceTo
import app.vela.core.transit.raptor.FrequencyRaptor
import app.vela.core.transit.raptor.LiveVehicleSample
import app.vela.core.transit.raptor.TimeBucket
import app.vela.core.transit.raptor.TransitNetwork
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.Inflater

/**
 * Cliente para el Sistema de Transporte Metropolitano (STM) de Montevideo y Uruguay.
 * - Base offline slim (`stm_uy.sqlite.gz`): 10.234 paradas urbanas + suburbanas, 1.889 variantes y polilíneas reales.
 * - GPS en tiempo real público (sin autenticación): `https://feed.montevideobus.app/v1/stm-online`.
 */
object MontevideoStmClient {
    private const val LIVE_FEED_URL = "https://feed.montevideobus.app/v1/stm-online"
    private const val LIVE_CACHE_TTL_MS = 12_000L

    @Volatile
    var dbFile: File? = null

    @Volatile
    private var db: SQLiteDatabase? = null
    private val dbLock = Any()

    @Volatile
    private var cachedNetwork: TransitNetwork? = null
    private val networkLock = Any()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Volatile
    private var cachedLiveSnapshot: Pair<Long, List<TransporteYaClient.VehiclePosition>>? = null
    private val liveLock = Any()

    private val routeCacheLock = Any()
    private val routeCache = object : LinkedHashMap<String, TransporteYaClient.RoutePath>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TransporteYaClient.RoutePath>?): Boolean = size > 64
    }

    /** Bounding box de Montevideo, Canelones y San José (Uruguay) */
    fun isInCoverage(lat: Double, lng: Double): Boolean {
        return lat in -35.15..-34.15 && lng in -57.10..-55.20
    }

    /** Closes any open SQLite handle and drops cached graph/route state (used on pack upgrade). */
    fun resetDb() {
        synchronized(dbLock) {
            runCatching { db?.close() }
            db = null
        }
        synchronized(networkLock) {
            cachedNetwork = null
        }
        synchronized(routeCacheLock) {
            routeCache.clear()
        }
    }

    private fun openDb(): SQLiteDatabase? {
        db?.let { if (it.isOpen) return it }
        synchronized(dbLock) {
            db?.let { if (it.isOpen) return it }
            val f = dbFile ?: return null
            if (!f.exists() || f.length() == 0L) return null
            return runCatching {
                SQLiteDatabase.openDatabase(f.absolutePath, null, SQLiteDatabase.OPEN_READONLY).also { db = it }
            }.getOrNull()
        }
    }

    /** Lazily loads the upgraded Transit Pack v2 graph into memory for Frequency-RAPTOR. */
    fun getNetwork(): TransitNetwork? {
        cachedNetwork?.let { return it }
        val database = openDb() ?: return null
        return synchronized(networkLock) {
            cachedNetwork?.let { return@synchronized it }
            TransitPackSqliteLoader.load(database, ::getColorForLine)?.also { cachedNetwork = it }
        }
    }

    fun getColorForLine(linea: String): String {
        val clean = linea.trim().uppercase(Locale.ROOT)
        return when {
            clean.startsWith("D") -> "#E53935" // Diferencial
            clean.startsWith("L") -> "#00897B" // Local
            clean.startsWith("E") -> "#6A1B9A" // Expreso
            clean.startsWith("G") -> "#F57C00" // Alimentador / G
            clean.startsWith("CE") -> "#1565C0" // Céntrica
            clean.length >= 4 && clean[0].isDigit() -> "#2E7D32" // Suburbano
            else -> {
                val palette = arrayOf("#0072BC", "#00897B", "#E53935", "#5E35B1", "#D81B60", "#F57C00", "#0277BD", "#388E3C")
                palette[(clean.hashCode() and 0x7FFFFFFF) % palette.size]
            }
        }
    }

    /** Color unificado de línea según región: STM Uruguay si está en cobertura UY, sino Transporte YA (AR). */
    fun lineColorForStop(linea: String, lat: Double, lng: Double): String {
        return if (isInCoverage(lat, lng)) getColorForLine(linea)
        else TransporteYaClient.getLineColor(linea)
    }

    /** Decodifica una polilínea zlib + varints LEB128 ZigZag delta de (lat*1e6, lng*1e6). */
    fun decodePolyline(blob: ByteArray): List<LatLng> {
        return runCatching {
            val inflater = Inflater()
            inflater.setInput(blob)
            val out = ByteArrayOutputStream(blob.size * 3)
            val buf = ByteArray(1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            inflater.end()
            val raw = out.toByteArray()
            val pts = ArrayList<LatLng>(raw.size / 4)
            var i = 0
            var lat = 0L
            var lng = 0L
            while (i < raw.size) {
                var shift = 0
                var v1 = 0L
                while (i < raw.size) {
                    val b = raw[i++].toInt() and 0xFF
                    v1 = v1 or ((b and 0x7F).toLong() shl shift)
                    if ((b and 0x80) == 0) break
                    shift += 7
                }
                if (i >= raw.size) break
                shift = 0
                var v2 = 0L
                while (i < raw.size) {
                    val b = raw[i++].toInt() and 0xFF
                    v2 = v2 or ((b and 0x7F).toLong() shl shift)
                    if ((b and 0x80) == 0) break
                    shift += 7
                }
                val dlat = (v1 ushr 1) xor -(v1 and 1L)
                val dlng = (v2 ushr 1) xor -(v2 and 1L)
                lat += dlat
                lng += dlng
                pts.add(LatLng(lat / 1e6, lng / 1e6))
            }
            pts
        }.getOrDefault(emptyList())
    }

    /** Paradas STM urbanas y suburbanas dentro del bounding box. */
    fun getStopsInBox(
        south: Double,
        west: Double,
        north: Double,
        east: Double
    ): List<Transitous.MapStop> {
        val database = openDb() ?: return emptyList()
        val result = ArrayList<Transitous.MapStop>()
        runCatching {
            database.rawQuery(
                "SELECT id, name, lat, lon, lines_csv FROM stops WHERE lat BETWEEN CAST(? AS REAL) AND CAST(? AS REAL) AND lon BETWEEN CAST(? AS REAL) AND CAST(? AS REAL)",
                arrayOf(south.toString(), north.toString(), west.toString(), east.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: id
                    val lat = c.getDouble(2)
                    val lon = c.getDouble(3)
                    val linesCsv = c.getString(4).orEmpty()
                    val lines = if (linesCsv.isBlank()) emptyList() else linesCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    result.add(
                        Transitous.MapStop(
                            name = name,
                            stopId = id,
                            lat = lat,
                            lon = lon,
                            modes = listOf("BUS"),
                            lineas = lines
                        )
                    )
                }
            }
        }
        return result
    }

    /** Recorrido oficial (con todas las variantes/ramales y sentidos) de una línea STM. */
    fun getRoutePath(linea: String): TransporteYaClient.RoutePath {
        val clean = linea.trim().uppercase(Locale.ROOT)
        if (clean.isBlank()) return TransporteYaClient.RoutePath()
        synchronized(routeCacheLock) {
            routeCache[clean]?.let { return it }
        }
        val database = openDb() ?: return TransporteYaClient.RoutePath()
        val segments = mutableListOf<List<LatLng>>()
        val rich = mutableListOf<TransporteYaClient.RouteSegment>()
        fun queryBySql(sql: String) {
            database.rawQuery(sql, arrayOf(clean)).use { c ->
                while (c.moveToNext()) {
                    val vid = c.getString(0).orEmpty()
                    val l = c.getString(1).orEmpty()
                    val way = c.getString(2).orEmpty().uppercase(Locale.ROOT)
                    val origin = c.getString(3).orEmpty().ifBlank { null }
                    val dest = c.getString(4).orEmpty().ifBlank { null }
                    val blob = c.getBlob(5) ?: continue
                    val pts = decodePolyline(blob)
                    if (pts.size < 2) continue
                    val sentido = when (way) {
                        "A", "I", "0" -> 0
                        "B", "V", "1" -> 1
                        else -> -1
                    }
                    segments.add(pts)
                    rich.add(
                        TransporteYaClient.RouteSegment(
                            points = pts,
                            sentido = sentido,
                            ramal = vid.substringAfter(":"),
                            routeShortName = l,
                            routeDescription = listOfNotNull(origin, dest).joinToString(" → ").ifBlank { null },
                            from = origin,
                            to = dest
                        )
                    )
                }
            }
        }
        runCatching {
            queryBySql("SELECT variant_id, line, way, origin, destination, polyline FROM variants WHERE line = ?")
            if (segments.isEmpty()) {
                queryBySql("SELECT variant_id, line, way, origin, destination, polyline FROM variants WHERE UPPER(line) = ?")
            }
        }
        val result = TransporteYaClient.RoutePath(
            segments = segments,
            colorHex = getColorForLine(clean),
            richSegments = rich
        )
        if (result.segments.isNotEmpty()) {
            synchronized(routeCacheLock) { routeCache[clean] = result }
        }
        return result
    }

    @Serializable
    private data class StmGeoJson(
        val features: List<StmFeature> = emptyList()
    )

    @Serializable
    private data class StmFeature(
        val properties: StmProps? = null,
        val geometry: StmGeometry? = null
    )

    @Serializable
    private data class StmProps(
        val id: String = "",
        val codigoBus: Int? = null,
        val variante: Int? = null,
        val linea: String = "",
        val sublinea: String? = null,
        val destinoDesc: String? = null,
        val velocidad: Float = 0f
    )

    @Serializable
    private data class StmGeometry(
        val coordinates: List<Double> = emptyList()
    )

    /** Ómnibus STM en tiempo real desde `https://feed.montevideobus.app/v1/stm-online`. */
    fun getLiveBuses(
        http: OkHttpClient,
        lineaFilter: String? = null
    ): List<TransporteYaClient.VehiclePosition> {
        val now = System.currentTimeMillis()
        val all = synchronized(liveLock) {
            val cached = cachedLiveSnapshot
            if (cached != null && now - cached.first < LIVE_CACHE_TTL_MS) {
                cached.second
            } else {
                val req = Request.Builder()
                    .url(LIVE_FEED_URL)
                    .header("User-Agent", "VelaMaps/1.0 Android")
                    .build()
                val fetched = runCatching {
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use emptyList()
                        val body = resp.body.string()
                        val geo = json.decodeFromString<StmGeoJson>(body)
                        geo.features.mapNotNull { feat ->
                            val p = feat.properties ?: return@mapNotNull null
                            val coords = feat.geometry?.coordinates ?: return@mapNotNull null
                            if (coords.size < 2 || p.linea.isBlank()) return@mapNotNull null
                            val lng = coords[0]
                            val lat = coords[1]
                            val lineClean = p.linea.trim()
                            TransporteYaClient.VehiclePosition(
                                id = p.id.ifBlank { "stm_${lineClean}_${p.codigoBus ?: 0}" },
                                latitude = lat,
                                longitude = lng,
                                speed = p.velocidad,
                                route_id = p.variante?.toString(),
                                linea = lineClean,
                                lineaNombre = lineClean,
                                ramalNombre = p.destinoDesc?.trim()?.ifBlank { p.sublinea?.trim() },
                                label = p.codigoBus?.toString(),
                                interno = p.codigoBus?.toString(),
                                timestamp = now / 1000L,
                                color = getColorForLine(lineClean)
                            )
                        }
                    }
                }.getOrDefault(emptyList())
                if (fetched.isNotEmpty()) {
                    cachedLiveSnapshot = Pair(now, fetched)
                    fetched
                } else {
                    cached?.second.orEmpty()
                }
            }
        }
        val filter = lineaFilter?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() && it != "*" }
            ?: return all
        return all.filter { it.displayLine.trim().uppercase(Locale.ROOT) == filter }
    }

    /** Próximos arribos estimados para una parada STM combinando variantes del catálogo y GPS en vivo. */
    fun getStopDepartures(
        http: OkHttpClient,
        stopId: String,
        stopName: String?,
        stopLat: Double,
        stopLng: Double
    ): StopDepartures? {
        val database = openDb() ?: return null
        val stopLoc = LatLng(stopLat, stopLng)
        val linesMap = LinkedHashMap<String, Pair<String?, MutableList<String>>>()
        runCatching {
            database.rawQuery(
                """
                SELECT v.line, v.destination, v.variant_id
                FROM stop_variants sv
                JOIN variants v ON v.variant_id = sv.variant_id
                WHERE sv.stop_id = ?
                """.trimIndent(),
                arrayOf(stopId)
            ).use { c ->
                while (c.moveToNext()) {
                    val l = c.getString(0)?.trim().orEmpty()
                    if (l.isEmpty()) continue
                    val dest = c.getString(1)?.trim()?.takeIf { it.isNotEmpty() }
                    val vid = c.getString(2)?.substringAfter(":").orEmpty()
                    val entry = linesMap.getOrPut(l) { Pair(dest, mutableListOf()) }
                    if (vid.isNotEmpty()) entry.second.add(vid)
                }
            }
        }
        if (linesMap.isEmpty()) return null

        val live = getLiveBuses(http)
        val nowSec = System.currentTimeMillis() / 1000L
        val df = SimpleDateFormat("h:mm a", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("America/Montevideo")
        }

        val departureLines = linesMap.map { (lineName, meta) ->
            val (dest, varIds) = meta
            val varSet = varIds.toSet()
            val cands = live.filter { v ->
                v.displayLine.equals(lineName, ignoreCase = true) &&
                    (v.route_id == null || varSet.isEmpty() || v.route_id in varSet)
            }.ifEmpty {
                live.filter { it.displayLine.equals(lineName, ignoreCase = true) }
            }
            val upcoming = cands.mapNotNull { v ->
                val distM = stopLoc.distanceTo(LatLng(v.latitude, v.longitude))
                if (distM > 8000.0) return@mapNotNull null
                val speedKmh = if (v.speed in 8f..45f) v.speed.toDouble() else 18.0
                val etaSec = (distM / ((speedKmh * 1000.0) / 3600.0)).toLong().coerceAtLeast(30L)
                val ep = nowSec + etaSec
                StopDeparture(
                    clockText = df.format(Date(ep * 1000L)),
                    epochSec = ep,
                    realtime = true,
                    tripId = v.id
                )
            }.sortedBy { it.epochSec ?: Long.MAX_VALUE }.take(4)

            StopDepartureLine(
                label = lineName,
                mode = TransitMode.BUS,
                headsign = dest?.let { "a $it" } ?: "Línea $lineName",
                colorHex = getColorForLine(lineName),
                upcoming = upcoming
            )
        }.sortedBy { it.upcoming.firstOrNull()?.epochSec ?: Long.MAX_VALUE }

        return StopDepartures(stationName = stopName, lines = departureLines)
    }

    /**
     * Plans Montevideo/metropolitan STM itineraries on-device using Frequency-RAPTOR over
     * Transit Pack v2, with live GPS ETA re-ranking on the first boarding leg and exact
     * polyline slicing between board and alight stops.
     */
    fun planTrip(
        http: OkHttpClient,
        origin: LatLng,
        destination: LatLng,
        timeMode: Int = 0,
        timeEpochSec: Long? = null,
        prefer: Set<Int> = emptySet(),
        routePref: Int = 0,
    ): List<TransitItinerary> {
        if (!isInCoverage(origin.lat, origin.lng) || !isInCoverage(destination.lat, destination.lng)) {
            return emptyList()
        }
        val database = openDb() ?: return emptyList()
        val network = getNetwork() ?: return emptyList()
        val nowSec = System.currentTimeMillis() / 1000L
        val querySec = if (timeMode == 0 || timeEpochSec == null) nowSec else timeEpochSec

        val liveArrivals = if (timeMode == 0) {
            val live = runCatching { getLiveBuses(http) }.getOrDefault(emptyList())
            if (live.isNotEmpty()) {
                val bucket = TimeBucket.fromEpochSec(querySec, network.zoneId)
                val accessStops = network.stopsWithin(origin.lat, origin.lng, 1100.0)
                val samples = live.map { v ->
                    LiveVehicleSample(
                        id = v.id,
                        line = v.displayLine,
                        variantSuffix = v.route_id,
                        lat = v.latitude,
                        lng = v.longitude,
                        speedKmh = v.speed,
                    )
                }
                network.projectLiveVehicles(samples, accessStops, bucket)
            } else {
                emptyMap()
            }
        } else {
            emptyMap()
        }

        return FrequencyRaptor.plan(
            network = network,
            origin = origin,
            destination = destination,
            timeMode = timeMode,
            timeEpochSec = querySec,
            preferModes = prefer,
            routePref = routePref,
            liveArrivals = liveArrivals,
            polylineProvider = { vid -> TransitPackSqliteLoader.readPolyline(database, vid, ::decodePolyline) },
        )
    }
}

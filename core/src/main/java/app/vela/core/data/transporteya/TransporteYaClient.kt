package app.vela.core.data.transporteya

import app.vela.core.model.LatLng
import app.vela.core.model.StopDeparture
import app.vela.core.model.StopDepartureLine
import app.vela.core.model.StopDepartures
import app.vela.core.model.TransitMode
import app.vela.core.model.distanceTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Cliente de integración nativa para la red de transporte de Argentina (Transporte YA) en Vela Maps.
 * Proporciona:
 * - Posiciones de colectivos en tiempo real con rumbo, velocidad y recorrido histórico.
 * - Paradas geolocalizadas y horarios de arribos en tiempo real (estimados / programados).
 * - Trazado y geometría completa de recorridos por ramales y líneas (recorridos en el mapa).
 * - Inventario de líneas de colectivos, trenes y subtes.
 * - Firma criptográfica HMAC SHA-256 (`X-Auth-Signature` y `X-Auth-Timestamp`).
 */
object TransporteYaClient {
    private const val BASE_URL = "https://transporteya.com.ar:8999"
    private const val SECRET = "#S;gdTk(.1Gphhg_@mt_EOm-`P-q8\"m1B2X"
    private const val USER_AGENT = "TransporteYa/1.0 Android"

    var cacheDir: File? = null

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** Bounding Box de cobertura aproximada para Argentina / AMBA */
    fun isInCoverage(lat: Double, lng: Double): Boolean {
        return lat in -55.0..-21.0 && lng in -73.0..-53.0
    }

    /** Genera las cabeceras de autenticación requeridas por el backend de Transporte YA */
    private fun getAuthHeaders(): Map<String, String> {
        val ts = System.currentTimeMillis()
        val toHash = "$ts$SECRET"
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(toHash.toByteArray(StandardCharsets.UTF_8))
        val sig = StringBuilder(digest.size * 2)
        for (b in digest) {
            sig.append(String.format("%02x", b))
        }
        return mapOf(
            "X-Auth-Timestamp" to ts.toString(),
            "X-Auth-Signature" to sig.toString(),
            "User-Agent" to USER_AGENT,
            "Accept-Encoding" to "gzip"
        )
    }

    private fun getRaw(http: OkHttpClient, endpoint: String): ByteArray? {
        val url = if (endpoint.startsWith("http")) endpoint else "$BASE_URL$endpoint"
        val reqBuilder = Request.Builder().url(url)
        for ((k, v) in getAuthHeaders()) {
            reqBuilder.addHeader(k, v)
        }
        return runCatching {
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bodyBytes = resp.body?.bytes() ?: return null
                val isGzip = bodyBytes.size >= 2 && bodyBytes[0] == 0x1f.toByte() && bodyBytes[1] == 0x8b.toByte()
                if (isGzip) {
                    GZIPInputStream(ByteArrayInputStream(bodyBytes)).use { it.readBytes() }
                } else {
                    bodyBytes
                }
            }
        }.getOrNull()
    }

    private fun getText(http: OkHttpClient, endpoint: String): String? {
        val bytes = getRaw(http, endpoint) ?: return null
        return String(bytes, StandardCharsets.UTF_8)
    }

    // --------------------------------------------------------------------------------------------
    // 1. VEHÍCULOS / COLECTIVOS EN VIVO (GPS)
    // --------------------------------------------------------------------------------------------

    @Serializable
    data class VehiclePosition(
        val id: String = "",
        val latitude: Double = 0.0,
        val longitude: Double = 0.0,
        val orientacion: Float = 0f,
        val orientation: Float = 0f,
        val speed: Float = 0f,
        val route_id: String? = null,
        val linea: String? = null,
        val lineaNombre: String? = null,
        val ramalNombre: String? = null,
        val label: String? = null, // número de interno
        val interno: String? = null,
        val patente: String? = null,
        val timestamp: Long = 0L,
        val fueraServicio: Boolean = false,
        val sentido: Int = -1,
        val directionKnown: Boolean = false,
        val color: String? = null,
        val recorrido_realizado: RecorridoRealizado? = null
    ) {
        val bearing: Float
            get() = if (orientacion != 0f) orientacion else orientation

        val displayLine: String
            get() = linea?.takeIf { it.isNotBlank() }
                ?: route_id?.takeIf { it.isNotBlank() }
                ?: label?.takeIf { it.isNotBlank() }
                ?: ""

        val displayRamal: String?
            get() = ramalNombre?.takeIf { it.isNotBlank() }

        val displayInterno: String?
            get() = interno?.takeIf { it.isNotBlank() } ?: label?.takeIf { it.isNotBlank() }
    }

    @Serializable
    data class RecorridoRealizado(
        val posiciones: List<PosicionPunto> = emptyList()
    )

    @Serializable
    data class PosicionPunto(
        val latitud: Double,
        val longitud: Double,
        val timestamp: Long = 0L
    )

    // Paleta oficial de colores de líneas de colectivos (Transporte YA)
    private val DEFAULT_LINE_COLORS = mapOf(
        "1" to "#FFFF61", "2" to "#FF0000", "4" to "#0000FF", "6" to "#008080", "7" to "#007DC5", "9" to "#007DC5",
        "12" to "#808080", "15" to "#008000", "19" to "#FF0000", "20" to "#FF0000", "21" to "#0079EF", "22" to "#0079EF",
        "24" to "#008000", "25" to "#007DC5", "26" to "#0000FF", "28" to "#008000", "29" to "#0000FF", "32" to "#FF0000",
        "33" to "#008000", "34" to "#0000FF", "37" to "#008000", "39" to "#A52A2A", "41" to "#FFFF00", "42" to "#FFF098",
        "44" to "#0079EF", "45" to "#008000", "46" to "#0000FF", "47" to "#FF0000", "49" to "#292A83", "50" to "#007DC5",
        "51" to "#008000", "53" to "#0000FF", "55" to "#FF0000", "56" to "#008000", "57" to "#FFFF00", "59" to "#008000",
        "60" to "#FF0000", "61" to "#3FAB48", "62" to "#3FAB48", "63" to "#0000FF", "64" to "#0000FF", "65" to "#1D2B4F",
        "67" to "#FF0000", "68" to "#2271B3", "70" to "#008000", "71" to "#0000FF", "74" to "#0079EF", "76" to "#007DC5",
        "78" to "#008000", "79" to "#0079EF", "80" to "#FF0000", "84" to "#007DC5", "85" to "#008000", "86" to "#0000FF",
        "87" to "#008000", "88" to "#008000", "91" to "#008000", "92" to "#40E0D0", "93" to "#008000", "95" to "#008000",
        "96" to "#FF0000", "97" to "#0000FF", "98" to "#FFFF00", "100" to "#FF0000", "101" to "#008000", "102" to "#FF0000",
        "103" to "#FF0000", "105" to "#0000FF", "106" to "#000000", "107" to "#007DC5", "108" to "#007DC5", "109" to "#FF0000",
        "113" to "#0000FF", "114" to "#3FAB48", "115" to "#007DC5", "117" to "#FF0000", "118" to "#0000FF", "119" to "#008000",
        "123" to "#0000FF", "124" to "#0465B4", "126" to "#FF0000", "128" to "#FF0000", "129" to "#3FAB48", "132" to "#0000FF",
        "133" to "#FF0000", "134" to "#FF0000", "135" to "#008000", "136" to "#1D2B4F", "140" to "#FF0000", "143" to "#3FAB48",
        "145" to "#C11571", "146" to "#0079EF", "148" to "#3FAB48", "150" to "#008000", "152" to "#0000FF", "153" to "#FF0000",
        "154" to "#008000", "158" to "#FF0000", "159" to "#07A223", "160" to "#FF0000", "161" to "#FF0000", "163" to "#1D2B4F",
        "166" to "#C70201", "168" to "#FF0000", "180" to "#007DC5", "181" to "#FF0000", "184" to "#008000", "188" to "#0000FF",
        "194" to "#0079EF", "195" to "#1A237E"
    )

    private val dynamicLineColors = mutableMapOf<String, String>()

    /** Obtiene el color característico oficial para una línea de colectivos */
    fun getLineColor(line: String): String {
        val clean = cleanLineQuery(line)
        dynamicLineColors[clean]?.let { return it }
        DEFAULT_LINE_COLORS[clean]?.let { return it }
        // Fallback a un color armónico determinista basado en el identificador de la línea
        val palette = listOf("#0079EF", "#008000", "#FF0000", "#0000FF", "#007DC5", "#1A237E", "#3FAB48", "#C70201", "#FF9800", "#7E57C2")
        val idx = abs(clean.hashCode()) % palette.size
        return palette[idx]
    }

    /** Consulta posiciones GPS en tiempo real para una línea de colectivos determinada (ej: "152") */
    fun getVehiclePositions(http: OkHttpClient, linea: String): List<VehiclePosition> {
        val cleanLine = cleanLineQuery(linea)
        val text = getText(http, "/v2/countries/ar/colectivos/vehiclePositions?linea=$cleanLine")
            ?: getText(http, "/colectivos/vehiclePositions?linea=$cleanLine")
            ?: return emptyList()
        val defaultColor = getLineColor(cleanLine)
        return runCatching {
            val list = json.decodeFromString<List<VehiclePosition>>(text)
            list.map { v ->
                if (v.color.isNullOrBlank()) v.copy(color = defaultColor, linea = cleanLine) else v
            }
        }.getOrDefault(emptyList())
    }

    @Volatile
    private var lastAllBusesSnapshot: Pair<Long, List<VehiclePosition>>? = null

    /**
     * Consulta masiva y concurrente de TODOS los colectivos activos en tiempo real (Transporte YA).
     * Replicación exacta del "Mapa de colectivos" de la app oficial.
     */
    suspend fun getAllLiveBuses(http: OkHttpClient, forceRefresh: Boolean = false): List<VehiclePosition> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = lastAllBusesSnapshot
        if (!forceRefresh && cached != null && (now - cached.first) < 7000L && cached.second.isNotEmpty()) {
            return@withContext cached.second
        }

        val inv = getInventory(http)
        // Registrar colores dinámicos desde el inventario
        for (item in inv) {
            val l = cleanLineQuery(item.linea)
            if (!item.color.isNullOrBlank() && !dynamicLineColors.containsKey(l)) {
                dynamicLineColors[l] = item.color
            }
        }

        // Obtener líneas activas con unidades reportadas
        val activeLines = inv.filter { it.unidades > 0 && it.linea.length <= 10 }
            .map { cleanLineQuery(it.linea) }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?: DEFAULT_LINE_COLORS.keys.toList()

        // Agrupar en lotes de ~55 líneas para consultas concurrentes de alta velocidad
        val chunks = activeLines.chunked(55)
        val allResults = coroutineScope {
            chunks.map { chunk ->
                async {
                    val encoded = URLEncoder.encode(chunk.joinToString(","), "UTF-8")
                    val text = getText(http, "/v2/countries/ar/colectivos/vehiclePositions?linea=$encoded")
                    if (text != null && text.length > 5) {
                        runCatching {
                            json.decodeFromString<List<VehiclePosition>>(text)
                        }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }

        val enriched = allResults.map { v ->
            val l = v.displayLine
            val col = if (!v.color.isNullOrBlank()) v.color else getLineColor(l)
            if (v.color.isNullOrBlank()) v.copy(color = col) else v
        }.distinctBy { "${it.displayLine}_${it.id}_${it.interno}" }

        if (enriched.isNotEmpty()) {
            lastAllBusesSnapshot = Pair(now, enriched)
        }
        enriched.ifEmpty { cached?.second.orEmpty() }
    }

    @Serializable
    private data class ViewportPositionsResponse(
        val type: String? = null,
        val timestamp: Long = 0L,
        val data: Map<String, List<VehiclePosition>> = emptyMap()
    )

    /** Consulta rápida de colectivos en el viewport (API Transporte YA 32.0.755) */
    fun getLiveBusesInViewport(
        http: OkHttpClient,
        north: Double,
        south: Double,
        east: Double,
        west: Double,
        zoom: Double = 14.0
    ): List<VehiclePosition> {
        val text = getText(
            http,
            "/v2/countries/ar/colectivos/vehiclePositions/viewport?north=$north&south=$south&east=$east&west=$west&zoom=$zoom"
        ) ?: return emptyList()
        val parsed = runCatching { json.decodeFromString<ViewportPositionsResponse>(text) }.getOrNull()
            ?: return emptyList()
        return parsed.data.values.flatten().map { v ->
            val l = v.displayLine
            val col = if (!v.color.isNullOrBlank()) v.color else getLineColor(l)
            if (v.color.isNullOrBlank()) v.copy(color = col) else v
        }.distinctBy { "${it.displayLine}_${it.id}_${it.interno}" }
    }

    // --------------------------------------------------------------------------------------------
    // 2. RECORRIDOS Y POLILÍNEAS (TRAZADO DE LA RUTA EN EL MAPA)
    // --------------------------------------------------------------------------------------------

    @Serializable
    private data class RouteSegmentsResponse(
        val rutas: List<RutaItem> = emptyList()
    )

    @Serializable
    private data class RutaItem(
        val linea: String? = null,
        val ramales: List<RamalItem> = emptyList()
    )

    @Serializable
    private data class RamalItem(
        val ramal: String? = null,
        val routeShortName: String? = null,
        val routeDescription: String? = null,
        val area: String? = null,
        val segmentos: List<SegmentoItem> = emptyList()
    )

    @Serializable
    private data class SegmentoItem(
        val tipo: String? = null,
        val sentido: Int = 0,
        val from: String? = null,
        val to: String? = null,
        val via: String? = null,
        val puntos: List<List<Double>> = emptyList()
    )

    data class RouteSegment(
        val points: List<LatLng>,
        val sentido: Int = -1,
        val ramal: String? = null,
        val routeShortName: String? = null,
        val routeDescription: String? = null,
        val from: String? = null,
        val to: String? = null,
    )

    data class BusRamalOption(
        val key: String,
        val badge: String,
        val title: String,
        val sentido: Int?,
        val etaText: String?,
        val colorHex: String,
        val segments: List<RouteSegment>,
    )

    data class RoutePath(
        val segments: List<List<LatLng>> = emptyList(),
        val colorHex: String? = null,
        val richSegments: List<RouteSegment> = emptyList()
    )

    // Caché LRU acotado a 60 recorridos en memoria para evitar crecimiento ilimitado
    private val routeCache = object : LinkedHashMap<String, RoutePath>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RoutePath>?): Boolean {
            return size > 60
        }
    }

    /** Obtiene los segmentos de coordenadas [LatLng] del recorrido oficial de una línea */
    fun getRoutePath(http: OkHttpClient, linea: String): RoutePath {
        val clean = cleanLineQuery(linea)
        if (clean.isBlank()) return RoutePath()
        synchronized(routeCache) {
            routeCache[clean]?.let { return it }
        }
        val numericBase = clean.takeWhile { it.isDigit() }
        val candidates = if (numericBase.isNotBlank() && numericBase != clean) listOf(clean, numericBase) else listOf(clean)
        var found: RoutePath? = null
        for (cand in candidates) {
            val text = getText(http, "/v2/countries/ar/colectivos/rutas/por-lineas?lineas=$cand") ?: continue
            val parsed = runCatching {
                val resp = json.decodeFromString<RouteSegmentsResponse>(text)
                val allSegments = mutableListOf<List<LatLng>>()
                val allRichSegments = mutableListOf<RouteSegment>()
                for (r in resp.rutas) {
                    for (ram in r.ramales) {
                        for (seg in ram.segmentos) {
                            val pts = ArrayList<LatLng>(seg.puntos.size)
                            var lastP: LatLng? = null
                            for (p in seg.puntos) {
                                if (p.size >= 2) {
                                    val lat = p[0]
                                    val lng = p[1]
                                    // Filtrado de vértices colineales/idénticos consecutivos (< 1.5 metros)
                                    if (lastP == null || abs(lat - lastP.lat) > 1.5e-5 || abs(lng - lastP.lng) > 1.5e-5) {
                                        val pt = LatLng(lat, lng)
                                        pts.add(pt)
                                        lastP = pt
                                    }
                                }
                            }
                            if (pts.size >= 2) {
                                allSegments.add(pts)
                                allRichSegments.add(
                                    RouteSegment(
                                        points = pts,
                                        sentido = seg.sentido,
                                        ramal = ram.ramal?.trim()?.takeIf { it.isNotEmpty() },
                                        routeShortName = ram.routeShortName?.trim()?.takeIf { it.isNotEmpty() },
                                        routeDescription = ram.routeDescription?.trim()?.takeIf { it.isNotEmpty() },
                                        from = seg.from?.trim()?.takeIf { it.isNotEmpty() },
                                        to = seg.to?.trim()?.takeIf { it.isNotEmpty() },
                                    )
                                )
                            }
                        }
                    }
                }
                RoutePath(segments = allSegments, colorHex = getLineColor(clean), richSegments = allRichSegments)
            }.getOrNull()
            if (parsed != null && parsed.segments.isNotEmpty()) {
                found = parsed
                break
            }
        }
        val result = found ?: RoutePath()
        if (result.segments.isNotEmpty()) {
            synchronized(routeCache) {
                routeCache[clean] = result
            }
        }
        return result
    }

    /** Agrupa los ramales de una línea que pasan cerca de la parada (descartando ramales lejanos como S21 de La Plata). */
    fun buildRamalOptionsNearStop(
        routePath: RoutePath,
        cleanLine: String,
        stopLat: Double,
        stopLng: Double,
        targetSentido: Int?,
        vehicles: List<VehiclePosition>
    ): List<BusRamalOption> {
        if (routePath.richSegments.isEmpty()) return emptyList()
        val origin = LatLng(stopLat, stopLng)
        val colorHex = routePath.colorHex ?: getLineColor(cleanLine)

        val nearSegs = routePath.richSegments.filter { seg ->
            seg.points.any { pt -> origin.distanceTo(pt) <= 450.0 }
        }
        val pool = nearSegs.ifEmpty { routePath.richSegments }

        val grouped = LinkedHashMap<String, MutableList<RouteSegment>>()
        for (seg in pool) {
            val badge = seg.routeShortName?.takeIf { it.isNotBlank() }
                ?: seg.ramal?.takeIf { it.isNotBlank() && it.length <= 5 }?.let { "$cleanLine$it" }
                ?: cleanLine
            grouped.getOrPut(badge) { mutableListOf() }.add(seg)
        }

        val lineVehicles = vehicles.filter {
            cleanLineQuery(it.displayLine).equals(cleanLine, ignoreCase = true)
        }

        fun calcEta(cands: List<VehiclePosition>): Pair<Int, String>? {
            var bestMin: Int? = null
            for (v in cands) {
                val distM = origin.distanceTo(LatLng(v.latitude, v.longitude))
                if (distM > 8000.0) continue
                val speedKmh = if (v.speed in 8f..45f) v.speed.toDouble() else 18.0
                val eta = (distM / ((speedKmh * 1000.0) / 60.0)).toInt().coerceAtLeast(1)
                if (bestMin == null || eta < bestMin) bestMin = eta
            }
            return bestMin?.let { m ->
                val low = maxOf(1, m - 1)
                val high = m + 2
                m to "$low-$high minutos"
            }
        }

        val withSort = grouped.map { (badge, segs) ->
            val dirSegs = if (targetSentido != null) {
                segs.filter { it.sentido == targetSentido }.ifEmpty { segs }
            } else segs
            val firstSeg = dirSegs.first()
            val title = when {
                !firstSeg.from.isNullOrBlank() && !firstSeg.to.isNullOrBlank() ->
                    "${firstSeg.from} → ${firstSeg.to}"
                !firstSeg.routeDescription.isNullOrBlank() ->
                    firstSeg.routeDescription.replace(Regex("^Línea\\s+\\S+\\s*[:\\-]\\s*", RegexOption.IGNORE_CASE), "").trim()
                !firstSeg.ramal.isNullOrBlank() -> firstSeg.ramal
                else -> "Ramal principal"
            }
            val ramalToken = firstSeg.ramal?.lowercase(Locale.ROOT)
            val matchedVehicles = if (!ramalToken.isNullOrBlank()) {
                lineVehicles.filter { v ->
                    val rn = (v.ramalNombre ?: "").lowercase(Locale.ROOT)
                    rn.contains(ramalToken) || rn.contains(badge.lowercase(Locale.ROOT))
                }.ifEmpty { lineVehicles }
            } else lineVehicles
            val eta = calcEta(matchedVehicles)
            val opt = BusRamalOption(
                key = badge,
                badge = badge,
                title = title,
                sentido = targetSentido,
                etaText = eta?.second,
                colorHex = colorHex,
                segments = dirSegs,
            )
            (eta?.first ?: Int.MAX_VALUE) to opt
        }

        return withSort
            .sortedWith(compareBy<Pair<Int, BusRamalOption>> { it.first }.thenBy { it.second.badge })
            .map { it.second }
    }

    fun bearingDeg(a: LatLng, b: LatLng): Float {
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lng - a.lng)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    fun angleDiffDeg(a: Float, b: Float): Float {
        val diff = ((a - b + 540f) % 360f) - 180f
        return abs(diff)
    }

    /** Devuelve true si el reporte GPS del colectivo tiene más de [staleSec] segundos. */
    fun isVehicleStale(
        v: VehiclePosition,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        staleSec: Long = 180L
    ): Boolean {
        val age = vehicleAgeSec(v, nowEpochSec) ?: return false
        return age > staleSec
    }

    /** Edad del reporte GPS en segundos (soporta timestamps en segundos o milisegundos). */
    fun vehicleAgeSec(
        v: VehiclePosition,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): Long? {
        val raw = v.timestamp
        if (raw <= 0L) return null
        val tsSec = if (raw > 10_000_000_000L) raw / 1000L else raw
        return (nowEpochSec - tsSec).coerceAtLeast(0L)
    }

    /**
     * Devuelve true si el colectivo se está acercando a [stopLocation] según su rumbo actual.
     * Si el colectivo está detenido o no reporta rumbo válido, no se descarta.
     */
    fun isVehicleApproachingStop(
        v: VehiclePosition,
        stopLocation: LatLng,
        maxAngleDeg: Float = 100f
    ): Boolean {
        val b = v.bearing
        if (v.speed < 3f || b == 0f) return true
        val toStop = bearingDeg(LatLng(v.latitude, v.longitude), stopLocation)
        return angleDiffDeg(b, toStop) <= maxAngleDeg
    }

    /**
     * Determina el [sentido] (0 o 1) de una línea que pasa por la parada dada usando su [directionBearings]
     * y la proximidad geométrica a cada segmento de [routePath].
     */
    fun resolveStopSentidoForLine(
        routePath: RoutePath,
        stopLat: Double,
        stopLng: Double,
        stopBearings: Map<String, Float>,
        cleanLine: String
    ): Int? {
        val segs = routePath.richSegments.filter { it.sentido in 0..1 && it.points.size >= 2 }
        if (segs.isEmpty()) return null
        val stopLoc = LatLng(stopLat, stopLng)
        val targetBearing = stopBearings[cleanLine] ?: stopBearings.values.firstOrNull()

        var bestSentidoByAngle: Int? = null
        var bestAngleScore = Float.MAX_VALUE
        val minDistBySentido = mutableMapOf<Int, Double>()

        for (seg in segs) {
            var bestIdx = 0
            var minDist = Double.MAX_VALUE
            for (i in seg.points.indices) {
                val d = seg.points[i].distanceTo(stopLoc)
                if (d < minDist) {
                    minDist = d
                    bestIdx = i
                }
            }
            val prevMin = minDistBySentido[seg.sentido]
            if (prevMin == null || minDist < prevMin) {
                minDistBySentido[seg.sentido] = minDist
            }
            if (targetBearing != null && minDist <= 300.0) {
                val p1 = seg.points[(bestIdx - 1).coerceAtLeast(0)]
                val p2 = seg.points[(bestIdx + 1).coerceAtMost(seg.points.lastIndex)]
                if (p1 != p2) {
                    val segB = bearingDeg(p1, p2)
                    val delta = angleDiffDeg(segB, targetBearing)
                    // Preferimos el segmento con menor diferencia angular (desempatando por distancia)
                    val score = delta + (minDist.toFloat() * 0.1f)
                    if (delta <= 85f && score < bestAngleScore) {
                        bestAngleScore = score
                        bestSentidoByAngle = seg.sentido
                    }
                }
            }
        }
        if (bestSentidoByAngle != null) return bestSentidoByAngle

        val d0 = minDistBySentido[0]
        val d1 = minDistBySentido[1]
        if (d0 != null && d1 != null && abs(d0 - d1) >= 8.0) {
            return if (d0 < d1) 0 else 1
        }
        return null
    }

    /** Filtra vehículos en vivo según el sentido resuelto de la parada y/o el bearing de la parada */
    fun filterBusesByDirection(
        vehicles: List<VehiclePosition>,
        sentidoByLine: Map<String, Int>,
        stopBearings: Map<String, Float>,
        wantOpposite: Boolean
    ): List<VehiclePosition> {
        if (sentidoByLine.isEmpty() && stopBearings.isEmpty()) return vehicles
        val fallbackBearing = stopBearings.values.firstOrNull()
        return vehicles.filter { v ->
            val clean = cleanLineQuery(v.displayLine)
            val baseSentido = sentidoByLine[clean]
            val targetSentido = if (baseSentido != null) {
                if (wantOpposite) 1 - baseSentido else baseSentido
            } else null

            if (targetSentido != null && v.sentido in 0..1) {
                v.sentido == targetSentido
            } else {
                val baseBearing = stopBearings[clean] ?: fallbackBearing
                if (baseBearing != null && v.directionKnown) {
                    val effectiveBearing = if (wantOpposite) (baseBearing + 180f) % 360f else baseBearing
                    angleDiffDeg(v.bearing, effectiveBearing) <= 85f
                } else {
                    true
                }
            }
        }
    }

    /**
     * Calcula la traza del colectivo esperado: desde la posición actual del vehículo [vehicleLoc]
     * hasta la parada [stopLoc], siguiendo la polilínea oficial del recorrido [segments]
     * o la trayectoria reciente del vehículo [history].
     */
    fun computeTraceToStop(
        vehicleLoc: LatLng,
        stopLoc: LatLng,
        segments: List<List<LatLng>>,
        history: List<LatLng>? = null
    ): List<LatLng> {
        if (segments.isEmpty()) {
            return if (!history.isNullOrEmpty()) {
                (history.takeLast(8) + listOf(vehicleLoc, stopLoc)).distinct()
            } else {
                listOf(vehicleLoc, stopLoc)
            }
        }

        var bestSegment: List<LatLng>? = null
        var bestIdxVeh = -1
        var bestIdxStop = -1
        var bestScore = Double.MAX_VALUE

        for (seg in segments) {
            if (seg.size < 2) continue
            var minDVeh = Double.MAX_VALUE
            var idxV = -1
            var minDStop = Double.MAX_VALUE
            var idxS = -1

            for (i in seg.indices) {
                val pt = seg[i]
                val dV = vehicleLoc.distanceTo(pt)
                if (dV < minDVeh) {
                    minDVeh = dV
                    idxV = i
                }
                val dS = stopLoc.distanceTo(pt)
                if (dS < minDStop) {
                    minDStop = dS
                    idxS = i
                }
            }

            // Ambos puntos deben estar razonablemente cerca del trazado (ej: < 1500m)
            if (minDVeh < 1500.0 && minDStop < 1500.0) {
                val score = minDVeh + minDStop
                if (score < bestScore) {
                    bestScore = score
                    bestSegment = seg
                    bestIdxVeh = idxV
                    bestIdxStop = idxS
                }
            }
        }

        if (bestSegment != null && bestIdxVeh != -1 && bestIdxStop != -1) {
            val tracePts = mutableListOf<LatLng>()
            tracePts.add(vehicleLoc)
            if (bestIdxVeh <= bestIdxStop) {
                for (i in bestIdxVeh..bestIdxStop) {
                    tracePts.add(bestSegment[i])
                }
            } else {
                for (i in bestIdxVeh downTo bestIdxStop) {
                    tracePts.add(bestSegment[i])
                }
            }
            tracePts.add(stopLoc)
            return tracePts.distinct()
        }

        // Si no coincide con un segmento completo, unir histórico reciente con la parada
        if (!history.isNullOrEmpty()) {
            return (history.takeLast(6) + listOf(vehicleLoc, stopLoc)).distinct()
        }
        return listOf(vehicleLoc, stopLoc)
    }

    /** Encuentra el vehículo en vivo que se aproxima a la parada */
    fun findApproachingVehicle(
        vehicles: List<VehiclePosition>,
        stopLoc: LatLng,
        targetVehicleId: String? = null
    ): VehiclePosition? {
        if (vehicles.isEmpty()) return null
        if (!targetVehicleId.isNullOrBlank()) {
            val exact = vehicles.firstOrNull { it.id == targetVehicleId || it.label == targetVehicleId }
            if (exact != null) return exact
        }
        return vehicles.filter { !it.fueraServicio }
            .minByOrNull { LatLng(it.latitude, it.longitude).distanceTo(stopLoc) }
    }

    // --------------------------------------------------------------------------------------------
    // 3. PARADAS Y PRÓXIMOS ARRIBOS (FRECUENCIAS EN TIEMPO REAL)
    // --------------------------------------------------------------------------------------------

    @Serializable
    data class Parada(
        val id: String,
        val nombre: String,
        val latitud: Double,
        val longitud: Double,
        val lineas: List<String> = emptyList(),
        val direcciones: List<ParadaDireccion> = emptyList()
    ) {
        fun resolvedLines(): List<String> {
            val fromDir = direcciones.mapNotNull { it.linea.trim().takeIf { l -> l.isNotEmpty() } }.distinct()
            if (fromDir.isNotEmpty()) return fromDir
            return lineas.filter { it.isNotBlank() }
        }
    }

    @Serializable
    data class ParadaDireccion(
        val linea: String,
        val routeId: String? = null,
        val bearing: Int? = null
    )

    @Volatile
    private var cachedStops: List<Parada>? = null
    private val stopsLock = Any()
    @Volatile
    private var preloadingJob: kotlinx.coroutines.Job? = null

    // Índice espacial (Spatial Hash Grid) de ~2.2 km por celda para búsquedas O(1) en viewport
    private const val STOPS_GRID_CELL_DEG = 0.02
    @Volatile
    private var stopsSpatialGrid: Map<Long, List<Parada>>? = null

    private fun gridCellKey(lat: Double, lng: Double): Long {
        val r = kotlin.math.floor(lat / STOPS_GRID_CELL_DEG).toInt()
        val c = kotlin.math.floor(lng / STOPS_GRID_CELL_DEG).toInt()
        return (r.toLong() shl 32) or (c.toLong() and 0xFFFFFFFFL)
    }

    private fun buildSpatialGrid(stops: List<Parada>): Map<Long, List<Parada>> {
        val map = HashMap<Long, MutableList<Parada>>(stops.size / 4)
        for (st in stops) {
            val k = gridCellKey(st.latitud, st.longitud)
            map.getOrPut(k) { ArrayList(8) }.add(st)
        }
        return map
    }

    @Serializable
    private data class ParadasHashResponse(
        val hash: String? = null
    )

    @Volatile
    private var hashCheckedThisSession = false

    /** Inicia la precarga asíncrona de paradas y verifica si hay una versión más nueva vía /paradas/hash */
    fun preloadStopsAsync(http: OkHttpClient) {
        if (preloadingJob?.isActive == true) return
        hashCheckedThisSession = true
        preloadingJob = CoroutineScope(Dispatchers.IO).launch {
            if (cachedStops == null) {
                ensureStopsLoaded(http)
            }
            val hashFile = cacheDir?.let { File(it, "ty_paradas_v3.hash") }
            val remoteHashText = getText(http, "/v2/countries/ar/colectivos/paradas/hash") ?: return@launch
            val remoteHash = runCatching { json.decodeFromString<ParadasHashResponse>(remoteHashText).hash }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return@launch
            val localHash = runCatching { hashFile?.takeIf { it.exists() }?.readText(StandardCharsets.UTF_8)?.trim() }.getOrNull()
            if (localHash != remoteHash) {
                val raw = getRaw(http, "/v2/countries/ar/colectivos/paradas") ?: return@launch
                if (raw.isNotEmpty()) {
                    val text = String(raw, StandardCharsets.UTF_8)
                    val parsed = runCatching { json.decodeFromString<List<Parada>>(text) }.getOrNull()
                    if (!parsed.isNullOrEmpty()) {
                        synchronized(stopsLock) {
                            cachedStops = parsed
                            stopsSpatialGrid = buildSpatialGrid(parsed)
                            runCatching { cacheDir?.let { File(it, "ty_paradas_v3.json").writeBytes(raw) } }
                            runCatching { hashFile?.writeText(remoteHash, StandardCharsets.UTF_8) }
                        }
                    }
                }
            }
        }
    }

    /** Carga el catálogo completo de paradas de Argentina en memoria con caché en disco */
    fun ensureStopsLoaded(http: OkHttpClient): List<Parada> {
        cachedStops?.let { return it }
        synchronized(stopsLock) {
            cachedStops?.let { return it }
            val cacheFile = cacheDir?.let { File(it, "ty_paradas_v3.json") }
            if (cacheFile != null && cacheFile.exists() && cacheFile.length() > 50_000) {
                val parsed = runCatching {
                    val content = cacheFile.readText(StandardCharsets.UTF_8)
                    json.decodeFromString<List<Parada>>(content)
                }.getOrNull()
                if (!parsed.isNullOrEmpty()) {
                    cachedStops = parsed
                    stopsSpatialGrid = buildSpatialGrid(parsed)
                    if (!hashCheckedThisSession) {
                        preloadStopsAsync(http)
                    }
                    return parsed
                }
            }
            // Descargar catálogo de paradas oficial de Transporte YA
            val raw = getRaw(http, "/v2/countries/ar/colectivos/paradas")
            if (raw != null && raw.isNotEmpty()) {
                val text = String(raw, StandardCharsets.UTF_8)
                val parsed = runCatching { json.decodeFromString<List<Parada>>(text) }.getOrNull()
                if (!parsed.isNullOrEmpty()) {
                    cachedStops = parsed
                    stopsSpatialGrid = buildSpatialGrid(parsed)
                    runCatching { cacheFile?.writeBytes(raw) }
                    return parsed
                }
            }
            return cachedStops.orEmpty()
        }
    }

    /** Retorna las paradas geolocalizadas dentro del viewport / bounding box dado de forma ultra-optimizada */
    fun getStopsInBox(http: OkHttpClient, south: Double, west: Double, north: Double, east: Double): List<Parada> {
        val stops = cachedStops ?: ensureStopsLoaded(http)
        if (stops.isEmpty()) return emptyList()
        val grid = stopsSpatialGrid ?: return stops.filter { it.latitud in south..north && it.longitud in west..east }

        val rMin = kotlin.math.floor(south / STOPS_GRID_CELL_DEG).toInt()
        val rMax = kotlin.math.floor(north / STOPS_GRID_CELL_DEG).toInt()
        val cMin = kotlin.math.floor(west / STOPS_GRID_CELL_DEG).toInt()
        val cMax = kotlin.math.floor(east / STOPS_GRID_CELL_DEG).toInt()

        val results = ArrayList<Parada>()
        for (r in rMin..rMax) {
            for (c in cMin..cMax) {
                val key = (r.toLong() shl 32) or (c.toLong() and 0xFFFFFFFFL)
                val cell = grid[key] ?: continue
                for (st in cell) {
                    if (st.latitud in south..north && st.longitud in west..east) {
                        results.add(st)
                    }
                }
            }
        }
        return results
    }

    /** Encuentra la parada más cercana dentro del radio [radiusM] (default 300 m) usando el índice espacial */
    fun findNearestStop(http: OkHttpClient, lat: Double, lng: Double, radiusM: Double = 300.0): Parada? {
        val stops = ensureStopsLoaded(http)
        if (stops.isEmpty()) return null
        val dLat = radiusM / 111_320.0
        val dLng = radiusM / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(1e-6))
        val south = lat - dLat
        val north = lat + dLat
        val west = lng - dLng
        val east = lng + dLng

        val candidates = getStopsInBox(http, south, west, north, east)
        if (candidates.isEmpty()) return null
        val origin = LatLng(lat, lng)
        return candidates.minByOrNull {
            origin.distanceTo(LatLng(it.latitud, it.longitud))
        }?.takeIf {
            origin.distanceTo(LatLng(it.latitud, it.longitud)) <= radiusM
        }
    }

    @Serializable
    data class StopArrivalsResponse(
        val stopId: String,
        val stopName: String? = null,
        val arrivals: List<ArrivalItem> = emptyList(),
        val generatedAt: Long = 0L
    )

    @Serializable
    data class ArrivalItem(
        val linea: String,
        val ramal: String? = null,
        val destino: String? = null,
        val tripId: String? = null,
        val vehicleId: String? = null,
        val arrivalTimestamp: Long = 0L,
        val status: String? = null,
        val predictionType: String? = null,
        val color: String? = null
    )

    /** Obtiene los próximos arribos para una parada específica (API Transporte YA 32.0.755) */
    fun getStopArrivals(http: OkHttpClient, stopId: String): StopArrivalsResponse? {
        val text = getText(http, "/v2/countries/ar/colectivos/parada/$stopId")
            ?: getText(http, "/colectivos/parada/$stopId")
            ?: return null
        return runCatching { json.decodeFromString<StopArrivalsResponse>(text) }.getOrNull()
    }

    /** Convierte la respuesta de arribos de Transporte YA al formato estándar StopDepartures de Vela */
    fun getStopDepartures(
        http: OkHttpClient,
        stopId: String,
        stopName: String? = null,
        siblingIds: List<String> = emptyList()
    ): StopDepartures? {
        val allIds = (listOf(stopId) + siblingIds.take(2)).distinct()
        val allArrivals = mutableListOf<ArrivalItem>()
        var foundStationName: String? = null

        for (id in allIds) {
            val raw = getStopArrivals(http, id) ?: continue
            if (foundStationName == null && !raw.stopName.isNullOrBlank()) {
                foundStationName = raw.stopName
            }
            allArrivals.addAll(raw.arrivals)
        }
        if (allArrivals.isEmpty()) return null

        val df = SimpleDateFormat("h:mm a", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("America/Argentina/Buenos_Aires")
        }

        // Agrupar arribos por (línea, destino)
        val grouped = allArrivals.distinctBy { it.tripId ?: "${it.linea}_${it.arrivalTimestamp}" }
            .groupBy { "${it.linea}_${it.destino ?: ""}" }
        val lines = grouped.map { (_, arrivals) ->
            val first = arrivals.first()
            val upcomings = arrivals.sortedBy { it.arrivalTimestamp }.map { arr ->
                val clock = if (arr.arrivalTimestamp > 0) df.format(Date(arr.arrivalTimestamp * 1000L)) else ""
                val isRealtime = arr.predictionType?.contains("prediction", ignoreCase = true) == true ||
                                 arr.status?.contains("estimado", ignoreCase = true) == true
                StopDeparture(
                    clockText = clock,
                    epochSec = arr.arrivalTimestamp,
                    realtime = isRealtime,
                    tripId = arr.tripId
                )
            }

            // Calcular headway / frecuencia aproximada si hay más de 1 arribo
            val headwayText = if (upcomings.size >= 2) {
                val diffSec = ((upcomings[1].epochSec ?: 0L) - (upcomings[0].epochSec ?: 0L))
                val diffMin = diffSec / 60
                if (diffMin in 1..90) "$diffMin min" else null
            } else null

            StopDepartureLine(
                label = first.linea,
                mode = TransitMode.BUS,
                headsign = first.destino?.removePrefix("a ") ?: first.ramal,
                colorHex = first.color ?: getLineColor(first.linea),
                headwayText = headwayText,
                upcoming = upcomings
            )
        }.sortedBy { it.upcoming.firstOrNull()?.epochSec ?: Long.MAX_VALUE }

        return StopDepartures(
            stationName = foundStationName ?: stopName,
            lines = lines
        )
    }

    // --------------------------------------------------------------------------------------------
    // 4. INVENTARIO Y AUTOCOMPLETADO DE LÍNEAS
    // --------------------------------------------------------------------------------------------

    @Serializable
    data class InventoryLine(
        val linea: String,
        val ramal: String? = null,
        val descripcion: String? = null,
        val unidades: Int = 0,
        val color: String? = null
    )

    @Volatile
    private var cachedInventory: List<InventoryLine>? = null
    private val invLock = Any()

    /** Listado de todas las líneas de colectivos disponibles en el sistema */
    fun getInventory(http: OkHttpClient): List<InventoryLine> {
        cachedInventory?.let { return it }
        synchronized(invLock) {
            cachedInventory?.let { return it }
            val text = getText(http, "/v2/countries/ar/colectivos/inventario")
                ?: getText(http, "/colectivos/inventario")
                ?: return emptyList()
            val parsed = runCatching { json.decodeFromString<List<InventoryLine>>(text) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) cachedInventory = parsed
            return parsed
        }
    }

    /** Busca líneas de colectivos que coincidan con la consulta ingresada */
    fun searchLines(http: OkHttpClient, query: String): List<String> {
        val q = query.trim().lowercase(Locale.ROOT)
        val digits = Regex("(\\d{1,4}[a-z]?)", RegexOption.IGNORE_CASE).find(q)?.value?.uppercase(Locale.ROOT)
        val inv = getInventory(http)
        if (inv.isEmpty() && digits != null) return listOf(digits)
        val matched = inv.map { it.linea }.distinct().filter { line ->
            line.equals(digits, ignoreCase = true) || line.lowercase(Locale.ROOT).startsWith(q) || (digits != null && line.startsWith(digits))
        }.take(5)
        return if (matched.isEmpty() && digits != null) listOf(digits) else matched
    }

    /** Limpia una consulta para extraer el número o identificador canónico de línea */
    fun cleanLineQuery(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.ROOT)
        val match = Regex("(?:colectivo|linea|línea|bondi|bus)?\\s*([0-9]{1,4}[a-z]?)", RegexOption.IGNORE_CASE).find(trimmed)
        return match?.groupValues?.get(1)?.uppercase(Locale.ROOT) ?: raw.trim().uppercase(Locale.ROOT)
    }

    // --------------------------------------------------------------------------------------------
    // 5. TRENES Y SUBTES
    // --------------------------------------------------------------------------------------------

    @Serializable
    data class TrenGerencia(
        val id: Int,
        val nombre: String,
        val estado: TrenEstado? = null
    )

    @Serializable
    data class TrenEstado(
        val id: Int = 0,
        val mensaje: String? = null
    )

    @Serializable
    data class TrenRamal(
        val id: Int,
        val id_gerencia: Int,
        val nombre: String
    )

    @Serializable
    private data class SubteApiResponse(
        val lineas: List<SubteLineaItem> = emptyList()
    )

    @Serializable
    private data class SubteLineaItem(
        val lineaLabel: String? = null,
        val lineaIndex: Int = 0,
        val estaciones: List<SubteEstacionItem> = emptyList()
    )

    @Serializable
    private data class SubteEstacionItem(
        val id: Long = 0L,
        val nombre: String = "",
        val latitud: Double = 0.0,
        val longitud: Double = 0.0,
        val lineaLabel: String? = null,
        val lineaIndex: Int = 0
    )

    @Volatile
    private var cachedSubtes: List<app.vela.core.data.transit.Transitous.MapStop>? = null
    private val subtesLock = Any()

    private val MAJOR_HUBS = setOf(
        "retiro", "constitucion", "constitución", "once", "plaza miserere",
        "federico lacroze", "lacroze", "carlos pellegrini", "9 de julio",
        "diagonal norte", "obelisco", "catedral", "plaza de mayo", "bolivar",
        "bolívar", "peru", "perú", "palermo", "congreso de tucuman",
        "congreso de tucumán", "liniers", "lanus", "lanús", "temperley",
        "quilmes", "san isidro", "tigre", "moron", "morón", "merlo", "moreno"
    )

    fun isMajorHub(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT).trim()
        return MAJOR_HUBS.any { hub -> lower.contains(hub) }
    }

    fun getSubteColor(linea: String): String {
        val clean = linea.uppercase(Locale.ROOT)
        return when {
            clean.contains("LÍNEA A") || clean.endsWith(" A") || clean == "A" -> "#00A8E1"
            clean.contains("LÍNEA B") || clean.endsWith(" B") || clean == "B" -> "#E31B23"
            clean.contains("LÍNEA C") || clean.endsWith(" C") || clean == "C" -> "#004F9F"
            clean.contains("LÍNEA D") || clean.endsWith(" D") || clean == "D" -> "#007F3D"
            clean.contains("LÍNEA E") || clean.endsWith(" E") || clean == "E" -> "#7A2A82"
            clean.contains("LÍNEA H") || clean.endsWith(" H") || clean == "H" -> "#F8C300"
            clean.contains("PREMETRO") -> "#ED6B00"
            else -> "#00A8E1"
        }
    }

    fun getSubteLetter(linea: String): String {
        val clean = linea.uppercase(Locale.ROOT)
        return when {
            clean.contains("A") -> "A"
            clean.contains("B") -> "B"
            clean.contains("C") && !clean.contains("PREMETROC") -> "C"
            clean.contains("D") -> "D"
            clean.contains("E") -> "E"
            clean.contains("H") -> "H"
            clean.contains("PREMETRO") -> "P"
            else -> "S"
        }
    }

    fun getSubteStops(http: OkHttpClient): List<app.vela.core.data.transit.Transitous.MapStop> {
        cachedSubtes?.let { return it }
        synchronized(subtesLock) {
            cachedSubtes?.let { return it }
            val text = getText(http, "/subte/estaciones")
            if (!text.isNullOrBlank()) {
                val resp = runCatching { json.decodeFromString<SubteApiResponse>(text) }.getOrNull()
                if (resp != null && resp.lineas.isNotEmpty()) {
                    val list = mutableListOf<app.vela.core.data.transit.Transitous.MapStop>()
                    for (line in resp.lineas) {
                        val lineLabel = line.lineaLabel ?: "Subte"
                        val color = getSubteColor(lineLabel)
                        val letter = getSubteLetter(lineLabel)
                        for (st in line.estaciones) {
                            list.add(
                                app.vela.core.data.transit.Transitous.MapStop(
                                    name = st.nombre,
                                    stopId = "subte:${st.id}",
                                    lat = st.latitud,
                                    lon = st.longitud,
                                    modes = listOf("SUBWAY"),
                                    isSubte = true,
                                    isTren = false,
                                    isMajorHub = isMajorHub(st.nombre),
                                    lineName = lineLabel,
                                    lineColorHex = color,
                                    lineas = listOf(letter)
                                )
                            )
                        }
                    }
                    if (list.isNotEmpty()) {
                        cachedSubtes = list
                        return list
                    }
                }
            }
            return emptyList()
        }
    }

    @Serializable
    private data class TrenRamalDto(
        val id: Int = 0,
        val id_gerencia: Int = 0,
        val nombre: String = ""
    )

    @Serializable
    private data class TrenEstacionDto(
        val id_estacion: JsonPrimitive? = null,
        val nombre: String = "",
        val latitud: JsonPrimitive? = null,
        val longitud: JsonPrimitive? = null
    )

    @Serializable
    private data class SofseCachedStation(
        val id: String,
        val name: String,
        val lat: Double,
        val lon: Double,
        val lineShort: String,
        val lineFull: String,
        val colorHex: String,
        val isMajorHub: Boolean
    )

    @Serializable
    private data class TrenArribosResponse(
        val timestamp: Long = 0L,
        val total: Int = 0,
        val results: List<TrenArriboItem> = emptyList()
    )

    @Serializable
    private data class TrenArriboItem(
        val arribo: TrenArriboInfo? = null,
        val servicio: TrenServicioInfo? = null
    )

    @Serializable
    private data class TrenArriboInfo(
        val segundos: Int? = null,
        val llegada: TrenTiempo? = null,
        val salida: TrenTiempo? = null,
        val anden: TrenAnden? = null,
        val equipo: JsonElement? = null,
        val programada: Boolean = true
    )

    @Serializable
    private data class TrenTiempo(
        val estimada: String? = null,
        val programada: String? = null
    )

    @Serializable
    private data class TrenAnden(
        val nombre: String? = null
    )

    @Serializable
    private data class TrenServicioInfo(
        val numero: JsonPrimitive? = null,
        val ramal: TrenServicioRamal? = null,
        val hasta: TrenServicioEndpoint? = null,
        val desde: TrenServicioEndpoint? = null,
        val sentido: Int? = null,
        val cancelacion: JsonElement? = null
    )

    @Serializable
    private data class TrenServicioRamal(
        val id: Int? = null,
        val nombre: String? = null
    )

    @Serializable
    private data class TrenServicioEndpoint(
        val estacion: TrenEstacionRef? = null
    )

    @Serializable
    private data class TrenEstacionRef(
        val nombre: String? = null
    )

    private fun gerenciaMeta(idGerencia: Int): Triple<String, String, String>? = when (idGerencia) {
        5 -> Triple("Mitre", "Línea Mitre", "#0072BC")
        1 -> Triple("Sarmiento", "Línea Sarmiento", "#00A651")
        11 -> Triple("Roca", "Línea Roca", "#009EE0")
        31 -> Triple("San Martín", "Línea San Martín", "#F7941D")
        21 -> Triple("Belgrano Sur", "Línea Belgrano Sur", "#E53935")
        41 -> Triple("Tren de la Costa", "Tren de la Costa", "#00897B")
        61 -> Triple("Belgrano Norte", "Línea Belgrano Norte", "#9E1F63")
        71 -> Triple("Urquiza", "Línea Urquiza", "#7B1FA2")
        else -> null
    }

    private val trainArrivalsCache = ConcurrentHashMap<String, Pair<Long, StopDepartures?>>()
    private const val TRAIN_ARRIVALS_TTL_MS = 60_000L
    private val CORE_AMBA_RAMAL_IDS = setOf(1, 5, 7, 9, 11, 13, 15, 17, 19, 21, 25, 41, 65)

    @Volatile
    private var cachedTrainHttp: Pair<OkHttpClient, OkHttpClient>? = null

    private fun trainHttp(base: OkHttpClient): OkHttpClient {
        cachedTrainHttp?.let { (orig, derived) -> if (orig === base) return derived }
        val derived = base.newBuilder()
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
        cachedTrainHttp = Pair(base, derived)
        return derived
    }

    @Volatile
    private var cachedSofseStations: List<app.vela.core.data.transit.Transitous.MapStop>? = null
    private val sofseLock = Any()
    private const val SOFSE_CACHE_TTL_MS = 24L * 60L * 60L * 1000L

    private fun toMapStop(c: SofseCachedStation): app.vela.core.data.transit.Transitous.MapStop =
        app.vela.core.data.transit.Transitous.MapStop(
            name = c.name,
            stopId = "sofse:${c.id}",
            parentId = null,
            lat = c.lat,
            lon = c.lon,
            modes = listOf("RAIL"),
            isTren = true,
            isMajorHub = c.isMajorHub,
            lineName = c.lineFull,
            lineColorHex = c.colorHex,
            lineas = listOf(c.lineShort)
        )

    private fun ensureSofseTrainStations(http: OkHttpClient): List<app.vela.core.data.transit.Transitous.MapStop> {
        cachedSofseStations?.let { return it }
        synchronized(sofseLock) {
            cachedSofseStations?.let { return it }

            val cacheFile = cacheDir?.let { File(it, "sofse_tren_stations.json") }
            if (cacheFile != null && cacheFile.exists()) {
                val age = System.currentTimeMillis() - cacheFile.lastModified()
                if (age in 0..SOFSE_CACHE_TTL_MS) {
                    val disk = runCatching {
                        json.decodeFromString<List<SofseCachedStation>>(cacheFile.readText(StandardCharsets.UTF_8))
                    }.getOrNull()
                    if (!disk.isNullOrEmpty()) {
                        val mapped = disk.map(::toMapStop)
                        cachedSofseStations = mapped
                        return mapped
                    }
                }
            }

            val slowHttp = trainHttp(http)
            val ramalesText = getText(slowHttp, "/trenes/ramales") ?: return emptyList()
            val ramales = runCatching { json.decodeFromString<List<TrenRamalDto>>(ramalesText) }.getOrNull().orEmpty()
            val ambaGerencias = setOf(1, 5, 11, 21, 31, 41, 61, 71)
            val targetRamales = ramales.filter { it.id in CORE_AMBA_RAMAL_IDS && it.id_gerencia in ambaGerencias }
            if (targetRamales.isEmpty()) return emptyList()

            val byId = LinkedHashMap<String, SofseCachedStation>()
            val pool = Executors.newFixedThreadPool(6)
            try {
                val tasks = targetRamales.map { ram ->
                    Callable {
                        val meta = gerenciaMeta(ram.id_gerencia) ?: return@Callable emptyList<SofseCachedStation>()
                        val estText = getText(slowHttp, "/trenes/estaciones?idRamal=${ram.id}") ?: return@Callable emptyList<SofseCachedStation>()
                        val ests = runCatching { json.decodeFromString<List<TrenEstacionDto>>(estText) }.getOrNull().orEmpty()
                        ests.mapNotNull { est ->
                            val id = est.id_estacion?.content?.trim().orEmpty()
                            val name = est.nombre.trim()
                            val lat = est.latitud?.content?.trim()?.toDoubleOrNull()
                            val lon = est.longitud?.content?.trim()?.toDoubleOrNull()
                            if (id.isEmpty() || name.isEmpty() || lat == null || lon == null) null
                            else if (lat == 0.0 && lon == 0.0 || !isInCoverage(lat, lon)) null
                            else SofseCachedStation(
                                id = id,
                                name = name,
                                lat = lat,
                                lon = lon,
                                lineShort = meta.first,
                                lineFull = meta.second,
                                colorHex = meta.third,
                                isMajorHub = isMajorHub(name)
                            )
                        }
                    }
                }
                for (fut in pool.invokeAll(tasks)) {
                    for (st in runCatching { fut.get() }.getOrDefault(emptyList())) {
                        byId.putIfAbsent(st.id, st)
                    }
                }
            } finally {
                pool.shutdownNow()
            }

            if (byId.isNotEmpty()) {
                val list = byId.values.toList()
                runCatching { cacheFile?.writeText(json.encodeToString(list), StandardCharsets.UTF_8) }
                val mapped = list.map(::toMapStop)
                cachedSofseStations = mapped
                cachedAllTrenStops = null
                return mapped
            }
            return emptyList()
        }
    }

    private fun parseIsoEpochSec(iso: String?): Long? {
        val raw = iso?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(raw)?.time?.div(1000L)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    /** Obtiene próximos arribos de la estación de tren más cercana (para taps desde el mapa base). */
    fun getTrainStationDeparturesNear(
        http: OkHttpClient,
        lat: Double,
        lng: Double,
        radiusM: Double = 220.0
    ): StopDepartures? {
        val sofseStops = ensureSofseTrainStations(http)
        if (sofseStops.isEmpty()) return null
        val origin = LatLng(lat, lng)
        val nearest = sofseStops.minByOrNull { origin.distanceTo(LatLng(it.lat, it.lon)) }
            ?.takeIf { origin.distanceTo(LatLng(it.lat, it.lon)) <= radiusM }
            ?: return null
        return getTrainStationDepartures(http, nearest)
    }

    /** Obtiene próximos arribos de trenes (Trenes Argentinos / SOFSE vía Transporte YA) */
    fun getTrainStationDepartures(
        http: OkHttpClient,
        stop: app.vela.core.data.transit.Transitous.MapStop
    ): StopDepartures? {
        val sofseId = if (stop.stopId.startsWith("sofse:")) {
            stop.stopId.removePrefix("sofse:").trim()
        } else {
            val sofseStops = ensureSofseTrainStations(http)
            if (sofseStops.isEmpty()) return null
            val stopLineKey = normalizeTrainLineKey(stop.lineas.firstOrNull() ?: stop.lineName)
            val stopNameKey = normalizeStationName(stop.name)
            val origin = LatLng(stop.lat, stop.lon)
            val sameLine = sofseStops.filter { cand ->
                stopLineKey.isNotEmpty() && normalizeTrainLineKey(cand.lineas.firstOrNull() ?: cand.lineName) == stopLineKey
            }.minByOrNull { origin.distanceTo(LatLng(it.lat, it.lon)) }
                ?.takeIf { cand ->
                    val d = origin.distanceTo(LatLng(cand.lat, cand.lon))
                    d <= 450.0 || (stopNameKey.isNotEmpty() && normalizeStationName(cand.name) == stopNameKey && d <= 900.0)
                }
            val nearestAny = sofseStops.minByOrNull { origin.distanceTo(LatLng(it.lat, it.lon)) }
                ?.takeIf { origin.distanceTo(LatLng(it.lat, it.lon)) <= 200.0 }
            (sameLine ?: nearestAny)?.stopId?.removePrefix("sofse:")?.trim()
        } ?: return null

        if (sofseId.isBlank()) return null
        val nowMs = System.currentTimeMillis()
        trainArrivalsCache[sofseId]?.let { (ts, cached) ->
            if (nowMs - ts < TRAIN_ARRIVALS_TTL_MS) return cached
        }
        val text = getText(trainHttp(http), "/trenes/estacion/$sofseId") ?: return null
        val resp = runCatching { json.decodeFromString<TrenArribosResponse>(text) }.getOrNull() ?: return null
        if (resp.results.isEmpty()) {
            trainArrivalsCache[sofseId] = Pair(nowMs, null)
            return null
        }

        val nowSec = if (resp.timestamp > 0L) resp.timestamp else System.currentTimeMillis() / 1000L
        val df = SimpleDateFormat("h:mm a", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("America/Argentina/Buenos_Aires")
        }
        val shortLineFallback = stop.lineas.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: stop.lineName?.removePrefix("Línea ")?.trim()
            ?: "Tren"
        val colorHex = stop.lineColorHex ?: "#0072BC"

        val grouped = LinkedHashMap<Pair<String, String>, MutableList<Pair<TrenArriboItem, Long>>>()
        for (item in resp.results) {
            val arr = item.arribo ?: continue
            val srv = item.servicio
            val cancelado = srv?.cancelacion != null && srv.cancelacion.toString() != "null"
            if (cancelado) continue
            val iso = arr.llegada?.estimada
                ?: arr.llegada?.programada
                ?: arr.salida?.estimada
                ?: arr.salida?.programada
            val epochSec = parseIsoEpochSec(iso)
                ?: arr.segundos?.let { nowSec + it.toLong() }
                ?: continue
            if (epochSec < nowSec - 60L) continue
            val ramalName = srv?.ramal?.nombre?.trim().orEmpty()
            val destName = srv?.hasta?.estacion?.nombre?.trim().orEmpty()
            val headsign = when {
                destName.isNotEmpty() -> "a $destName"
                ramalName.isNotEmpty() -> ramalName
                else -> shortLineFallback
            }
            val key = Pair(ramalName.ifEmpty { shortLineFallback }, headsign)
            grouped.getOrPut(key) { mutableListOf() }.add(Pair(item, epochSec))
        }
        if (grouped.isEmpty()) return null

        val lines = grouped.map { (key, entries) ->
            val sorted = entries.sortedBy { it.second }
            val upcomings = sorted.map { (item, epochSec) ->
                val arr = item.arribo
                val isRealtime = arr?.llegada?.estimada != null ||
                    arr?.salida?.estimada != null ||
                    (arr?.equipo != null && arr.equipo.toString() != "null")
                StopDeparture(
                    clockText = df.format(Date(epochSec * 1000L)),
                    epochSec = epochSec,
                    realtime = isRealtime,
                    tripId = item.servicio?.numero?.content
                )
            }
            val headwayText = if (upcomings.size >= 2) {
                val diffMin = ((upcomings[1].epochSec ?: 0L) - (upcomings[0].epochSec ?: 0L)) / 60L
                if (diffMin in 1L..90L) "$diffMin min" else null
            } else null
            val firstAnden = sorted.firstOrNull()?.first?.arribo?.anden?.nombre?.trim()?.takeIf { it.isNotEmpty() }
            val displayHeadsign = if (firstAnden != null) "${key.second} · Andén $firstAnden" else key.second

            StopDepartureLine(
                label = shortLineFallback,
                mode = TransitMode.TRAIN,
                headsign = displayHeadsign,
                colorHex = colorHex,
                headwayText = headwayText,
                upcoming = upcomings
            )
        }.sortedBy { it.upcoming.firstOrNull()?.epochSec ?: Long.MAX_VALUE }

        val board = StopDepartures(stationName = stop.name, lines = lines)
        trainArrivalsCache[sofseId] = Pair(nowMs, board)
        return board
    }

    @Serializable
    private data class SubteArrivalEntry(
        val ar: Long = 0L,
        val pg: Int = 0
    )

    @Serializable
    private data class SubteStationArrivalsResponse(
        val De: List<SubteArrivalEntry> = emptyList(),
        val As: List<SubteArrivalEntry> = emptyList(),
        val frec: Int = 0
    )

    private val subteArrivalsCache = ConcurrentHashMap<String, Pair<Long, StopDepartures?>>()
    private const val SUBTE_ARRIVALS_TTL_MS = 45_000L

    private fun subteCabeceras(letter: String): Pair<String, String> = when (letter.uppercase(Locale.ROOT)) {
        "A" -> "a San Pedrito" to "a Plaza de Mayo"
        "B" -> "a J. M. de Rosas" to "a L. N. Alem"
        "C" -> "a Retiro" to "a Constitución"
        "D" -> "a Congreso de Tucumán" to "a Catedral"
        "E" -> "a Retiro" to "a Plaza de los Virreyes"
        "H" -> "a Facultad de Derecho" to "a Hospitales"
        else -> "Ascendente" to "Descendente"
    }

    /** Obtiene próximos arribos de Subte en tiempo real (GET /subte/estacion/{id}) */
    fun getSubteStationDepartures(
        http: OkHttpClient,
        stop: app.vela.core.data.transit.Transitous.MapStop
    ): StopDepartures? {
        val rawId = stop.stopId.removePrefix("subte:").trim()
        if (rawId.isBlank() || !rawId.all { it.isDigit() }) return null
        val nowMs = System.currentTimeMillis()
        subteArrivalsCache[rawId]?.let { (ts, cached) ->
            if (nowMs - ts < SUBTE_ARRIVALS_TTL_MS) return cached
        }
        val text = getText(http, "/subte/estacion/$rawId") ?: return null
        val resp = runCatching { json.decodeFromString<SubteStationArrivalsResponse>(text) }.getOrNull() ?: return null
        val nowSec = nowMs / 1000L
        val df = SimpleDateFormat("h:mm a", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("America/Argentina/Buenos_Aires")
        }
        val letter = stop.lineas.firstOrNull()?.takeIf { it.isNotBlank() } ?: getSubteLetter(stop.lineName ?: "")
        val colorHex = stop.lineColorHex ?: getSubteColor(stop.lineName ?: "Línea $letter")
        val (asDest, deDest) = subteCabeceras(letter)
        val headwayText = if (resp.frec in 60..3600) "${resp.frec / 60} min" else null

        val lines = mutableListOf<StopDepartureLine>()
        fun addDir(entries: List<SubteArrivalEntry>, headsign: String) {
            val upcoming = entries
                .filter { it.ar >= nowSec - 60L }
                .sortedBy { it.ar }
                .map { e ->
                    StopDeparture(
                        clockText = df.format(Date(e.ar * 1000L)),
                        epochSec = e.ar,
                        realtime = e.pg == 0,
                        tripId = null
                    )
                }
            if (upcoming.isNotEmpty()) {
                lines.add(
                    StopDepartureLine(
                        label = letter,
                        mode = TransitMode.SUBWAY,
                        headsign = headsign,
                        colorHex = colorHex,
                        textColorHex = if (letter.equals("B", ignoreCase = true) || letter.equals("H", ignoreCase = true)) "#000000" else "#FFFFFF",
                        headwayText = headwayText,
                        upcoming = upcoming
                    )
                )
            }
        }
        addDir(resp.As, asDest)
        addDir(resp.De, deDest)
        val board = lines.takeIf { it.isNotEmpty() }?.let {
            StopDepartures(stationName = stop.name, lines = it.sortedBy { l -> l.upcoming.firstOrNull()?.epochSec ?: Long.MAX_VALUE })
        }
        subteArrivalsCache[rawId] = Pair(nowMs, board)
        return board
    }

    fun getSubteStationLiveSummary(
        http: OkHttpClient,
        stop: app.vela.core.data.transit.Transitous.MapStop
    ): String? = formatBoardLiveSummary(getSubteStationDepartures(http, stop))

    private fun normalizeTrainLineKey(raw: String?): String {
        val clean = Normalizer.normalize(raw.orEmpty().trim().lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .removePrefix("linea ")
            .trim()
        return when {
            clean.startsWith("belgrano n") -> "belgrano_norte"
            clean.startsWith("belgrano s") -> "belgrano_sur"
            clean.startsWith("san martin") -> "san_martin"
            clean.contains("costa") -> "costa"
            clean.startsWith("mitre") -> "mitre"
            clean.startsWith("roca") -> "roca"
            clean.startsWith("sarmiento") -> "sarmiento"
            clean.startsWith("urquiza") -> "urquiza"
            else -> clean
        }
    }

    private fun normalizeStationName(raw: String): String {
        return Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("\\b(estacion|est|dr|gral|general|plaza|ingeniero|ing)\\.?\\b"), " ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    /** Resumen corto en 2 sentidos para mostrar directo en el marcador (ej: "5m Pilar / 3m Retiro") */
    fun formatBoardLiveSummary(board: StopDepartures?): String? {
        if (board == null || board.lines.isEmpty()) return null
        val nowSec = System.currentTimeMillis() / 1000L
        val picked = mutableListOf<String>()
        val seenDest = mutableSetOf<String>()
        for (line in board.lines) {
            val next = line.upcoming.firstOrNull { (it.epochSec ?: 0L) >= nowSec - 60L } ?: continue
            val ep = next.epochSec ?: continue
            val diffSec = ep - nowSec
            if (diffSec > 90L * 60L) continue
            val rawDest = (line.headsign ?: "")
                .substringBefore(" · ")
                .removePrefix("a ")
                .replace(Regex("\\s*\\([^)]*\\)"), "")
                .removePrefix("Terminal ")
                .removePrefix("Plaza ")
                .trim()
            val shortDest = if (rawDest.length > 13) rawDest.take(12).trimEnd() + "." else rawDest
            val destKey = shortDest.lowercase(Locale.ROOT)
            if (destKey.isBlank() || destKey in seenDest) continue
            seenDest.add(destKey)
            val mins = ((diffSec + 30L) / 60L).toInt()
            val timeStr = if (mins <= 1) "Ahora" else "${mins}m"
            picked.add("$timeStr $shortDest")
            if (picked.size >= 2) break
        }
        return picked.takeIf { it.isNotEmpty() }?.joinToString(" / ")
    }

    /** Resumen corto en 2 sentidos para mostrar directo en el marcador de la estación (ej: "5m Pilar / 3m Retiro") */
    fun getTrainStationLiveSummary(
        http: OkHttpClient,
        stop: app.vela.core.data.transit.Transitous.MapStop
    ): String? = formatBoardLiveSummary(getTrainStationDepartures(http, stop))

    @Volatile
    private var cachedAllTrenStops: List<app.vela.core.data.transit.Transitous.MapStop>? = null

    fun getTrenStops(http: OkHttpClient? = null): List<app.vela.core.data.transit.Transitous.MapStop> {
        val sofse = if (http != null) ensureSofseTrainStations(http) else cachedSofseStations.orEmpty()
        cachedAllTrenStops?.let { cached ->
            if (sofse.isEmpty() || cached.any { it.stopId.startsWith("sofse:") }) return cached
        }
        val curated = listOf(
            // Hubs y terminales principales
            app.vela.core.data.transit.Transitous.MapStop("Retiro Mitre", "tren:ret_mitre", null, -34.5916, -58.3750, isTren = true, isMajorHub = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Retiro San Martín", "tren:ret_sm", null, -34.5908, -58.3768, isTren = true, isMajorHub = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Retiro Belgrano", "tren:ret_bn", null, -34.5925, -58.3738, isTren = true, isMajorHub = true, lineName = "Línea Belgrano Norte", lineColorHex = "#9E1F63", lineas = listOf("Belgrano N")),
            app.vela.core.data.transit.Transitous.MapStop("Plaza Constitución", "tren:constitucion", null, -34.6280, -58.3807, isTren = true, isMajorHub = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Once - Plaza Miserere", "tren:once", null, -34.6083, -58.4069, isTren = true, isMajorHub = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Federico Lacroze", "tren:lacroze", null, -34.5866, -58.4556, isTren = true, isMajorHub = true, lineName = "Línea Urquiza", lineColorHex = "#7B1FA2", lineas = listOf("Urquiza")),
            app.vela.core.data.transit.Transitous.MapStop("Palermo", "tren:palermo", null, -34.5786, -58.4265, isTren = true, isMajorHub = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Belgrano C", "tren:belgrano_c", null, -34.5583, -58.4485, isTren = true, isMajorHub = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Aristóbulo del Valle", "tren:aristobulo", null, -34.5369, -58.4728, isTren = true, isMajorHub = true, lineName = "Línea Belgrano Norte", lineColorHex = "#9E1F63", lineas = listOf("Belgrano N")),
            app.vela.core.data.transit.Transitous.MapStop("Liniers", "tren:liniers", null, -34.6403, -58.5255, isTren = true, isMajorHub = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Morón", "tren:moron", null, -34.6542, -58.6200, isTren = true, isMajorHub = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Merlo", "tren:merlo", null, -34.6644, -58.7300, isTren = true, isMajorHub = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Moreno", "tren:moreno", null, -34.6508, -58.7908, isTren = true, isMajorHub = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Avellaneda - Kosteki y Santillán", "tren:avellaneda", null, -34.6617, -58.3742, isTren = true, isMajorHub = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Lanús", "tren:lanus", null, -34.7061, -58.3931, isTren = true, isMajorHub = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Temperley", "tren:temperley", null, -34.7750, -58.3972, isTren = true, isMajorHub = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Quilmes", "tren:quilmes", null, -34.7247, -58.2578, isTren = true, isMajorHub = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("La Plata", "tren:laplata", null, -34.9047, -57.9483, isTren = true, isMajorHub = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("San Isidro", "tren:san_isidro", null, -34.4719, -58.5103, isTren = true, isMajorHub = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Tigre", "tren:tigre", null, -34.4258, -58.5794, isTren = true, isMajorHub = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            // Línea Mitre intermedias
            app.vela.core.data.transit.Transitous.MapStop("Colegiales", "tren:colegiales", null, -34.5794, -58.4489, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Belgrano R", "tren:belgrano_r", null, -34.5694, -58.4638, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Rivadavia", "tren:rivadavia", null, -34.5358, -58.4658, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Vicente López", "tren:vicente_lopez", null, -34.5247, -58.4719, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Olivos", "tren:olivos", null, -34.5094, -58.4839, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Martínez", "tren:martinez", null, -34.4914, -58.5008, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("San Fernando", "tren:san_fernando", null, -34.4389, -58.5722, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("San Martín", "tren:san_martin_m", null, -34.5750, -58.5350, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("Villa Ballester", "tren:ballester", null, -34.5489, -58.5556, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            app.vela.core.data.transit.Transitous.MapStop("José León Suárez", "tren:jl_suarez", null, -34.5317, -58.5833, isTren = true, lineName = "Línea Mitre", lineColorHex = "#0072BC", lineas = listOf("Mitre")),
            // Línea Sarmiento intermedias
            app.vela.core.data.transit.Transitous.MapStop("Caballito", "tren:caballito", null, -34.6200, -58.4419, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Flores", "tren:flores", null, -34.6292, -58.4633, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Floresta", "tren:floresta", null, -34.6339, -58.4811, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Villa Luro", "tren:villa_luro", null, -34.6389, -58.5033, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Ciudadela", "tren:ciudadela", null, -34.6389, -58.5389, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Ramos Mejía", "tren:ramos_mejia", null, -34.6458, -58.5639, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Haedo", "tren:haedo", null, -34.6472, -58.5889, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Castelar", "tren:castelar", null, -34.6528, -58.6444, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("Ituzaingó", "tren:ituzaingo", null, -34.6583, -58.6694, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            app.vela.core.data.transit.Transitous.MapStop("San Antonio de Padua", "tren:padua", null, -34.6611, -58.7000, isTren = true, lineName = "Línea Sarmiento", lineColorHex = "#00A651", lineas = listOf("Sarmiento")),
            // Línea San Martín intermedias
            app.vela.core.data.transit.Transitous.MapStop("Villa Crespo", "tren:villa_crespo", null, -34.5939, -58.4439, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("La Paternal", "tren:paternal", null, -34.5986, -58.4639, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Villa del Parque", "tren:villa_del_parque", null, -34.6039, -58.4900, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Devoto", "tren:devoto_sm", null, -34.6031, -58.5117, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Sáenz Peña", "tren:saenz_pena", null, -34.6033, -58.5333, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Caseros", "tren:caseros", null, -34.6067, -58.5639, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("El Palomar", "tren:palomar", null, -34.6000, -58.5889, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Hurlingham", "tren:hurlingham", null, -34.5889, -58.6389, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("San Miguel", "tren:san_miguel", null, -34.5422, -58.7119, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("José C. Paz", "tren:jc_paz", null, -34.5161, -58.7619, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            app.vela.core.data.transit.Transitous.MapStop("Pilar", "tren:pilar", null, -34.4556, -58.9139, isTren = true, lineName = "Línea San Martín", lineColorHex = "#F7941D", lineas = listOf("San Martín")),
            // Línea Roca intermedias
            app.vela.core.data.transit.Transitous.MapStop("Bernal", "tren:bernal", null, -34.7083, -58.2806, isTren = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Berazategui", "tren:berazategui", null, -34.7631, -58.2125, isTren = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Banfield", "tren:banfield", null, -34.7431, -58.3956, isTren = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Lomas de Zamora", "tren:lomas", null, -34.7600, -58.4000, isTren = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Monte Grande", "tren:monte_grande", null, -34.8214, -58.4686, isTren = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Ezeiza", "tren:ezeiza", null, -34.8539, -58.5239, isTren = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            app.vela.core.data.transit.Transitous.MapStop("Alejandro Korn", "tren:akorn", null, -35.0069, -58.3750, isTren = true, lineName = "Línea Roca", lineColorHex = "#009EE0", lineas = listOf("Roca")),
            // Belgrano Norte y Sur
            app.vela.core.data.transit.Transitous.MapStop("Ciudad Universitaria", "tren:cd_univ", null, -34.5428, -58.4464, isTren = true, lineName = "Línea Belgrano Norte", lineColorHex = "#9E1F63", lineas = listOf("Belgrano N")),
            app.vela.core.data.transit.Transitous.MapStop("Munro", "tren:munro", null, -34.5317, -58.5200, isTren = true, lineName = "Línea Belgrano Norte", lineColorHex = "#9E1F63", lineas = listOf("Belgrano N")),
            app.vela.core.data.transit.Transitous.MapStop("Boulogne Sur Mer", "tren:boulogne", null, -34.4981, -58.5636, isTren = true, lineName = "Línea Belgrano Norte", lineColorHex = "#9E1F63", lineas = listOf("Belgrano N")),
            app.vela.core.data.transit.Transitous.MapStop("Dr. Antonio Sáenz", "tren:saenz", null, -34.6517, -58.4200, isTren = true, lineName = "Línea Belgrano Sur", lineColorHex = "#E53935", lineas = listOf("Belgrano S")),
            app.vela.core.data.transit.Transitous.MapStop("González Catán", "tren:catan", null, -34.8639, -58.6181, isTren = true, lineName = "Línea Belgrano Sur", lineColorHex = "#E53935", lineas = listOf("Belgrano S")),
            // Urquiza
            app.vela.core.data.transit.Transitous.MapStop("Devoto (Urquiza)", "tren:devoto_u", null, -34.5978, -58.5133, isTren = true, lineName = "Línea Urquiza", lineColorHex = "#7B1FA2", lineas = listOf("Urquiza")),
            app.vela.core.data.transit.Transitous.MapStop("Martín Coronado", "tren:m_coronado", null, -34.5861, -58.5869, isTren = true, lineName = "Línea Urquiza", lineColorHex = "#7B1FA2", lineas = listOf("Urquiza")),
            app.vela.core.data.transit.Transitous.MapStop("General Lemos", "tren:lemos", null, -34.5381, -58.7100, isTren = true, lineName = "Línea Urquiza", lineColorHex = "#7B1FA2", lineas = listOf("Urquiza"))
        )
        val merged = mutableListOf<app.vela.core.data.transit.Transitous.MapStop>()
        fun isDupStation(candidate: app.vela.core.data.transit.Transitous.MapStop): Boolean {
            val cLine = normalizeTrainLineKey(candidate.lineas.firstOrNull() ?: candidate.lineName)
            val cName = normalizeStationName(candidate.name)
            val cPt = LatLng(candidate.lat, candidate.lon)
            return merged.any { existing ->
                val eLine = normalizeTrainLineKey(existing.lineas.firstOrNull() ?: existing.lineName)
                if (eLine != cLine) return@any false
                val dist = cPt.distanceTo(LatLng(existing.lat, existing.lon))
                dist < 450.0 || (cName.isNotEmpty() && cName == normalizeStationName(existing.name) && dist < 900.0)
            }
        }
        // 1. Estaciones en vivo de Trenes Argentinos (SOFSE) primero, deduplicadas entre ramales
        for (st in sofse) {
            if (!isDupStation(st)) merged.add(st)
        }
        // 2. Fallback curado + AmbaTrainStations (cubre Urquiza/Metrovías, Belgrano Norte/Ferrovías y offline)
        val fallbacks = curated + AmbaTrainStations.all
        for (extra in fallbacks) {
            if (!isDupStation(extra)) {
                merged.add(if (extra.modes.isEmpty()) extra.copy(modes = listOf("RAIL")) else extra)
            }
        }
        if (sofse.isNotEmpty() || cachedAllTrenStops == null) {
            cachedAllTrenStops = merged
        }
        return merged
    }

    fun getSubteTrenStopsInBox(
        http: OkHttpClient,
        south: Double,
        west: Double,
        north: Double,
        east: Double
    ): List<app.vela.core.data.transit.Transitous.MapStop> {
        val subtes = getSubteStops(http)
        val trenes = getTrenStops(http)
        val all = subtes + trenes
        return all.filter { it.lat in south..north && it.lon in west..east }
    }

    data class TransitNetworkLine(
        val id: String,
        val name: String,
        val colorHex: String,
        val isSubte: Boolean,
        val points: List<LatLng>
    )

    @Volatile
    private var cachedNetworkLines: List<TransitNetworkLine>? = null
    private val networkLinesLock = Any()

    /** Retorna las trazas completas de las líneas de subte y trenes metropolitanos para el modo Transporte */
    fun getTransitNetworkLines(http: OkHttpClient): List<TransitNetworkLine> {
        cachedNetworkLines?.let { return it }
        synchronized(networkLinesLock) {
            cachedNetworkLines?.let { return it }
            val lines = mutableListOf<TransitNetworkLine>()

            // 1. Líneas de Subte (conectando estaciones en secuencia oficial)
            val subteText = getText(http, "/subte/estaciones")
            if (!subteText.isNullOrBlank()) {
                val subteResp = runCatching { json.decodeFromString<SubteApiResponse>(subteText) }.getOrNull()
                if (subteResp != null) {
                    for (line in subteResp.lineas) {
                        val name = line.lineaLabel ?: "Subte"
                        val color = getSubteColor(name)
                        val pts = line.estaciones.map { LatLng(it.latitud, it.longitud) }
                        if (pts.size >= 2) {
                            lines.add(
                                TransitNetworkLine(
                                    id = "subte_${line.lineaIndex}",
                                    name = name,
                                    colorHex = color,
                                    isSubte = true,
                                    points = pts
                                )
                            )
                        }
                    }
                }
            }

            // 2. Geometría real de OpenStreetMap para los 19 ramales ferroviarios del AMBA
            lines.addAll(AmbaTrainLines.all)

            cachedNetworkLines = lines
            return lines
        }
    }

    /** Estado y líneas de trenes metropolitanos */
    fun getTrenes(http: OkHttpClient): List<TrenGerencia> {
        val text = getText(http, "/trenes/gerencias") ?: return emptyList()
        return runCatching { json.decodeFromString<List<TrenGerencia>>(text) }.getOrDefault(emptyList())
    }

    /** Ramales de trenes metropolitanos */
    fun getTrenRamales(http: OkHttpClient): List<TrenRamal> {
        val text = getText(http, "/trenes/ramales") ?: return emptyList()
        return runCatching { json.decodeFromString<List<TrenRamal>>(text) }.getOrDefault(emptyList())
    }
}

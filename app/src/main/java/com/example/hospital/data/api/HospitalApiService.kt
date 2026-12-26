package com.example.hospital.data.api

import com.example.hospital.domain.model.Floor
import com.example.hospital.domain.model.FloorLabel
import com.example.hospital.domain.model.Graph
import com.example.hospital.domain.model.Hospital
import com.example.hospital.domain.model.HospitalMapData
import com.example.hospital.domain.model.HospitalRoute
import com.example.hospital.domain.model.MapNode
import com.example.hospital.domain.model.Point2D
import com.example.hospital.domain.model.Positioning
import com.example.hospital.domain.model.Room
import com.example.hospital.domain.model.RoomCategory
import com.example.hospital.domain.model.RouteAssumptions
import com.example.hospital.domain.model.RouteFetchResult
import com.example.hospital.domain.model.RouteSegment
import com.example.hospital.domain.model.RouteStep
import com.example.hospital.domain.model.StepIconType
import com.example.hospital.domain.model.TransferInfo
import com.example.hospital.presentation.util.AppLanguage
import com.example.hospital.presentation.util.HospitalLocalization
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class HospitalApiService(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
) {

    internal data class Download(val body: String, val etag: String?)

    // The HTTP ETag covers room overrides too, even if the export revision is unchanged.
    internal fun downloadFloors(etag: String?): Download? {
        val request = Request.Builder()
            .url("${HospitalApiConfig.API_BASE}/api/floors")
            .apply { if (etag != null) header("If-None-Match", etag) }
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 304 && etag != null) return null
            if (response.code != 200 || !response.request.url.isHttps) throw IOException("Map unavailable")
            val body = response.body ?: throw IOException("Empty map")
            val limit = 16L * 1024 * 1024
            if (body.contentLength() > limit || body.source().request(limit + 1)) throw IOException("Oversize map")
            return Download(body.string(), response.header("ETag"))
        }
    }

    /**
     * Calls GET /api/route?from=<from>&to=<to>&pref=<pref>
     */
    suspend fun fetchRoute(
        fromParam: String,
        toParam: String,
        pref: String = "any",
        floors: List<Floor>,
        destNameOverride: String? = null,
        language: AppLanguage = AppLanguage.VIETNAMESE,
        revision: String = ""
    ): RouteFetchResult = withContext(Dispatchers.IO) {
        try {
            val url = "${HospitalApiConfig.API_BASE}/api/route".toHttpUrlOrNull()
                ?.newBuilder()
                ?.addQueryParameter("from", fromParam)
                ?.addQueryParameter("to", toParam)
                ?.addQueryParameter("pref", pref)
                ?.build()
                ?: return@withContext RouteFetchResult.Error("bad-request", "Invalid URL")

            val request = Request.Builder().url(url).build()

            val call = client.newCall(request)
            call.timeout().timeout(4, TimeUnit.SECONDS)
            call.execute().use { response ->
                val bodyStr = response.body?.string() ?: ""

                if (!response.isSuccessful) {
                    if (response.code == 400) {
                        val errMsg = try {
                            JSONObject(bodyStr).optString("message", "Bad request")
                        } catch (_: Exception) {
                            "Bad request"
                        }
                        return@withContext RouteFetchResult.Error("bad-request", errMsg)
                    }
                    return@withContext RouteFetchResult.Error("network", "HTTP ${response.code}")
                }

                val root = JSONObject(bodyStr)
                if (root.has("error")) {
                    val err = root.getString("error")
                    return@withContext RouteFetchResult.Error(err)
                }

                // Never project a new map's route on a pinned older survey.
                if (revision.isNotBlank() && root.optString("revision") != revision) {
                    return@withContext RouteFetchResult.Error("revision")
                }
                val route = parseRouteJson(root, floors, destNameOverride, language)
                RouteFetchResult.Success(route)
            }
        } catch (e: IOException) {
            RouteFetchResult.Error("network", e.message)
        } catch (e: Exception) {
            RouteFetchResult.Error("network", e.message)
        }
    }

    fun parseFloorsJson(jsonStr: String): HospitalMapData {
        val root = JSONObject(jsonStr)

        val hospObj = root.optJSONObject("hospital")
        val hospName = hospObj?.optString("name", "Tháp B · BVĐK khu vực Thủ Đức") ?: "Tháp B · BVĐK khu vực Thủ Đức"
        val hospNameEn = hospObj?.optString("name_en", "Tower B · Thu Duc Regional General Hospital") ?: "Tower B · Thu Duc Regional General Hospital"
        val hospital = Hospital(
            id = hospObj?.optString("id").orEmpty(),
            name = hospName,
            address = hospNameEn
        )

        val floorsArray = root.getJSONArray("floors")
        val floors = mutableListOf<Floor>()

        for (i in 0 until floorsArray.length()) {
            val fObj = floorsArray.getJSONObject(i)
            val floorId = fObj.getString("id")
            val level = fObj.getInt("level")
            val outdoor = fObj.optString("kind") == "outdoor" || floorId == "san"
            val name = if (outdoor) "Sân ngoài trời" else fObj.getString("name")
            val nameEn = fObj.optString("name_en", "Floor $level")
            val shortName = if (outdoor) "Sân" else fObj.optString("short", level.toString())

            if (fObj.isNull("data")) {
                floors.add(
                    Floor(
                        level = level,
                        name = name,
                        description = nameEn,
                        rooms = emptyList(),
                        floorId = floorId,
                        width = 1795f,
                        height = 734f,
                        isTodo = true,
                        shortName = shortName, isOutdoor = outdoor
                    )
                )
            } else {
                val dataObj = fObj.getJSONObject("data")
                val width = dataObj.getDouble("width").toFloat()
                val height = dataObj.getDouble("height").toFloat()

                val frameList = mutableListOf<Float>()
                dataObj.optJSONArray("frame")?.let { frArr ->
                    for (fIdx in 0 until frArr.length()) {
                        frameList.add(frArr.getDouble(fIdx).toFloat())
                    }
                }

                val roomsArray = dataObj.getJSONArray("rooms")
                val rooms = mutableListOf<Room>()
                for (rIdx in 0 until roomsArray.length()) {
                    val rObj = roomsArray.getJSONObject(rIdx)
                    val rawId = rIdx
                    val rName = rObj.optString("name", "")
                    val rNameEn = rObj.optString("name_en", "")
                    val color = rObj.optString("color", "#cfe0e8")
                    val textColor = rObj.optString("text_color", "#222222")
                    val kind = if (rObj.has("kind") && !rObj.isNull("kind")) rObj.getString("kind") else null
                    val link = if (rObj.has("link") && !rObj.isNull("link")) rObj.getString("link") else null

                    val polyArr = rObj.optJSONArray("polygon") ?: org.json.JSONArray()
                    val poly = mutableListOf<Point2D>()
                    var minX = Float.MAX_VALUE
                    var minY = Float.MAX_VALUE
                    var maxX = -Float.MAX_VALUE
                    var maxY = -Float.MAX_VALUE
                    for (pIdx in 0 until polyArr.length()) {
                        val pt = polyArr.getJSONArray(pIdx)
                        val px = pt.getDouble(0).toFloat()
                        val py = pt.getDouble(1).toFloat()
                        poly.add(Point2D(px, py))
                        if (px < minX) minX = px
                        if (py < minY) minY = py
                        if (px > maxX) maxX = px
                        if (py > maxY) maxY = py
                    }

                    var labelAt: Point2D? = null
                    if (rObj.has("label_at") && !rObj.isNull("label_at")) {
                        val la = rObj.getJSONArray("label_at")
                        labelAt = Point2D(la.getDouble(0).toFloat(), la.getDouble(1).toFloat())
                    }

                    val category = when {
                        kind == "stair" -> RoomCategory.STAIRS
                        kind == "elevator" -> RoomCategory.ELEVATOR
                        rName.contains("VỆ SINH", ignoreCase = true) -> RoomCategory.RESTROOM
                        rName.contains("QUẦY", ignoreCase = true) -> RoomCategory.RECEPTION
                        rName.contains("KHÁM", ignoreCase = true) -> RoomCategory.CLINIC
                        rName.contains("XÉT NGHIỆM", ignoreCase = true) || rName.contains("SIÊU ÂM", ignoreCase = true) -> RoomCategory.DIAGNOSTIC
                        rName.contains("THUỐC", ignoreCase = true) -> RoomCategory.PHARMACY
                        rName.contains("CẤP CỨU", ignoreCase = true) || rName.contains("MỔ", ignoreCase = true) || rName.contains("HỒI SỨC", ignoreCase = true) -> RoomCategory.EMERGENCY
                        else -> RoomCategory.FACILITY
                    }

                    val roomId = "$floorId:$rawId"
                    rooms.add(
                        Room(
                            id = roomId,
                            code = rObj.optString("zoneId", "P$rawId"),
                            surveyNote = rObj.optJSONArray("alerts")?.let { notes ->
                                (0 until notes.length()).joinToString("\n") { notes.getJSONObject(it).getString("message") }
                            }.orEmpty(),
                            surveyNoteEn = rObj.optJSONArray("alerts")?.let { notes ->
                                (0 until notes.length()).joinToString("\n") {
                                    val note = notes.getJSONObject(it)
                                    note.optString("message_en").ifBlank { note.getString("message") }
                                }
                            }.orEmpty(),
                            name = rName,
                            floorLevel = level,
                            category = category,
                            description = if (rNameEn.isNotEmpty()) rNameEn else "$name - P$rawId",
                            nodeId = "node_$roomId",
                            boundsLeft = if (minX == Float.MAX_VALUE) 0f else minX,
                            boundsTop = if (minY == Float.MAX_VALUE) 0f else minY,
                            boundsWidth = if (maxX == -Float.MAX_VALUE) 0f else (maxX - minX),
                            boundsHeight = if (maxY == -Float.MAX_VALUE) 0f else (maxY - minY),
                            nameEn = rNameEn,
                            colorHex = color,
                            textColorHex = textColor,
                            kind = kind,
                            link = link,
                            polygon = poly,
                            labelAt = labelAt,
                            rawId = rawId,
                            floorId = floorId
                        )
                    )
                }

                val labels = mutableListOf<FloorLabel>()
                dataObj.optJSONArray("labels")?.let { lArr ->
                    for (lIdx in 0 until lArr.length()) {
                        val lObj = lArr.getJSONObject(lIdx)
                        val lName = lObj.optString("name", "")
                        val lNameEn = lObj.optString("name_en", "")
                        val at = lObj.getJSONArray("at")
                        val w = lObj.optDouble("w", 100.0).toFloat()
                        val h = lObj.optDouble("h", 40.0).toFloat()
                        labels.add(
                            FloorLabel(
                                name = lName,
                                nameEn = lNameEn,
                                x = at.getDouble(0).toFloat(),
                                y = at.getDouble(1).toFloat(),
                                w = w,
                                h = h
                            )
                        )
                    }
                }

                floors.add(
                    Floor(
                        level = level,
                        name = name,
                        description = nameEn,
                        rooms = rooms,
                        floorId = floorId,
                        width = width,
                        height = height,
                        isTodo = false,
                        labels = labels,
                        frame = frameList,
                        twin = dataObj.takeIf { it.has("next") },
                        shortName = shortName, isOutdoor = outdoor
                    )
                )
            }
        }

        floors.sortBy { it.level }
        // A missing or malformed block only turns positioning off; the map still loads.
        val positioning = runCatching { parsePositioning(root.getJSONObject("positioning")) }.getOrNull()
        return HospitalMapData(hospital, floors, Graph(emptyMap(), emptyList()), positioning, hospObj?.optString("revision").orEmpty())
    }

    /** `positioning` of GET /api/floors. Key names as in src/backend/positioning.js and pdr.js DEFAULTS. */
    private fun parsePositioning(p: JSONObject): Positioning {
        fun JSONObject.f(key: String) = getDouble(key).toFloat()
        val reroute = p.getJSONObject("reroute")
        val ronin = p.getJSONObject("ronin")
        val pdr = p.getJSONObject("pdr")
        val step = pdr.getJSONObject("step")
        val learner = pdr.getJSONObject("learner")
        val fusion = pdr.getJSONObject("fusion")
        val tracker = pdr.getJSONObject("tracker")
        return Positioning(
            planNorthDeg = p.f("plan_north_deg"),
            stepK = p.f("step_k"),
            reroute = Positioning.Reroute(reroute.f("every_m"), reroute.getLong("pause_ms"), reroute.getLong("min_gap_ms")),
            ronin = Positioning.Ronin(ronin.f("chunk_s"), ronin.f("min_speed_mps"), ronin.getInt("warmup_samples")),
            step = Positioning.StepConfig(step.f("MIN_GAP"), step.f("MAX_GAP"), step.f("MIN_PEAK"), step.f("MIN_LEN"), step.f("MAX_LEN")),
            learner = Positioning.LearnerConfig(
                learner.f("MIN_LEG_M"), learner.f("GAIN"), learner.f("MIN_RATIO"), learner.f("MAX_RATIO"), learner.f("MIN_K"), learner.f("MAX_K")
            ),
            fusion = Positioning.FusionConfig(
                fusion.getInt("WARMUP"), fusion.f("COMPASS_GAIN"), fusion.f("GATE_DEG"), fusion.getInt("RELOCK"),
                fusion.f("ROUTE_GAIN"), fusion.f("ROUTE_GATE_DEG")
            ),
            tracker = Positioning.TrackerConfig(
                tracker.f("AXIS_SNAP_DEG"), tracker.f("MIN_TURN"), tracker.f("TURN_TOL"), tracker.f("SNAP_M"), tracker.f("MERGE_M"),
                tracker.f("OFF_ROUTE_DEG"), tracker.f("OFF_ROUTE_M"), tracker.f("OVERSHOOT_M"), tracker.f("BACK_DEG")
            )
        )
    }

    internal fun parseRouteJson(
        root: JSONObject,
        floors: List<Floor>,
        destNameOverride: String?,
        language: AppLanguage
    ): HospitalRoute {
        val l = HospitalLocalization
        val meters = root.optDouble("meters", 0.0).toFloat()
        val minutes = root.optInt("minutes", 1)

        val assumptionsObj = root.optJSONObject("assumptions")
        val pxPerM = mutableMapOf<String, Pair<Float, Float>>()
        assumptionsObj?.optJSONObject("pxPerM")?.let { o ->
            for (key in o.keys()) {
                val xy = o.optJSONArray(key) ?: continue
                pxPerM[key] = xy.getDouble(0).toFloat() to xy.getDouble(1).toFloat()
            }
        }
        val assumptions = RouteAssumptions(
            metersPerPx = assumptionsObj?.optDouble("metersPerPx", 0.08) ?: 0.08,
            pxPerM = pxPerM,
            walkSpeedMps = assumptionsObj?.optDouble("walkSpeedMps", 1.1) ?: 1.1,
            floorChangeSec = assumptionsObj?.optDouble("floorChangeSec", 40.0) ?: 40.0
        )

        val segmentsArr = root.getJSONArray("segments")
        val segments = mutableListOf<RouteSegment>()
        for (i in 0 until segmentsArr.length()) {
            val segObj = segmentsArr.getJSONObject(i)
            val floorStr = segObj.getString("floor")
            val segMeters = segObj.optDouble("meters", 0.0).toFloat()
            val ptsArr = segObj.getJSONArray("pts")
            val pts = mutableListOf<Point2D>()
            for (pIdx in 0 until ptsArr.length()) {
                val pt = ptsArr.getJSONArray(pIdx)
                pts.add(Point2D(pt.getDouble(0).toFloat(), pt.getDouble(1).toFloat()))
            }
            val floorLevel = floors.find { it.floorId == floorStr }?.level
                ?: floorStr.substringAfter("tang-", "2").toIntOrNull() ?: 2
            segments.add(RouteSegment(floorLevel, pts, segMeters, floorStr))
        }

        var transfer: TransferInfo? = null
        if (!root.isNull("transfer")) {
            val transObj = root.getJSONObject("transfer")
            val link = transObj.getString("link")
            val kind = transObj.getString("kind")
            val aObj = transObj.getJSONObject("a")
            val bObj = transObj.getJSONObject("b")

            val aFloorStr = aObj.getString("floor")
            val aId = aObj.getInt("id")
            val bFloorStr = bObj.getString("floor")
            val bId = bObj.getInt("id")

            val floorA = floors.find { it.floorId == aFloorStr }
            val floorB = floors.find { it.floorId == bFloorStr }

            val roomA = floorA?.rooms?.getOrNull(aId) ?: Room(
                id = "$aFloorStr:$aId", code = "P$aId", name = if (kind == "elevator") "Thang máy" else "Thang bộ",
                floorLevel = floorA?.level ?: 2, category = if (kind == "elevator") RoomCategory.ELEVATOR else RoomCategory.STAIRS,
                nodeId = "node_${aFloorStr}_$aId", kind = kind, link = link, rawId = aId, floorId = aFloorStr
            )
            val roomB = floorB?.rooms?.getOrNull(bId) ?: Room(
                id = "$bFloorStr:$bId", code = "P$bId", name = if (kind == "elevator") "Thang máy" else "Thang bộ",
                floorLevel = floorB?.level ?: 3, category = if (kind == "elevator") RoomCategory.ELEVATOR else RoomCategory.STAIRS,
                nodeId = "node_${bFloorStr}_$bId", kind = kind, link = link, rawId = bId, floorId = bFloorStr
            )

            transfer = TransferInfo(link, kind, roomA, roomB)
        }

        val startFloorLevel = segments.firstOrNull()?.floorLevel ?: 2
        val destFloorLevel = segments.lastOrNull()?.floorLevel ?: startFloorLevel
        val isCrossFloor = transfer != null

        // Build navigation steps as defined in Section 6
        val steps = mutableListOf<RouteStep>()
        val startFloor = floors.find { it.level == startFloorLevel } ?: Floor(startFloorLevel, "Tầng $startFloorLevel", "", emptyList())
        val destFloor = floors.find { it.level == destFloorLevel } ?: Floor(destFloorLevel, "Tầng $destFloorLevel", "", emptyList())

        if (transfer == null) {
            val dist = segments.firstOrNull()?.length ?: meters
            val dName = destNameOverride ?: l.t(language, "Điểm đến", "Destination")
            steps.add(
                RouteStep(
                    stepNumber = 1,
                    floorLevel = startFloorLevel,
                    targetFloorLevel = startFloorLevel,
                    instruction = l.t(language, "Đi tới $dName", "Walk to $dName"),
                    distanceMeters = dist,
                    estimatedDurationSeconds = (dist / assumptions.walkSpeedMps).roundToInt(),
                    isCrossFloorStep = false,
                    iconType = StepIconType.DESTINATION
                )
            )
        } else {
            val shaftName = l.roomLabel(transfer.roomA, language)
            val seg1Meters = segments.getOrNull(0)?.length ?: 0f
            val seg2Meters = segments.getOrNull(1)?.length ?: 0f
            val isUp = destFloor.level > startFloor.level

            // Step 1: Walk to transfer shaft
            steps.add(
                RouteStep(
                    stepNumber = 1,
                    floorLevel = startFloorLevel,
                    targetFloorLevel = startFloorLevel,
                    instruction = l.t(language, "Đi tới $shaftName", "Walk to $shaftName"),
                    distanceMeters = seg1Meters,
                    estimatedDurationSeconds = (seg1Meters / assumptions.walkSpeedMps).roundToInt(),
                    isCrossFloorStep = false,
                    iconType = if (transfer.kind == "elevator") StepIconType.ELEVATOR else StepIconType.STAIRS
                )
            )

            // Step 2: Change floor via shaft
            steps.add(
                RouteStep(
                    stepNumber = 2,
                    floorLevel = startFloorLevel,
                    targetFloorLevel = destFloorLevel,
                    instruction = if (isUp) l.t(language, "Lên ${destFloor.name}", "Go up to ${destFloor.description.ifBlank { "Floor ${destFloor.level}" }}")
                    else l.t(language, "Xuống ${destFloor.name}", "Go down to ${destFloor.description.ifBlank { "Floor ${destFloor.level}" }}"),
                    distanceMeters = 0f,
                    estimatedDurationSeconds = assumptions.floorChangeSec.roundToInt(),
                    isCrossFloorStep = true,
                    iconType = if (transfer.kind == "elevator") StepIconType.ELEVATOR else StepIconType.STAIRS
                )
            )

            // Step 3: Walk from shaft to destination
            val dName = destNameOverride ?: l.t(language, "Điểm đến", "Destination")
            steps.add(
                RouteStep(
                    stepNumber = 3,
                    floorLevel = destFloorLevel,
                    targetFloorLevel = destFloorLevel,
                    instruction = l.t(language, "Đi tới $dName", "Walk to $dName"),
                    distanceMeters = seg2Meters,
                    estimatedDurationSeconds = (seg2Meters / assumptions.walkSpeedMps).roundToInt(),
                    isCrossFloorStep = false,
                    iconType = StepIconType.DESTINATION
                )
            )
        }

        val startPt = segments.firstOrNull()?.points?.firstOrNull() ?: Point2D(0f, 0f)
        val destPt = segments.lastOrNull()?.points?.lastOrNull() ?: Point2D(0f, 0f)

        val startNode = MapNode("start", startFloorLevel, startPt.x, startPt.y, "Start")
        val destNode = MapNode("dest", destFloorLevel, destPt.x, destPt.y, "Destination")

        return HospitalRoute(
            startNode = startNode,
            destNode = destNode,
            isCrossFloor = isCrossFloor,
            totalDistanceMeters = meters,
            estimatedDurationMinutes = minutes,
            steps = steps,
            pathNodeIds = emptyList(),
            segments = segments,
            transfer = transfer,
            assumptions = assumptions,
            inferredCount = root.optJSONArray("gaps")?.length() ?: 0
        )
    }
}

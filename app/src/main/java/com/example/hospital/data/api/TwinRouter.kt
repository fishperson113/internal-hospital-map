package com.example.hospital.data.api

import com.example.hospital.domain.model.Floor
import com.example.hospital.domain.model.HospitalRoute
import com.example.hospital.presentation.util.AppLanguage
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

// Walk the same compiled portal table as the server, including when offline.
// A zone polygon is walkable. The legacy obstacle grid would invert this rule.
object TwinRouter {
    private val parser by lazy { HospitalApiService() }
    private data class Stop(val floor: Floor, val id: Int, val point: JSONArray? = null) {
        fun ref() = JSONObject().put("floor", floor.floorId).put("id", id)
    }

    private fun stop(floors: List<Floor>, key: String): Stop? {
        val floor = floors.find { it.floorId == key.substringBefore('@').substringBefore(':') } ?: return null
        if ('@' !in key) {
            val room = floor.rooms.find { it.id == key } ?: return null
            return Stop(floor, room.rawId)
        }
        val xy = key.substringAfter('@').split(',')
        if (xy.size != 2) return null
        val x = xy[0].toDoubleOrNull() ?: return null
        val y = xy[1].toDoubleOrNull() ?: return null
        val room = floor.rooms.find {
            x >= it.boundsLeft && x <= it.boundsLeft + it.boundsWidth &&
                y >= it.boundsTop && y <= it.boundsTop + it.boundsHeight
        } ?: return null
        return Stop(floor, room.rawId, JSONArray().put(x).put(y))
    }

    fun route(floors: List<Floor>, from: String, to: String, pref: String?,
              dest: String?, language: AppLanguage): HospitalRoute? {
        val start = stop(floors, from) ?: return null
        val end = stop(floors, to) ?: return null
        val root = JSONObject()
        val segments = JSONArray()
        val scale = JSONObject()
        var meters = 0
        var inferred = 0
        fun segment(a: Stop, b: Stop): Boolean {
            val data = a.floor.twin ?: return false
            val rooms = data.getJSONArray("rooms")
            val pixels = data.getJSONObject("scale").getJSONArray("px_per_m")
            scale.put(a.floor.floorId, pixels)
            val points = JSONArray()
            var length = 0.0
            fun append(p: JSONArray) {
                if (points.length() > 0) {
                    val prev = points.getJSONArray(points.length()-1)
                    val d = hypot((prev.getDouble(0)-p.getDouble(0))/pixels.getDouble(0),
                        (prev.getDouble(1)-p.getDouble(1))/pixels.getDouble(1))
                    if (d == 0.0) return
                    length += d
                }
                points.put(p)
            }
            var i = a.id
            append(a.point ?: rooms.getJSONObject(i).getJSONArray("center"))
            while (i != b.id) {
                if (points.length() > rooms.length()*2) return false
                val next = data.getJSONArray("next").getJSONArray(i).getInt(b.id)
                if (next < 0 || next == i) return false
                val edges = rooms.getJSONObject(i).getJSONArray("edges")
                val e = (0 until edges.length()).map { edges.getJSONObject(it) }.find { it.getInt("to") == next } ?: return false
                append(e.getJSONArray("via"))
                if (e.getBoolean("inferred")) inferred++
                i = next
                append(if (i == b.id && b.point != null) b.point else rooms.getJSONObject(i).getJSONArray("center"))
            }
            append(b.point ?: rooms.getJSONObject(i).getJSONArray("center"))
            if (points.length() == 1) points.put(points.getJSONArray(0))
            meters += length.roundToInt()
            segments.put(JSONObject().put("floor", a.floor.floorId).put("pts", points).put("meters", length.roundToInt()))
            return true
        }

        val change = start.floor.floorId != end.floor.floorId
        if (change) {
            if (pref != null && pref != "any" && pref != "stair") return null
            val left = start.floor.rooms.singleOrNull { it.kind == "stair" && it.link != null } ?: return null
            val right = end.floor.rooms.singleOrNull { it.kind == "stair" && it.link == left.link } ?: return null
            val a = Stop(start.floor, left.rawId)
            val b = Stop(end.floor, right.rawId)
            if (!segment(start,a) || !segment(b,end)) return null
            inferred++
            root.put("transfer", JSONObject().put("kind","stair").put("link",left.link)
                .put("a",a.ref()).put("b",b.ref()).put("inferred",true))
        } else if (!segment(start,end)) return null
        val seconds = meters / 1.1 + (if (change) 40 else 0)
        root.put("segments",segments).put("meters",meters).put("minutes",ceil(seconds/60).toInt().coerceAtLeast(1))
            .put("assumptions",JSONObject().put("pxPerM",scale).put("metersPerPx",1.0/24))
        return parser.parseRouteJson(root, floors, dest, language).copy(inferredCount = inferred)
    }
}

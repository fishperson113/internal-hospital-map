package com.example.hospital.data.datasource

import com.example.hospital.domain.model.HospitalMapData
import org.json.JSONArray

private fun JSONArray.point() {
    require(getDouble(0).toFloat().isFinite() && getDouble(1).toFloat().isFinite())
}

// Validate the arrays used directly by TwinRouter and MapGl before making a snapshot available.
internal fun validateTwin(map: HospitalMapData) {
    require(map.hospital.id == "thap-b")
    val ids = map.floors.map { it.floorId }.toSet()
    require(ids.containsAll(listOf("g1", "ham", "san")) && ids.size == map.floors.size)
    require(map.floors.distinctBy { it.level }.size == map.floors.size)
    for (floor in map.floors) {
        require(floor.width.isFinite() && floor.width > 0 && floor.height.isFinite() && floor.height > 0)
        val data = requireNotNull(floor.twin)
        val scale = data.getJSONObject("scale").getJSONArray("px_per_m")
        scale.point()
        require(scale.getDouble(0) > 0 && scale.getDouble(1) > 0)
        val rooms = data.getJSONArray("rooms")
        val next = data.getJSONArray("next")
        val size = rooms.length()
        require(size > 0 && next.length() == size && floor.rooms.distinctBy { it.code }.size == size)
        for (i in 0 until size) {
            val room = rooms.getJSONObject(i)
            require(room.getInt("id") == i && room.getString("zoneId").isNotBlank())
            room.getJSONArray("center").point()
            val polygon = room.getJSONArray("polygon")
            require(polygon.length() >= 3)
            for (p in 0 until polygon.length()) polygon.getJSONArray(p).point()
            val edges = room.getJSONArray("edges")
            val neighbors = mutableSetOf<Int>()
            for (k in 0 until edges.length()) {
                val edge = edges.getJSONObject(k)
                edge.getJSONArray("via").point()
                edge.getBoolean("inferred")
                val dest = edge.getInt("to")
                require(dest in 0 until size && dest != i)
                neighbors.add(dest)
            }
            val row = next.getJSONArray(i)
            require(row.length() == size)
            for (j in 0 until size) {
                val hop = row.getInt(j)
                require(if (i == j) hop == i else hop == -1 || hop in neighbors)
            }
        }
        // For each destination, every non-negative chain must terminate there, never cycle.
        for (j in 0 until size) {
            val seen = IntArray(size) { -1 }
            seen[j] = j
            for (i in 0 until size) {
                if (next.getJSONArray(i).getInt(j) < 0) continue
                var p = i
                while (seen[p] == -1) {
                    seen[p] = i
                    p = next.getJSONArray(p).getInt(j)
                    require(p >= 0)
                }
                require(p == j || seen[p] != i)
            }
        }
        data.optJSONArray("relief")?.let { boxes ->
            for (i in 0 until boxes.length()) {
                val box = boxes.getJSONArray(i)
                for (k in 0..4) require(box.getDouble(k).toFloat().isFinite())
                require(box.getDouble(2) > box.getDouble(0) && box.getDouble(3) > box.getDouble(1))
                require(box.getDouble(4) > 0 && box.getString(5).isNotEmpty())
            }
        }
    }
    val links = listOf("g1", "ham").map { id ->
        map.floors.single { it.floorId == id }.rooms.single { it.kind == "stair" && !it.link.isNullOrBlank() }.link
    }
    require(links.first() == links.last())
}

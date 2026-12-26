package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.hospital.data.api.TwinRouter
import com.example.hospital.data.datasource.TwinMapDataSource
import com.example.hospital.presentation.util.AppLanguage
import com.example.hospital.presentation.util.HospitalLocalization
import com.example.hospital.presentation.util.RouteStepFormatter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import com.example.hospital.data.api.HospitalApiService
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ThapBTest {

    @Test fun serverOwnsDistanceAndCourtyardIsOutside() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = TwinMapDataSource(context, file = File(context.cacheDir, "routes-${System.nanoTime()}.json"))
        val map = source.getHospitalMapData().first()
        assertEquals("san", map.floors.single { it.isOutdoor }.floorId)
        assertEquals(listOf("ham","g1"), map.floors.filterNot { it.isOutdoor }.map { it.floorId })
        val payload = JSONObject("""{"segments":[{"floor":"ham","meters":77,"pts":[[1320,1392],[1812,816]]}],
            "meters":77,"minutes":4,"gaps":[{}]}""").put("revision", map.revision)
        var body = payload.toString()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/api/route", request.url.encodedPath)
            assertEquals("ham:0", request.url.queryParameter("from"))
            assertEquals("ham:27", request.url.queryParameter("to"))
            if (body.isEmpty()) throw IOException("offline")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val repository = com.example.hospital.data.repository.HospitalMapRepositoryImpl(source, HospitalApiService(client))
        val route = com.example.hospital.domain.usecase.FindHospitalRouteUseCase(repository,
            com.example.hospital.domain.pathfinding.DijkstraPathfindingStrategy())
        suspend fun runRoute() = route("ham:0","ham:27",snapshot = map)
        val authoritative = requireNotNull(runRoute())
        assertEquals(77f, authoritative.totalDistanceMeters, 0f)
        assertEquals(4, authoritative.estimatedDurationMinutes)
        assertEquals(1, authoritative.inferredCount)
        body = """{"error":"no-route"}"""
        assertNull(runRoute())
        body = payload.put("revision","different").toString()
        val pinned = requireNotNull(runRoute())
        assertTrue(pinned.totalDistanceMeters != 77f)
        body = ""
        assertEquals(pinned.totalDistanceMeters, requireNotNull(runRoute()).totalDistanceMeters, 0f)
    }
    @Test fun offlineTwin() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val map = TwinMapDataSource(context).getHospitalMapData().first()
        val rooms = map.floors.flatMap { it.rooms }
        assertEquals(119, rooms.size)
        val a = rooms.single { it.code == "g-r19" }.id
        val b = rooms.single { it.code == "cd" }.id
        fun route(from: String, to: String, pref: String? = null) =
            TwinRouter.route(map.floors, from, to, pref, null, AppLanguage.VIETNAMESE)
        val walk = requireNotNull(route(a,b))
        assertEquals(listOf("g1","ham"), walk.segments.map { it.floorId })
        assertEquals("B-stairs", walk.transfer?.link)
        assertTrue(rooms.all { it.nameEn.isNotBlank() })
        assertTrue(rooms.all { it.surveyNote.isBlank() || it.surveyNoteEn.isNotBlank() })
        val stairs = rooms.filter { it.link == "B-stairs" }
        assertEquals(2, stairs.size)
        for (landing in stairs) {
            assertEquals("Thang bộ B", HospitalLocalization.roomLabel(landing, AppLanguage.VIETNAMESE))
            assertEquals("Stairs B", HospitalLocalization.roomLabel(landing, AppLanguage.ENGLISH))
        }
        val index = rooms.associateBy { it.id }
        fun steps(lang: AppLanguage) = RouteStepFormatter.build(walk, index, lang, index[b])
        val vi = steps(AppLanguage.VIETNAMESE)
        val en = steps(AppLanguage.ENGLISH)
        assertEquals(listOf(false, true, false), en.map { it.isTransfer })
        assertEquals("Walk to Stairs B", en.first().title)
        assertEquals("Via Stairs B", en[1].subtitle)
        assertTrue(en.last().title.contains("Ultrasound"))
        assertTrue(vi.last().title.contains("siêu âm"))
        assertEquals(vi, steps(AppLanguage.VIETNAMESE))
        assertEquals(2, walk.inferredCount)
        assertEquals(61f, walk.totalDistanceMeters, 0.01f)
        assertEquals(walk.totalDistanceMeters, route(b,a,"stair")!!.totalDistanceMeters, 0.01f)
        assertNull(route(a,b,"elevator"))
        assertNull(route("san:0",b))
        assertNull(route("g1@0,0",b))
    }

    @Test fun mapUpdatesSurviveRestartAndRejectBadResponses() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "test-${System.nanoTime()}.json")
        val asset = context.assets.open("building/thap-b.json").bufferedReader().use { it.readText() }
        val root = JSONObject(asset)
        val floors = root.getJSONArray("floors")
        val first = floors.getJSONObject(0).getJSONObject("data").getJSONArray("rooms").getJSONObject(0)
        first.put("name", "Updated room")
        var json = root.toString()
        var tag = "\"v1\""
        var status = 200
        var requested: String? = null
        val client = OkHttpClient.Builder().addInterceptor { call ->
            val request = call.request()
            requested = request.header("If-None-Match")
            if (status == 0) throw IOException("offline")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("test").header("ETag", tag)
                .body(json.toResponseBody()).build()
        }.build()
        fun source() = TwinMapDataSource(context, HospitalApiService(client), file)
        suspend fun name(src: TwinMapDataSource) =
            src.getHospitalMapData().first().floors.first().rooms.first().name
        val initial = source()
        val original = name(initial)
        assertTrue(initial.refresh())
        assertNull(requested)
        assertEquals("Updated room", name(initial))

        val restarted = source()
        status = 304
        assertTrue(restarted.refresh())
        assertEquals("\"v1\"", requested)
        assertEquals("Updated room", name(restarted))
        // CRM renames do not change hospital.revision.
        status = 200
        first.put("name", "Second update")
        tag = "\"v2\""
        json = root.toString()
        assertTrue(restarted.refresh())
        val saved = file.readBytes()
        status = 0
        assertFalse(restarted.refresh())
        status = 200
        tag = "\"v3\""
        for (bad in listOf("{", json.replace("thap-b", "hoan-my"),
            JSONObject(json).also { it.getJSONArray("floors").remove(0) }.toString(),
            JSONObject(json).also {
                it.getJSONArray("floors").getJSONObject(0).getJSONObject("data")
                    .getJSONArray("next").getJSONArray(0).put(1, 999)
            }.toString())) {
            json = bad
            assertFalse(restarted.refresh())
            assertEquals("\"v2\"", requested)
            assertArrayEquals(saved, file.readBytes())
        }
        val offline = source().getHospitalMapData().first()
        assertEquals("Second update", offline.floors.first().rooms.first().name)
        val rooms = offline.floors.flatMap { it.rooms }
        val route = TwinRouter.route(offline.floors, rooms.single { it.code == "g-r19" }.id,
            rooms.single { it.code == "cd" }.id, null, null, AppLanguage.VIETNAMESE)
        assertEquals("B-stairs", route?.transfer?.link)
        file.writeText("truncated")
        assertEquals(original, name(source()))
    }
}

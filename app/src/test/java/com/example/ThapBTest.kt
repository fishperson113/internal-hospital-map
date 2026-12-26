package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.hospital.data.api.TwinRouter
import com.example.hospital.data.datasource.TwinMapDataSource
import com.example.hospital.presentation.util.AppLanguage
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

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
}

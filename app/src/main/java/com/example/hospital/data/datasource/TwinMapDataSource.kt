package com.example.hospital.data.datasource

import android.content.Context
import com.example.hospital.data.api.HospitalApiService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

class TwinMapDataSource(private val context: Context) : HospitalMapDataSource {
    override fun getHospitalMapData() = flow {
        val json = context.assets.open("building/thap-b.json").bufferedReader().use { it.readText() }
        emit(HospitalApiService().parseFloorsJson(json))
    }.flowOn(Dispatchers.IO)
}

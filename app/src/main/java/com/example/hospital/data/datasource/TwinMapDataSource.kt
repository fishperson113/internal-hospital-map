package com.example.hospital.data.datasource

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.example.hospital.data.api.HospitalApiService
import com.example.hospital.domain.model.HospitalMapData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** One instance per process. Keep the HTTP validator and the exact response together. */
class TwinMapDataSource(
    private val context: Context,
    private val api: HospitalApiService = HospitalApiService(),
    file: File = File(context.noBackupFilesDir, "thap-b-v1.json")
) : HospitalMapDataSource {
    private val disk = AtomicFile(file)
    private val loadLock = Mutex()
    private val syncLock = Mutex()
    private data class Snapshot(val json: String, val etag: String?, val map: HospitalMapData)
    private val latest = MutableStateFlow<Snapshot?>(null)

    private fun decode(body: String, etag: String?): Snapshot {
        val map = api.parseFloorsJson(body)
        validateTwin(map)
        return Snapshot(body, etag, map)
    }

    private suspend fun load(): Snapshot = latest.value ?: withContext(Dispatchers.IO) {
        loadLock.withLock {
            latest.value ?: run {
                val snapshot = try {
                    val saved = JSONObject(disk.readFully().toString(Charsets.UTF_8))
                    decode(saved.getString("body"), saved.optString("etag").takeIf { it.isNotBlank() })
                } catch (_: Exception) {
                    val bundled = context.assets.open("building/thap-b.json").bufferedReader().use { it.readText() }
                    decode(bundled, null)
                }
                latest.value = snapshot
                snapshot
            }
        }
    }

    override fun getHospitalMapData(): Flow<HospitalMapData> = flow {
        load()
        emitAll(latest.filterNotNull().map { it.map }.distinctUntilChanged())
    }

    /** Startup and routing never wait for this network call. A failed refresh leaves the last good file intact. */
    suspend fun refresh(): Boolean = withContext(Dispatchers.IO) {
        if (!syncLock.tryLock()) return@withContext true
        try {
            val before = load()
            val response = api.downloadFloors(before.etag) ?: return@withContext true
            if (response.body == before.json && response.etag == before.etag) return@withContext true
            val after = if (response.body == before.json) before.copy(etag = response.etag)
                        else decode(response.body, response.etag)
            val bytes = JSONObject().put("body", after.json).put("etag", after.etag)
                .toString().toByteArray()
            val stream = disk.startWrite()
            try {
                stream.write(bytes)
                disk.finishWrite(stream)
            } catch (e: Exception) {
                disk.failWrite(stream)
                throw e
            }
            // AtomicFile can log a failed rename without throwing.
            check(disk.readFully().contentEquals(bytes))
            latest.value = after
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TowerMap", "Keeping previous map: " + e.javaClass.simpleName)
            false
        } finally {
            syncLock.unlock()
        }
    }
}

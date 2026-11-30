package com.eddyizm.tempus.hub

import android.util.Log
import com.eddyizm.tempus.App
import com.eddyizm.tempus.subsonic.models.Child
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Turns Navidrome song ids from the hub into Tempus [Child] objects that the player can queue. */
object HubSongs {
    private const val TAG = "HubSongs"

    /** Blocking single lookup (call off the main thread). */
    @JvmStatic
    fun childBlocking(id: String): Child? = try {
        val resp = App.getSubsonicClientInstance(false).browsingClient.getSong(id).execute()
        resp.body()?.subsonicResponse?.song
    } catch (e: Exception) {
        Log.w(TAG, "getSong($id) failed: ${e.message}")
        null
    }

    /** Fetch many songs in parallel, keeping the input order and dropping the ones that fail. */
    suspend fun children(ids: List<String>): List<Child> = withContext(Dispatchers.IO) {
        val gate = Semaphore(6)
        coroutineScope {
            ids.distinct().map { id -> async { gate.withPermit { childBlocking(id) } } }.awaitAll().filterNotNull()
        }
    }

    @JvmStatic
    fun childrenBlocking(ids: List<String>): List<Child> = ids.distinct().mapNotNull { childBlocking(it) }

    /** Search the library directly (used by the in-app AI fallback when the hub is unreachable). */
    fun searchBlocking(query: String, count: Int = 10): List<Child> = try {
        App.getSubsonicClientInstance(false).searchingClient.search3(query, count, 0, 0, 0, 0, 0).execute()
            .body()?.subsonicResponse?.searchResult3?.songs ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }
}

package com.eddyizm.tempus.hub

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** "From YouTube Music" section of the search screen. */
class HubSearchViewModel(app: Application) : AndroidViewModel(app) {

    sealed class State {
        object Hidden : State()                      // hub not configured
        object Loading : State()
        data class Results(val rows: List<HubRow>) : State()
        data class Error(val message: String) : State()
    }

    private val _state = MutableLiveData<State>(State.Hidden)
    val state: LiveData<State> = _state

    private val _toast = MutableLiveData<String?>()
    val toast: LiveData<String?> = _toast

    private var searchJob: Job? = null
    private var pollJob: Job? = null
    private var rows: List<HubRow> = emptyList()

    fun search(query: String) {
        searchJob?.cancel()
        if (!HubConfig.isConfigured()) {
            _state.value = State.Hidden
            return
        }
        _state.value = State.Loading
        searchJob = viewModelScope.launch {
            try {
                val items = HubApi.searchCatalog(query).filter { it.type == "song" }
                publish(items.map { HubCatalogAdapter.fromCatalog(it) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = State.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun onAction(row: HubRow) {
        val item = row.catalog ?: return
        viewModelScope.launch {
            try {
                val d = if (row.state == "failed" && item.downloadId != null) {
                    HubApi.retryDownload(item.downloadId)
                } else {
                    HubApi.startDownload(item)
                }
                HubDownloadNotifier.watch(d.id)
                HubDownloadWorker.enqueue(getApplication())
                update(item.id, d)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _toast.value = e.message ?: "Download failed"
            }
        }
    }

    fun toastShown() {
        _toast.value = null
    }

    private fun publish(newRows: List<HubRow>) {
        rows = newRows
        _state.value = State.Results(newRows)
        if (newRows.any { it.isBusy() }) startPolling()
    }

    private fun update(videoId: String, d: HubDownload) {
        publish(rows.map { r ->
            if (r.catalog?.id == videoId) r.copy(
                state = d.status,
                detail = if (d.status == "failed") d.error else d.progress,
                catalog = r.catalog!!.copy(state = d.status, downloadId = d.id, ndSongId = d.ndSongId),
                download = d,
            ) else r
        })
    }

    /** While a shown song is downloading, refresh its state every few seconds. */
    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive && rows.any { it.isBusy() }) {
                delay(4_000)
                try {
                    val latest = HubApi.downloads().groupBy { it.videoId }.mapValues { (_, v) -> v.maxBy { it.id } }
                    var changed = false
                    val next = rows.map { r ->
                        val d = r.catalog?.let { latest[it.id] }
                        if (d != null && (d.status != r.state || d.progress != r.detail)) {
                            changed = true
                            r.copy(
                                state = d.status,
                                detail = if (d.status == "failed") d.error else d.progress,
                                catalog = r.catalog!!.copy(state = d.status, downloadId = d.id, ndSongId = d.ndSongId),
                                download = d,
                            )
                        } else r
                    }
                    if (changed) {
                        rows = next
                        _state.value = State.Results(next)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // hub briefly unreachable - keep trying
                }
            }
        }
    }
}

internal fun HubRow.isBusy() = state == "queued" || state == "downloading" || state == "scanning"

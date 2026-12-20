package com.eoslink.app.ui.gallery

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.eoslink.app.EosLinkApp
import com.eoslink.app.data.CcapiClient
import com.eoslink.app.data.CcapiException
import com.eoslink.app.data.ContentFilter
import com.eoslink.app.data.ContentItem
import com.eoslink.app.data.DirRef
import com.eoslink.app.data.MediaKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

data class GalleryUiState(
    val connected: Boolean = false,
    val cameraName: String = "",
    val batteryText: String = "",
    val dirs: List<DirRef> = emptyList(),
    val selectedDir: DirRef? = null,
    val items: List<ContentItem> = emptyList(),
    val filter: ContentFilter = ContentFilter.ALL,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val error: String? = null,
    val selected: Set<String> = emptySet(),
)

class GalleryViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as EosLinkApp
    private val repository = app.repository

    private val _ui = MutableStateFlow(GalleryUiState())
    val ui: StateFlow<GalleryUiState> = _ui.asStateFlow()

    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            repository.connection.collect { conn ->
                _ui.update {
                    it.copy(
                        connected = conn.connected,
                        cameraName = conn.device?.displayName.orEmpty(),
                        batteryText = conn.battery?.let { b -> "电量 ${b.levelText}" }.orEmpty(),
                    )
                }
                if (!conn.connected) {
                    loadJob?.cancel()
                    loadJob = null
                    _ui.value = GalleryUiState()
                } else if (_ui.value.dirs.isEmpty() && loadJob?.isActive != true) {
                    refresh(fromUser = false)
                }
            }
        }
    }

    fun visibleItems(state: GalleryUiState = _ui.value): List<ContentItem> {
        return when (state.filter) {
            ContentFilter.ALL -> state.items
            ContentFilter.PHOTO -> state.items.filter { it.mediaKind == MediaKind.PHOTO }
            ContentFilter.VIDEO -> state.items.filter { it.mediaKind == MediaKind.VIDEO }
        }
    }

    fun refresh(fromUser: Boolean) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val client = repository.client ?: return@launch
            _ui.update { it.copy(loading = true, refreshing = fromUser, error = null) }
            try {
                val dirs = withContext(Dispatchers.IO) { fetchAllDirectories(client) }
                val previous = _ui.value.selectedDir
                val target = previous?.let { p -> dirs.firstOrNull { it.locator == p.locator } } ?: dirs.lastOrNull()
                val keepSelection = target != null && previous?.locator == target.locator
                _ui.update {
                    it.copy(
                        dirs = dirs,
                        selectedDir = target,
                        selected = if (keepSelection) it.selected else emptySet(),
                    )
                }
                if (target == null) {
                    _ui.update { it.copy(items = emptyList(), loading = false, refreshing = false) }
                    return@launch
                }
                fetchItems(client, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, refreshing = false, error = errorMessage(e)) }
            }
        }
    }

    fun selectDir(dir: DirRef) {
        if (_ui.value.selectedDir?.locator == dir.locator) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val client = repository.client ?: return@launch
            _ui.update {
                it.copy(
                    selectedDir = dir,
                    items = emptyList(),
                    selected = emptySet(),
                    loading = true,
                    refreshing = false,
                    error = null,
                )
            }
            try {
                fetchItems(client, dir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, error = errorMessage(e)) }
            }
        }
    }

    fun setFilter(filter: ContentFilter) {
        if (_ui.value.filter == filter) return
        _ui.update { it.copy(filter = filter, selected = emptySet()) }
    }

    fun toggleSelection(item: ContentItem) {
        _ui.update { state ->
            val next = state.selected.toMutableSet()
            if (!next.remove(item.locator)) next.add(item.locator)
            state.copy(selected = next)
        }
    }

    fun selectAll(locators: List<String>) {
        _ui.update { it.copy(selected = it.selected + locators) }
    }

    fun clearSelection() {
        _ui.update { it.copy(selected = emptySet()) }
    }

    fun selectedItems(): List<ContentItem> {
        val state = _ui.value
        return state.items.filter { it.locator in state.selected }
    }

    fun consumeError() {
        _ui.update { it.copy(error = null) }
    }

    private suspend fun fetchAllDirectories(client: CcapiClient): List<DirRef> {
        val storages = client.listStorages()
        val dirs = ArrayList<DirRef>()
        var lastError: CcapiException? = null
        for (storage in storages) {
            try {
                dirs.addAll(client.listDirectories(storage))
            } catch (e: CcapiException) {
                if (e.kind == CcapiException.Kind.UNAUTHORIZED || e.kind == CcapiException.Kind.FORBIDDEN) throw e
                lastError = e
            }
        }
        if (dirs.isEmpty() && lastError != null && storages.size == 1) throw lastError
        return dirs
    }

    private suspend fun fetchItems(client: CcapiClient, dir: DirRef) {
        val totalPages = try {
            withContext(Dispatchers.IO) { client.getContentsNumber(dir).pageNumber }
        } catch (e: CcapiException) {
            if (e.kind == CcapiException.Kind.UNAUTHORIZED || e.kind == CcapiException.Kind.FORBIDDEN) throw e
            0
        }
        val seen = LinkedHashSet<String>()
        val accumulated = ArrayList<ContentItem>()
        var page = 1
        while (page <= 500) {
            coroutineContext.ensureActive()
            val pageItems = withContext(Dispatchers.IO) { client.listContentsPage(dir, page) }
            if (pageItems.isEmpty()) break
            var added = 0
            for (item in pageItems) {
                if (seen.add(item.locator)) {
                    accumulated.add(item)
                    added++
                }
            }
            val snapshot = accumulated.asReversed().toList()
            _ui.update { state ->
                val validSelection = state.selected.filter { loc -> loc in seen }.toSet()
                state.copy(items = snapshot, loading = false, selected = validSelection)
            }
            if (totalPages > 0 && page >= totalPages) break
            if (added == 0) break
            page++
        }
        _ui.update { it.copy(loading = false, refreshing = false) }
    }

    private fun errorMessage(e: Exception): String = when (e) {
        is CcapiException -> e.userMessage
        else -> e.message ?: "读取相机内容失败"
    }
}
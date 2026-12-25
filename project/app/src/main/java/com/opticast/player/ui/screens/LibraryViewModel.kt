package com.opticast.player.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opticast.player.data.AppContainer
import com.opticast.player.data.model.LibraryEntry
import com.opticast.player.data.model.LocalVideo
import com.opticast.player.data.repository.LibraryRepository
import com.opticast.player.domain.usecase.ClearMetadataUseCase
import com.opticast.player.domain.usecase.MatchMetadataUseCase
import com.opticast.player.domain.usecase.RefreshLibraryUseCase
import com.opticast.player.domain.usecase.SearchLibraryUseCase
import com.opticast.player.domain.usecase.SetWatchedUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ViewModel for library screen
 * - Single source of truth for library UI state
 * - Uses repository and use cases for testability
 * - Offline-first, survives rotation
 */
class LibraryViewModel(
    private val repository: LibraryRepository? = null
) : ViewModel() {

    data class UiState(
        val entries: List<LibraryEntry> = emptyList(),
        val matchingDone: Int = 0,
        val matchingTotal: Int = 0,
        val scannedOnce: Boolean = false,
        val fileScanError: String? = null,
        val checkingFiles: Boolean = false
    ) {
        val isMatching: Boolean get() = matchingTotal > 0 && matchingDone < matchingTotal
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState

    private val matchingInFlight = AtomicBoolean(false)
    private var cachedVideos: List<LocalVideo> = emptyList()

    // Domain UseCases - thin ViewModel, business logic in use cases, testable
    private val searchUseCase = repository?.let { SearchLibraryUseCase(it) }
    private val refreshUseCase = repository?.let { RefreshLibraryUseCase(it) }
    private val matchUseCase = MatchMetadataUseCase()
    private val clearMetadataUseCase = ClearMetadataUseCase()
    private val setWatchedUseCase = SetWatchedUseCase()

    init {
        viewModelScope.launch {
            merge(AppContainer.favorites.version, AppContainer.metadataStore.version)
                .collectLatest {
                    delay(350)
                    rebuild(rescan = cachedVideos.isEmpty())
                }
        }
        repository?.let { repo ->
            viewModelScope.launch {
                repo.entries.collect { entries ->
                    _uiState.update { it.copy(entries = entries, scannedOnce = true) }
                }
            }
        }
    }

    private var automaticScanKey: String? = null
    fun ensureStartupScan(apiKey: String, onlineMetadataLookup: Boolean) {
        val scanKey = "$apiKey|$onlineMetadataLookup"
        if (!needsAutomaticLibraryScan(automaticScanKey, scanKey)) return
        automaticScanKey = scanKey
        scan()
    }

    private val scanInFlight = AtomicBoolean(false)
    private val scanPending = AtomicBoolean(false)
    private val manualScanPending = MutableStateFlow(false)
    fun scan(manual: Boolean = false) {
        if (manual) manualScanPending.value = true
        if (!scanInFlight.compareAndSet(false, true)) {
            scanPending.set(true)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (!rebuild(rescan = true)) return@launch
                val manualRun = manualScanPending.getAndUpdate { false }
                autoMatch(_uiState.value.entries, manualRun)
                cachedVideos.forEach { video ->
                    if (!manualRun) com.opticast.player.data.PlaybackWorkBudget.awaitIdleOrPriority(manualScanPending)
                    AppContainer.metadataStore.get(video.id)?.let { metadata ->
                        AppContainer.offlineLibrary.prepare(video.id, metadata)
                    }
                }
                AppContainer.metadataStore.touch()
            } finally {
                scanInFlight.set(false)
                if (scanPending.getAndSet(false)) scan()
            }
        }
    }

    fun clearMetadata(videoId: Long) {
        // use use case, fallback to AppContainer for backward compat
        try {
            clearMetadataUseCase(videoId)
        } catch (_: Exception) {
            AppContainer.metadataStore.clear(videoId)
            AppContainer.detailCache.clear(videoId)
            AppContainer.posterCache.deleteForVideo(videoId)
        }
    }

    fun refreshArtwork(entry: LibraryEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            AppContainer.posterCache.forceRefresh(entry)
        }
    }

    fun setWatched(videoId: Long, durationMs: Long, watched: Boolean) {
        try {
            setWatchedUseCase(videoId, durationMs, watched)
        } catch (_: Exception) {
            AppContainer.playbackState.setWatched(videoId, watched, durationMs)
        }
    }

    fun recheckFiles() {
        if (!scanInFlight.compareAndSet(false, true)) return
        viewModelScope.launch {
            try { rebuild(rescan = true, prefetch = false) }
            finally { scanInFlight.set(false) }
        }
    }

    fun dismissMissing(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val missing = AppContainer.mediaScanner.inventory.missing().filter { it.id == id }
                purgeMissingData(missing)
            }
            result.onSuccess {
                _uiState.update { state -> state.copy(fileScanError = null) }
            }.onFailure {
                _uiState.update { state -> state.copy(fileScanError = "Could not clear saved data for this missing file. The remaining record was kept.") }
            }
        }
    }

    fun dismissAllMissing() {
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                purgeMissingData(AppContainer.mediaScanner.inventory.missing())
            }
            result.onSuccess {
                _uiState.update { state -> state.copy(fileScanError = null) }
            }.onFailure {
                _uiState.update { state -> state.copy(fileScanError = "Could not clear all missing-file data. Remaining records were kept.") }
            }
        }
    }

    private suspend fun purgeMissingData(videos: List<LocalVideo>) {
        if (videos.isEmpty()) return
        val ids = videos.map { it.id }.distinct()
        ids.forEach { id ->
            val metadata = AppContainer.metadataStore.get(id)
            val details = AppContainer.detailCache.get(id)
            val artworkUrls = buildList {
                metadata?.let {
                    add(com.opticast.player.data.remote.tmdbPosterUrl(it.posterPath))
                    add(com.opticast.player.data.remote.tmdbBackdropUrl(it.backdropPath))
                    add(com.opticast.player.data.remote.tmdbBackdropUrl(it.episodeStillPath))
                }
                details?.imageUrls()?.forEach { add(com.opticast.player.data.remote.tmdbImageUrl(it, "w185")) }
            }
            AppContainer.offlineArtwork.forget(artworkUrls)
            AppContainer.metadataStore.clearVideoData(id)
            AppContainer.playbackState.forget(id)
            AppContainer.favorites.remove(listOf(id))
            AppContainer.posterCache.deleteForVideo(id)
            AppContainer.detailCache.clear(id)
            AppContainer.thumbnails.deleteFor(id)
            AppContainer.frameArtwork.deleteFor(id)
            AppContainer.chapters.forget(id)
            AppContainer.libraryExtras.forgetVideo(id)
        }
        AppContainer.mediaScanner.inventory.forgetMissing(ids)
    }

    private suspend fun rebuild(rescan: Boolean, prefetch: Boolean = true): Boolean {
        val videos = if (rescan || cachedVideos.isEmpty()) {
            _uiState.update { it.copy(checkingFiles = true) }
            val result = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { AppContainer.mediaScanner.scan() } }
            _uiState.update { it.copy(checkingFiles = false) }
            if (result.isFailure) {
                _uiState.update { it.copy(fileScanError = "Unable to check video storage. Check video permission and reconnect storage, then retry. Saved records were kept.") }
                return false
            }
            result.getOrThrow().also { cachedVideos = it }
        } else cachedVideos
        kotlinx.coroutines.withContext(Dispatchers.IO) { AppContainer.renameSuggestions.inspect(videos) }
        val entries = videos.map { LibraryEntry(it, AppContainer.metadataStore.get(it.id)) }
        _uiState.update { it.copy(entries = entries, scannedOnce = true, fileScanError = null) }
        if (prefetch) viewModelScope.launch(Dispatchers.IO) {
            if (rescan) delay(900)
            val visibleEntries = if (entries.size > 60) entries.take(60) else entries
            AppContainer.posterCache.prefetch(visibleEntries)
        }
        return true
    }

    private suspend fun autoMatch(entries: List<LibraryEntry>, manual: Boolean) {
        if (!matchingInFlight.compareAndSet(false, true)) return
        try {
            val settings = AppContainer.settings.current()
            if (!AppContainer.isOnline()) return
            val hasSubtitleKeys = settings.openSubtitlesApiKey.isNotBlank() || settings.subdlApiKey.isNotBlank()
            val autoSubs = hasSubtitleKeys
            val subtitleFailures = java.util.concurrent.atomic.AtomicInteger(0)
            val matchedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val unmatched = if (settings.onlineMetadataLookup) entries.filter {
                AppContainer.offlineLibrary.needsMatch(it.video, it.metadata, settings.tmdbApiKey, manual)
            } else emptyList()
            if (unmatched.isEmpty() && !autoSubs) return
            _uiState.update { it.copy(matchingDone = 0, matchingTotal = unmatched.size) }

            if (unmatched.isNotEmpty()) unmatched.chunked(3).forEach { chunk ->
                if (!manual) com.opticast.player.data.PlaybackWorkBudget.awaitIdleOrPriority(manualScanPending)
                coroutineScope {
                    chunk.map { entry ->
                        async {
                            runCatching {
                                val metadata = AppContainer.offlineLibrary.match(entry.video, entry.metadata, manual)
                                if (metadata != null) {
                                    if (metadata != entry.metadata) {
                                        AppContainer.detailCache.clear(entry.video.id)
                                        AppContainer.metadataStore.save(entry.video.id, metadata)
                                    }
                                    if (autoSubs && subtitleFailures.get() < 2 &&
                                        AppContainer.metadataStore.subtitlesFor(entry.video.id).isEmpty()
                                    ) {
                                        runCatching {
                                            val results = AppContainer.subtitles.search(
                                                metadata = metadata,
                                                fallbackQuery = metadata.displayTitle,
                                                languages = settings.subtitleLanguages,
                                                season = metadata.seasonNumber,
                                                episode = metadata.episodeNumber
                                            )
                                            results.firstOrNull()?.let {
                                                AppContainer.subtitles.download(it, entry.video.id)
                                            }
                                        }.onFailure { subtitleFailures.incrementAndGet() }
                                    }
                                }
                            }
                            _uiState.update {
                                it.copy(matchingDone = matchedCount.incrementAndGet())
                            }
                        }
                    }.awaitAll()
                }
            }
            if (autoSubs && subtitleFailures.get() < 2) {
                val missingSubs = entries.filter { entry ->
                    entry.metadata != null &&
                        AppContainer.metadataStore.subtitlesFor(entry.video.id).isEmpty()
                }
                for (entry in missingSubs) {
                    if (!manual) com.opticast.player.data.PlaybackWorkBudget.awaitIdleOrPriority(manualScanPending)
                    if (subtitleFailures.get() >= 2) break
                    runCatching {
                        val md = entry.metadata ?: return@runCatching
                        val results = AppContainer.subtitles.search(
                            metadata = md,
                            fallbackQuery = md.displayTitle,
                            languages = settings.subtitleLanguages,
                            season = md.seasonNumber,
                            episode = md.episodeNumber
                        )
                        results.firstOrNull()?.let {
                            AppContainer.subtitles.download(it, entry.video.id)
                        }
                    }.onFailure { subtitleFailures.incrementAndGet() }
                }
            }
        } finally {
            _uiState.update { it.copy(matchingDone = 0, matchingTotal = 0) }
            matchingInFlight.set(false)
        }
    }
}

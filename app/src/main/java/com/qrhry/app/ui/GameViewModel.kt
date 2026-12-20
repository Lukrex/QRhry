package com.qrhry.app.ui

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.qrhry.app.data.GameRepository
import com.qrhry.app.data.local.GameDatabaseHelper
import com.qrhry.app.data.local.GameAssetStore
import com.qrhry.app.data.local.StationQrPdfService
import androidx.core.content.FileProvider
import com.qrhry.app.data.local.ImportedAsset
import com.qrhry.app.data.archive.GameArchiveImportPreview
import com.qrhry.app.data.archive.GameArchiveService
import com.qrhry.app.domain.Game
import com.qrhry.app.domain.CompletedSessionResult
import com.qrhry.app.domain.GameDraft
import com.qrhry.app.domain.GameRouteDraft
import com.qrhry.app.domain.GameDraftValidator
import com.qrhry.app.domain.GameSession
import com.qrhry.app.domain.GameSessionStatus
import com.qrhry.app.domain.StationTaskDraft
import com.qrhry.app.domain.TaskAnswer
import com.qrhry.app.domain.SessionProgress
import com.qrhry.app.domain.StationDraft
import com.qrhry.app.domain.StationQrLookup
import com.qrhry.app.domain.StationScanResult
import com.qrhry.app.domain.StationMedia
import com.qrhry.app.domain.StationMediaType
import com.qrhry.app.domain.TaskSubmissionResult
import com.qrhry.app.domain.TaskScoringMode
import com.qrhry.app.domain.UserMessageException
import com.qrhry.app.domain.UserMessageKey
import com.qrhry.app.domain.messageKeyOr
import com.qrhry.app.qr.QrPayloadParseResult
import com.qrhry.app.qr.StationQrPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class GameScreenState(
    val games: List<Game> = emptyList(),
    val catalogImportedPublicationIds: Set<String> = emptySet(),
    val activeSessions: Map<Long, GameSession> = emptyMap(),
    val completedSessions: List<CompletedSessionResult> = emptyList(),
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val isLoadingSession: Boolean = false,
    val error: UserMessageKey? = null,
    val savedGameId: Long? = null,
    val route: GameScreenRoute = GameScreenRoute.HOME,
    val settingsReturnRoute: GameScreenRoute = GameScreenRoute.HOME,
    val qrScanStatus: QrScanStatus = QrScanStatus.READY,
    val isLookingUpStation: Boolean = false,
    val selectedStation: StationQrLookup? = null,
    val sessionProgress: SessionProgress? = null,
    val stationScanResult: StationScanResult? = null,
    val scannerSessionId: Long? = null,
    val scannerReturnRoute: GameScreenRoute = GameScreenRoute.CREATE,
    val editingStation: com.qrhry.app.domain.Station? = null,
    val routeEditingGame: Game? = null,
    val isSavingRoute: Boolean = false,
    val isSavingStation: Boolean = false,
    val isSavingTaskAnswer: Boolean = false,
    val taskSkippedFeedback: Boolean = false,
    val taskTimeoutFeedback: Boolean = false,
    val archivePreview: GameArchiveImportPreview? = null,
    val archiveReturnRoute: GameScreenRoute = GameScreenRoute.PLAY_LIST,
    val isProcessingArchive: Boolean = false,
    val archiveSuccess: ArchiveUiSuccess? = null,
    val printablePdfUri: Uri? = null,
    val testReturnRoute: GameScreenRoute = GameScreenRoute.CREATE
)

enum class ArchiveUiSuccess {
    EXPORTED,
    IMPORTED
}

enum class GameScreenRoute {
    HOME,
    SETTINGS,
    CREATE,
    EDIT_STATION,
    EDIT_ROUTE,
    PLAY_LIST,
    PLAY_SESSION,
    SCANNER,
    STATION,
    CATALOG
}

enum class QrScanStatus {
    READY,
    MALFORMED,
    UNKNOWN,
    SCANNER_ERROR
}

class GameViewModel(application: Application) : AndroidViewModel(application) {
    private val taskAnswerMutex = Mutex()
    private val repository = GameRepository(GameDatabaseHelper(application))
    private val assetStore = GameAssetStore(application.filesDir)
    private val stationQrPdfService = StationQrPdfService(application)
    private val archiveService = GameArchiveService(
        contentResolver = application.contentResolver,
        cacheDirectory = application.cacheDir,
        repository = repository,
        assetStore = assetStore
    )
    private val mutableState = MutableStateFlow(GameScreenState())
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    archiveService.cleanupOrphanedImports()
                    assetStore.cleanupOrphanedGameDirectories(repository.getAllGames().map { it.gameUuid }.toSet())
                }
            }
            refreshGames()
        }
    }

    fun exportGameArchive(gameId: Long, destination: Uri) {
        if (mutableState.value.isProcessingArchive) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isProcessingArchive = true, error = null, archiveSuccess = null)
            try {
                withContext(Dispatchers.IO) { archiveService.exportGameToUri(gameId, destination) }
                mutableState.value = mutableState.value.copy(
                    isProcessingArchive = false,
                    archiveSuccess = ArchiveUiSuccess.EXPORTED
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isProcessingArchive = false,
                    error = exception.messageKeyOr(UserMessageKey.ARCHIVE_EXPORT_FAILED),
                    archiveSuccess = null
                )
            }
        }
    }

    fun inspectGameArchive(source: Uri) {
        if (mutableState.value.isProcessingArchive) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isProcessingArchive = true, error = null, archiveSuccess = null)
            try {
                val preview = withContext(Dispatchers.IO) { archiveService.inspectImport(source) }
                mutableState.value = mutableState.value.copy(
                    archivePreview = preview,
                    archiveReturnRoute = if (mutableState.value.route == GameScreenRoute.CATALOG) {
                        GameScreenRoute.CATALOG
                    } else GameScreenRoute.PLAY_LIST,
                    isProcessingArchive = false
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    archivePreview = null,
                    isProcessingArchive = false,
                    error = exception.messageKeyOr(UserMessageKey.ARCHIVE_INVALID)
                )
            } finally {
                runCatching {
                    getApplication<Application>().contentResolver.releasePersistableUriPermission(
                        source,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
        }
    }

    fun cancelGameArchiveImport() {
        val preview = mutableState.value.archivePreview ?: return
        mutableState.value = mutableState.value.copy(archivePreview = null)
        viewModelScope.launch(Dispatchers.IO) { archiveService.cancelImport(preview.token) }
    }

    fun confirmGameArchiveImport() {
        val preview = mutableState.value.archivePreview ?: return
        if (mutableState.value.isProcessingArchive) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isProcessingArchive = true, error = null, archiveSuccess = null)
            try {
                val game = withContext(Dispatchers.IO) { archiveService.confirmImport(preview.token) }
                mutableState.value = mutableState.value.copy(
                    archivePreview = null,
                    isProcessingArchive = false,
                    savedGameId = game.id,
                    archiveSuccess = ArchiveUiSuccess.IMPORTED,
                    route = mutableState.value.archiveReturnRoute
                )
                refreshGames()
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    archivePreview = null,
                    isProcessingArchive = false,
                    error = exception.messageKeyOr(UserMessageKey.ARCHIVE_IMPORT_FAILED),
                    archiveSuccess = null
                )
            }
        }
    }

    fun createGame(
        title: String,
        stations: List<StationDraft>,
        mediaByStation: List<Pair<Uri?, Uri?>> = emptyList(),
        scoringMode: TaskScoringMode = TaskScoringMode.EVENTUAL_CORRECT
    ) {
        val draft = GameDraft(title, stations, scoringMode)
        GameDraftValidator.validationError(draft)?.let { messageKey ->
            mutableState.value = mutableState.value.copy(error = messageKey)
            return
        }
        if (mutableState.value.isSaving) return

        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isSaving = true, error = null)
            try {
                val imported = mutableListOf<Pair<Long, ImportedAsset>>()
                val (createdGameId, games) = withContext(Dispatchers.IO) {
                    val created = repository.createGame(draft)
                    try {
                        created.stations.forEachIndexed { index, station ->
                            val mediaUris = mediaByStation.getOrNull(index) ?: (null to null)
                            mediaUris.first?.let { uri ->
                                imported += station.id to stageAndPromote(
                                    uri,
                                    created.gameUuid,
                                    StationMediaType.IMAGE
                                )
                            }
                            mediaUris.second?.let { uri ->
                                imported += station.id to stageAndPromote(
                                    uri,
                                    created.gameUuid,
                                    StationMediaType.AUDIO
                                )
                            }
                        }
                        val oldAssets = repository.replaceGameStationMedia(
                            imported.map { (stationId, asset) -> stationId to asset.toMedia(stationId) }
                        )
                        oldAssets.forEach { assetStore.delete(created.gameUuid, it.relativePath) }
                        created.id to repository.getAllGames().map(::hydrateGame)
                    } catch (exception: Exception) {
                        imported.forEach { (_, asset) -> assetStore.discard(asset) }
                        throw exception
                    }
                }
                mutableState.value = mutableState.value.copy(
                    games = games,
                    isSaving = false,
                    savedGameId = createdGameId
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isSaving = false,
                    error = exception.messageKeyOr(UserMessageKey.GAME_SAVE_FAILED)
                )
            }
        }
    }

    fun updateGameScoringMode(gameId: Long, scoringMode: TaskScoringMode) {
        viewModelScope.launch {
            try {
                val games = withContext(Dispatchers.IO) {
                    repository.updateGameScoringMode(gameId, scoringMode)
                    repository.getAllGames().map(::hydrateGame)
                }
                mutableState.value = mutableState.value.copy(games = games, error = null)
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    error = exception.messageKeyOr(UserMessageKey.GENERIC_ERROR)
                )
            }
        }
    }

    fun editStation(station: com.qrhry.app.domain.Station) {
        mutableState.value = mutableState.value.copy(
            editingStation = hydrateStation(station),
            route = GameScreenRoute.EDIT_STATION,
            error = null
        )
    }

    fun editGameRoute(game: Game) {
        mutableState.value = mutableState.value.copy(
            routeEditingGame = game,
            route = GameScreenRoute.EDIT_ROUTE,
            error = null
        )
    }

    fun cancelGameRouteEdit() {
        mutableState.value = mutableState.value.copy(
            routeEditingGame = null,
            route = GameScreenRoute.CREATE,
            error = null
        )
    }

    fun saveGameRoute(gameId: Long, route: GameRouteDraft) {
        if (mutableState.value.isSavingRoute) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isSavingRoute = true, error = null)
            try {
                val games = withContext(Dispatchers.IO) {
                    repository.updateGameRoute(gameId, route)
                    repository.getAllGames().map(::hydrateGame)
                }
                mutableState.value = mutableState.value.copy(
                    games = games,
                    routeEditingGame = null,
                    route = GameScreenRoute.CREATE,
                    isSavingRoute = false,
                    error = null
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isSavingRoute = false,
                    error = exception.messageKeyOr(UserMessageKey.GENERIC_ERROR)
                )
            }
        }
    }

    fun removeSavedGame(game: Game) {
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(error = null)
            try {
                withContext(Dispatchers.IO) {
                    repository.removeSavedGame(game.id)
                }
                refreshGames()
                try {
                    withContext(Dispatchers.IO) {
                        assetStore.deleteGameDirectory(game.gameUuid)
                    }
                } catch (_: Exception) {}
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy (error = exception.messageKeyOr(UserMessageKey.GAME_REMOVE_FAILED))
            }
        }
    }


    fun cancelStationEdit() {
        mutableState.value = mutableState.value.copy(
            editingStation = null,
            route = GameScreenRoute.CREATE,
            error = null
        )
    }

    fun saveStationContent(
        stationId: Long,
        title: String,
        bodyText: String,
        imageUri: Uri?,
        audioUri: Uri?,
        tasks: List<StationTaskDraft>
    ) {
        if (mutableState.value.isSavingStation) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isSavingStation = true, error = null)
            val promoted = mutableListOf<ImportedAsset>()
            try {
                val result = withContext(Dispatchers.IO) {
                    val gameUuid = repository.getGameUuidForStation(stationId)
                        ?: throw UserMessageException(UserMessageKey.STATION_UNAVAILABLE)
                    val image = imageUri?.let {
                        stageAndPromote(it, gameUuid, StationMediaType.IMAGE).also(promoted::add)
                    }
                    val audio = audioUri?.let {
                        stageAndPromote(it, gameUuid, StationMediaType.AUDIO).also(promoted::add)
                    }
                    val replaced = repository.updateStationContent(
                        stationId,
                        title,
                        bodyText,
                        listOfNotNull(image?.toMedia(stationId), audio?.toMedia(stationId)),
                        tasks
                    ) ?: run {
                        throw UserMessageException(UserMessageKey.STATION_UNAVAILABLE)
                    }
                    replaced.forEach { assetStore.delete(gameUuid, it.relativePath) }
                    repository.getAllGames().map(::hydrateGame)
                }
                mutableState.value = mutableState.value.copy(
                    games = result,
                    editingStation = null,
                    isSavingStation = false,
                    route = GameScreenRoute.CREATE
                )
            } catch (exception: Exception) {
                withContext(Dispatchers.IO) { promoted.forEach(assetStore::discard) }
                mutableState.value = mutableState.value.copy(
                    isSavingStation = false,
                    error = exception.messageKeyOr(UserMessageKey.STATION_SAVE_FAILED)
                )
            }
        }
    }

    fun removeStationMedia(stationId: Long, mediaType: StationMediaType) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val gameUuid = repository.getGameUuidForStation(stationId) ?: return@withContext
                    repository.removeStationMedia(stationId, mediaType)?.let {
                        assetStore.delete(gameUuid, it.relativePath)
                    }
                    repository.getAllGames().map(::hydrateGame)
                }
                val station = mutableState.value.editingStation
                if (station?.id == stationId) {
                    val refreshed = withContext(Dispatchers.IO) { repository.getGame(station.gameId) }
                        ?.stations?.firstOrNull { it.id == stationId }
                    mutableState.value = mutableState.value.copy(editingStation = refreshed)
                }
                refreshGames()
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(error = exception.messageKeyOr(UserMessageKey.GENERIC_ERROR))
            }
        }
    }

    fun savePendingTaskAnswer(taskId: String, answer: TaskAnswer) {
        val sessionId = mutableState.value.sessionProgress?.session?.id ?: return
        viewModelScope.launch {
            try {
                val progress = taskAnswerMutex.withLock {
                    withContext(Dispatchers.IO) { repository.savePendingTaskAnswer(sessionId, taskId, answer) }
                }
                mutableState.value = mutableState.value.copy(
                    sessionProgress = hydrateProgress(progress),
                    taskSkippedFeedback = false,
                    error = null
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    error = exception.messageKeyOr(UserMessageKey.ANSWER_SELECT_FAILED)
                )
            }
        }
    }

    fun activateTaskTimer(taskId: String, activatedAtMillis: Long) {
        val sessionId = mutableState.value.sessionProgress?.session?.id ?: return
        viewModelScope.launch {
            try {
                val progress = withContext(Dispatchers.IO) {
                    repository.activateTaskTimer(sessionId, taskId, activatedAtMillis)
                    repository.getSessionProgress(sessionId)
                }
                if (progress != null) mutableState.value = mutableState.value.copy(sessionProgress = hydrateProgress(progress))
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(error = exception.messageKeyOr(UserMessageKey.GENERIC_ERROR))
            }
        }
    }

    fun timeoutTask(taskId: String) {
        val sessionId = mutableState.value.sessionProgress?.session?.id ?: return
        if (mutableState.value.isSavingTaskAnswer) return
        viewModelScope.launch {
            try {
                val progress = taskAnswerMutex.withLock {
                    withContext(Dispatchers.IO) { repository.timeoutTask(sessionId, taskId) }
                }
                if (progress != null) mutableState.value = mutableState.value.copy(
                    sessionProgress = hydrateProgress(progress), taskSkippedFeedback = false, taskTimeoutFeedback = true,
                    isSavingTaskAnswer = false, error = null
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(error = exception.messageKeyOr(UserMessageKey.ANSWER_SUBMIT_FAILED))
            }
        }
    }

    fun submitTaskAnswer(taskId: String, latestAnswer: TaskAnswer? = null) {
        val sessionId = mutableState.value.sessionProgress?.session?.id ?: return
        if (mutableState.value.isSavingTaskAnswer) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isSavingTaskAnswer = true, error = null)
            try {
                when (val result = taskAnswerMutex.withLock {
                    withContext(Dispatchers.IO) {
                        if (latestAnswer != null) repository.savePendingTaskAnswer(sessionId, taskId, latestAnswer)
                        repository.submitTaskAttempt(sessionId, taskId)
                    }
                }) {
                    is TaskSubmissionResult.Submitted -> mutableState.value = mutableState.value.copy(
                        sessionProgress = hydrateProgress(result.progress),
                        taskSkippedFeedback = false,
                        taskTimeoutFeedback = false,
                        isSavingTaskAnswer = false
                    )
                    is TaskSubmissionResult.TimedOut -> mutableState.value = mutableState.value.copy(
                        sessionProgress = hydrateProgress(result.progress), taskSkippedFeedback = false, taskTimeoutFeedback = true,
                        isSavingTaskAnswer = false, error = null
                    )
                    TaskSubmissionResult.NoPendingSelection -> throw UserMessageException(UserMessageKey.SELECT_ANSWER_FIRST)
                    TaskSubmissionResult.TaskAlreadyCompleted -> throw UserMessageException(UserMessageKey.TASK_ALREADY_COMPLETED)
                    TaskSubmissionResult.TaskUnavailable -> throw UserMessageException(UserMessageKey.TASK_NOT_CURRENT)
                    TaskSubmissionResult.SessionUnavailable -> throw UserMessageException(UserMessageKey.SESSION_UNAVAILABLE)
                }
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isSavingTaskAnswer = false,
                    error = exception.messageKeyOr(UserMessageKey.ANSWER_SUBMIT_FAILED)
                )
            }
        }
    }

    fun continueTaskAfterWrongAnswer(taskId: String) {
        val sessionId = mutableState.value.sessionProgress?.session?.id ?: return
        if (mutableState.value.isSavingTaskAnswer) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isSavingTaskAnswer = true, error = null)
            try {
                val progress = withContext(Dispatchers.IO) {
                    repository.continueTaskAfterWrongAnswer(sessionId, taskId)
                }
                val expiredDuringContinue = mutableState.value.sessionProgress?.taskProgress
                    ?.firstOrNull { it.task.id == taskId }?.deadlineAt?.let { it <= System.currentTimeMillis() } == true
                mutableState.value = mutableState.value.copy(
                    sessionProgress = hydrateProgress(progress),
                    taskSkippedFeedback = !expiredDuringContinue,
                    taskTimeoutFeedback = expiredDuringContinue,
                    isSavingTaskAnswer = false
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isSavingTaskAnswer = false,
                    error = exception.messageKeyOr(UserMessageKey.TASK_CONTINUE_UNAVAILABLE)
                )
            }
        }
    }

    private fun stageAndPromote(
        uri: Uri,
        gameUuid: String,
        mediaType: StationMediaType
    ): ImportedAsset {
        val imported = assetStore.stageImport(
            getApplication<Application>().contentResolver,
            uri,
            gameUuid,
            mediaType,
            queryDisplayName(getApplication<Application>().contentResolver, uri)
        )
        assetStore.promote(imported)
        return imported
    }

    private fun ImportedAsset.toMedia(stationId: Long) = StationMedia(
        id = mediaId,
        stationId = stationId,
        mediaType = if (mimeType.startsWith("image/")) StationMediaType.IMAGE else StationMediaType.AUDIO,
        relativePath = relativePath,
        mimeType = mimeType,
        originalFilename = originalFilename,
        checksum = checksum,
        byteSize = byteSize,
        displayOrder = 0
    )

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun hydrateGame(game: Game): Game = game.copy(
        stations = game.stations.map(::hydrateStation)
    )

    private fun hydrateProgress(progress: SessionProgress): SessionProgress {
        val stations = progress.stations.map(::hydrateStation)
        val nextStation = stations.firstOrNull { it.id == progress.nextStation?.id }
        val currentStation = stations.firstOrNull { it.id == progress.currentStation?.id }
        val taskProgress = progress.taskProgress.map { taskState ->
            val task = currentStation?.tasks?.firstOrNull { it.id == taskState.task.id } ?: taskState.task
            taskState.copy(task = task)
        }
        return progress.copy(
            stations = stations,
            nextStation = nextStation,
            currentStation = currentStation,
            taskProgress = taskProgress
        )
    }

    private fun hydrateScanResult(result: StationScanResult): StationScanResult = when (result) {
        is StationScanResult.Accepted -> result.copy(
            station = hydrateStation(result.station),
            progress = hydrateProgress(result.progress)
        )
        is StationScanResult.AlreadyVisited -> result.copy(
            station = hydrateStation(result.station),
            progress = hydrateProgress(result.progress)
        )
        is StationScanResult.WrongGame -> result.copy(station = hydrateStation(result.station))
        is StationScanResult.OutOfOrder -> result.copy(
            expectedStation = hydrateStation(result.expectedStation),
            scannedStation = hydrateStation(result.scannedStation)
        )
        StationScanResult.UnknownQr,
        StationScanResult.SessionCompleted,
        StationScanResult.SessionUnavailable -> result
    }

    private fun hydrateStation(station: com.qrhry.app.domain.Station) = station.copy(
        media = station.media.map { media ->
            val gameUuid = repository.getGameUuidForStation(station.id)
            val file = gameUuid?.let { runCatching { assetStore.resolve(it, media.relativePath) }.getOrNull() }
            media.copy(localPath = file?.absolutePath, isAvailable = file?.isFile == true)
        }
    )


    fun refreshGames() {
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isLoading = true, error = null)
            try {
                val data = withContext(Dispatchers.IO) {
                    Triple(
                        Triple(repository.getAllGames().map(::hydrateGame), repository.getActiveSessions().associateBy { it.gameId }, repository.getCompletedSessionResults()),
                        repository.getCatalogImportIds(),
                        Unit
                    )
                }
                val (games, activeSessions, completedSessions) = data.first
                val importedIds = data.second
                mutableState.value = mutableState.value.copy(
                    games = games,
                    activeSessions = activeSessions,
                    completedSessions = completedSessions,
                    catalogImportedPublicationIds = importedIds,
                    isLoading = false
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isLoading = false,
                    error = exception.messageKeyOr(UserMessageKey.GAMES_LOAD_FAILED)
                )
            }
        }
    }

    fun openScanner() {
        mutableState.value = mutableState.value.copy(
            route = GameScreenRoute.SCANNER,
            qrScanStatus = QrScanStatus.READY,
            selectedStation = null,
            scannerSessionId = null,
            scannerReturnRoute = GameScreenRoute.CREATE,
            stationScanResult = null
        )
    }

    fun openCreate() {
        mutableState.value = mutableState.value.copy(route = GameScreenRoute.CREATE)
    }

    fun openSettings() {
        mutableState.value = mutableState.value.copy(
            settingsReturnRoute = mutableState.value.route,
            route = GameScreenRoute.SETTINGS
        )
    }

    fun openCatalog() {
        mutableState.value = mutableState.value.copy(route = GameScreenRoute.CATALOG)
    }

    suspend fun createCatalogArchive(gameId: Long): java.io.File = withContext(Dispatchers.IO) {
        val archive = java.io.File(getApplication<Application>().cacheDir, "publish-${java.util.UUID.randomUUID()}.qrhry")
        archiveService.exportGameToFile(gameId, archive)
        archive
    }

    suspend fun inspectCatalogArchive(file: java.io.File, publicationId: String, revisionId: String): Boolean {
        if (mutableState.value.isProcessingArchive) return false
        mutableState.value = mutableState.value.copy(isProcessingArchive = true, error = null, archiveSuccess = null)
        return try {
            val preview = withContext(Dispatchers.IO) { archiveService.inspectCatalogImport(file, publicationId, revisionId) }
            mutableState.value = mutableState.value.copy(
                archivePreview = preview,
                archiveReturnRoute = GameScreenRoute.CATALOG,
                isProcessingArchive = false
            )
            true
        } catch (exception: Exception) {
            mutableState.value = mutableState.value.copy(isProcessingArchive = false, error = exception.messageKeyOr(UserMessageKey.ARCHIVE_INVALID))
            false
        }
    }

    fun openPlayList() {
        mutableState.value = mutableState.value.copy(route = GameScreenRoute.PLAY_LIST)
        refreshGames()
    }

    fun startOrResumeSession(gameId: Long) {
        if (mutableState.value.isLoadingSession) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isLoadingSession = true, error = null)
            try {
                val progress = withContext(Dispatchers.IO) {
                    hydrateProgress(repository.startOrResumeSession(gameId))
                }
                val sessions = withContext(Dispatchers.IO) {
                    repository.getActiveSessions().associateBy { it.gameId }
                }
                mutableState.value = mutableState.value.copy(
                    route = GameScreenRoute.PLAY_SESSION,
                    sessionProgress = progress,
                    stationScanResult = null,
                    taskSkippedFeedback = false,
                    taskTimeoutFeedback = false,
                    activeSessions = sessions,
                    isLoadingSession = false
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isLoadingSession = false,
                    error = exception.messageKeyOr(UserMessageKey.SESSION_START_FAILED)
                )
            }
        }
    }

    fun startTestGame(gameId: Long) {
        if (mutableState.value.isLoadingSession) return
        val current = mutableState.value
        val returnRoute = current.sessionProgress?.session?.takeIf { it.isTest }?.let { current.testReturnRoute }
            ?: current.route
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isLoadingSession = true, error = null)
            try {
                val progress = withContext(Dispatchers.IO) { hydrateProgress(repository.startTestSession(gameId)) }
                mutableState.value = mutableState.value.copy(
                    route = GameScreenRoute.PLAY_SESSION, sessionProgress = progress,
                    stationScanResult = null, taskSkippedFeedback = false, taskTimeoutFeedback = false,
                    testReturnRoute = returnRoute, isLoadingSession = false
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(isLoadingSession = false, error = exception.messageKeyOr(UserMessageKey.SESSION_START_FAILED))
            }
        }
    }

    fun advanceTestRoute() {
        val sessionId = mutableState.value.sessionProgress?.session?.takeIf { it.isTest && it.status == GameSessionStatus.IN_PROGRESS }?.id ?: return
        viewModelScope.launch {
            try {
                val nextToken = withContext(Dispatchers.IO) { repository.getTestNextStationToken(sessionId) }
                if (nextToken == null) {
                    val latest = withContext(Dispatchers.IO) {
                        repository.getSessionProgress(sessionId)?.let(::hydrateProgress)
                    }
                    if (latest != null) mutableState.value = mutableState.value.copy(sessionProgress = latest)
                } else {
                    val hydratedResult = withContext(Dispatchers.IO) {
                        hydrateScanResult(repository.recordStationScan(sessionId, nextToken))
                    }
                    val progress = when (hydratedResult) {
                        is StationScanResult.Accepted -> hydratedResult.progress
                        is StationScanResult.AlreadyVisited -> hydratedResult.progress
                        else -> return@launch
                    }
                    mutableState.value = mutableState.value.copy(sessionProgress = progress, stationScanResult = hydratedResult)
                }
            } catch (_: Exception) { mutableState.value = mutableState.value.copy(error = UserMessageKey.SESSION_START_FAILED) }
        }
    }

    fun restartTestGame() {
        val gameId = mutableState.value.sessionProgress?.session?.takeIf { it.isTest }?.gameId ?: return
        startTestGame(gameId)
    }

    fun printGameQrCodes(gameId: Long) {
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val game = repository.getGame(gameId) ?: throw UserMessageException(UserMessageKey.GAME_UNAVAILABLE)
                    stationQrPdfService.create(game)
                }
                val uri = FileProvider.getUriForFile(getApplication(), "${getApplication<Application>().packageName}.fileprovider", file)
                mutableState.value = mutableState.value.copy(printablePdfUri = uri)
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(error = exception.messageKeyOr(UserMessageKey.GENERIC_ERROR))
            }
        }
    }

    fun clearPrintablePdfUri() { mutableState.value = mutableState.value.copy(printablePdfUri = null) }

    fun openCompletedSession(sessionId: Long) {
        if (mutableState.value.isLoadingSession) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(isLoadingSession = true, error = null)
            try {
                val progress = withContext(Dispatchers.IO) {
                    repository.getSessionProgress(sessionId)
                        ?.takeIf { it.session.status == GameSessionStatus.COMPLETED }
                        ?.let(::hydrateProgress)
                        ?: throw UserMessageException(UserMessageKey.SESSION_UNAVAILABLE)
                }
                mutableState.value = mutableState.value.copy(
                    route = GameScreenRoute.PLAY_SESSION,
                    sessionProgress = progress,
                    stationScanResult = null,
                    taskSkippedFeedback = false,
                    taskTimeoutFeedback = false,
                    isLoadingSession = false
                )
            } catch (exception: Exception) {
                mutableState.value = mutableState.value.copy(
                    isLoadingSession = false,
                    error = exception.messageKeyOr(UserMessageKey.SESSION_START_FAILED)
                )
            }
        }
    }

    fun openSessionScanner() {
        val session = mutableState.value.sessionProgress?.session ?: return
        if (session.status != GameSessionStatus.IN_PROGRESS) return
        mutableState.value = mutableState.value.copy(
            route = GameScreenRoute.SCANNER,
            scannerSessionId = session.id,
            scannerReturnRoute = GameScreenRoute.PLAY_SESSION,
            qrScanStatus = QrScanStatus.READY,
            stationScanResult = null,
            error = null
        )
    }

    fun processQrPayload(payload: String?) {
        when (val parsed = StationQrPayload.parse(payload)) {
            QrPayloadParseResult.Malformed -> {
                mutableState.value = mutableState.value.copy(
                    route = GameScreenRoute.SCANNER,
                    qrScanStatus = QrScanStatus.MALFORMED,
                    isLookingUpStation = false
                )
            }
            is QrPayloadParseResult.Valid -> viewModelScope.launch {
                mutableState.value = mutableState.value.copy(isLookingUpStation = true)
                try {
                    val currentState = mutableState.value
                    val sessionId = currentState.scannerSessionId
                    if (sessionId != null) {
                        val result = withContext(Dispatchers.IO) {
                            hydrateScanResult(repository.recordStationScan(sessionId, parsed.stationToken))
                        }
                        val progress = when (result) {
                            is StationScanResult.Accepted -> result.progress
                            is StationScanResult.AlreadyVisited -> result.progress
                            else -> currentState.sessionProgress
                        }
                        mutableState.value = mutableState.value.copy(
                            route = if (result is StationScanResult.Accepted) {
                                GameScreenRoute.PLAY_SESSION
                            } else {
                                GameScreenRoute.SCANNER
                            },
                            sessionProgress = progress,
                            stationScanResult = result,
                            taskSkippedFeedback = false,
                            taskTimeoutFeedback = false,
                            isLookingUpStation = false
                        )
                        refreshGames()
                        return@launch
                    }

                    val station = withContext(Dispatchers.IO) {
                        repository.findStationByQrToken(parsed.stationToken)?.let { lookup ->
                            val media = repository.getGame(lookup.station.gameId)
                                ?.stations?.firstOrNull { it.id == lookup.station.id }?.media.orEmpty()
                            lookup.copy(station = hydrateStation(lookup.station.copy(media = media)))
                        }
                    }
                    mutableState.value = if (station == null) {
                        mutableState.value.copy(
                            qrScanStatus = QrScanStatus.UNKNOWN,
                            isLookingUpStation = false
                        )
                    } else {
                        mutableState.value.copy(
                            route = GameScreenRoute.STATION,
                            selectedStation = station,
                            isLookingUpStation = false
                        )
                    }
                } catch (exception: Exception) {
                    mutableState.value = mutableState.value.copy(
                        qrScanStatus = QrScanStatus.SCANNER_ERROR,
                        isLookingUpStation = false,
                        error = UserMessageKey.SCANNER_LOOKUP_FAILED
                    )
                }
            }
        }
    }

    fun onQrScannerError() {
        mutableState.value = mutableState.value.copy(
            qrScanStatus = QrScanStatus.SCANNER_ERROR,
            isLookingUpStation = false
        )
    }

    fun onQrScanCancelled() {
        mutableState.value = mutableState.value.copy(
            qrScanStatus = QrScanStatus.READY,
            isLookingUpStation = false
        )
    }

    fun navigateBack() {
        val returningFromPlaySession = mutableState.value.route == GameScreenRoute.PLAY_SESSION
        mutableState.value = when (mutableState.value.route) {
            GameScreenRoute.HOME -> mutableState.value
            GameScreenRoute.SETTINGS -> mutableState.value.copy(route = mutableState.value.settingsReturnRoute)
            GameScreenRoute.CATALOG -> mutableState.value.copy(route = GameScreenRoute.HOME)
            GameScreenRoute.CREATE, GameScreenRoute.EDIT_STATION, GameScreenRoute.EDIT_ROUTE, GameScreenRoute.PLAY_LIST -> mutableState.value.copy(
                route = GameScreenRoute.HOME
            )
            GameScreenRoute.PLAY_SESSION -> mutableState.value.copy(
                route = if (mutableState.value.sessionProgress?.session?.isTest == true) mutableState.value.testReturnRoute else GameScreenRoute.PLAY_LIST,
                stationScanResult = null
            )
            GameScreenRoute.SCANNER -> mutableState.value.copy(
                route = mutableState.value.scannerReturnRoute,
                scannerSessionId = null
            )
            GameScreenRoute.STATION -> mutableState.value.copy(route = GameScreenRoute.SCANNER)
        }
        if (returningFromPlaySession) refreshGames()
    }

}

package com.qrhry.app.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.qrhry.app.data.local.GameDatabaseHelper
import com.qrhry.app.domain.Game
import com.qrhry.app.domain.GameDraft
import com.qrhry.app.domain.GameDraftValidator
import com.qrhry.app.domain.GameProgressionMode
import com.qrhry.app.domain.GameRoute
import com.qrhry.app.domain.GameRouteDraft
import com.qrhry.app.domain.GameRouteValidator
import com.qrhry.app.domain.MultipleChoiceTask
import com.qrhry.app.domain.MultipleChoiceTaskDraft
import com.qrhry.app.domain.ShortTextTask
import com.qrhry.app.domain.ShortTextTaskDraft
import com.qrhry.app.domain.ShortAnswerEvaluator
import com.qrhry.app.domain.StationTask
import com.qrhry.app.domain.StationTaskDraft
import com.qrhry.app.domain.StationTaskType
import com.qrhry.app.domain.TaskAnswer
import com.qrhry.app.domain.TrueFalseTask
import com.qrhry.app.domain.TrueFalseTaskDraft
import com.qrhry.app.domain.GameSession
import com.qrhry.app.domain.GameSessionStatus
import com.qrhry.app.domain.CompletedSessionResult
import com.qrhry.app.domain.TaskScoringMode
import com.qrhry.app.domain.RouteCondition
import com.qrhry.app.domain.RouteTransitionDraft
import com.qrhry.app.domain.TaskOption
import com.qrhry.app.domain.TaskOptionDraft
import com.qrhry.app.domain.TaskAttempt
import com.qrhry.app.domain.TaskProgress
import com.qrhry.app.domain.SessionProgress
import com.qrhry.app.domain.Station
import com.qrhry.app.domain.StationVisit
import com.qrhry.app.domain.StationScanResult
import com.qrhry.app.domain.StationQrLookup
import com.qrhry.app.domain.StationMedia
import com.qrhry.app.domain.StationMediaType
import com.qrhry.app.domain.TaskSubmissionResult
import com.qrhry.app.domain.UserMessageException
import com.qrhry.app.domain.UserMessageKey
import java.util.UUID

class GameRepository(
    private val databaseHelper: GameDatabaseHelper,
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    fun createGame(draft: GameDraft): Game {
        GameDraftValidator.validationError(draft)?.let { throw UserMessageException(it) }

        val database = databaseHelper.writableDatabase
        val gameId = database.beginTransactionAndInsertGame(draft)
        return getGame(gameId) ?: error("Created game $gameId could not be loaded.")
    }

    fun removeSavedGame(gameId: Long) {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            database.execSQL(
                "DELETE FROM games WHERE id = ?",
                arrayOf(gameId.toString())
            )
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    fun getAllGames(): List<Game> {
        val games = mutableListOf<Game>()
        val database = databaseHelper.readableDatabase
        database.rawQuery(
            "SELECT id, title, game_uuid, content_version, updated_at, scoring_mode FROM games ORDER BY id DESC",
            null
        ).use { gameCursor ->
            while (gameCursor.moveToNext()) {
                val gameId = gameCursor.getLong(0)
                games += Game(
                    id = gameId,
                    title = gameCursor.getString(1),
                    stations = getStations(database, gameId),
                    gameUuid = gameCursor.getString(2),
                    contentVersion = gameCursor.getInt(3),
                    updatedAt = gameCursor.getLong(4),
                    scoringMode = TaskScoringMode.valueOf(gameCursor.getString(5)),
                    route = getGameRoute(database, gameId)
                )
            }
        }
        return games
    }

    fun getGame(gameId: Long): Game? = getAllGames().firstOrNull { it.id == gameId }

    fun getGameExportSnapshot(gameId: Long): Game? {
        val database = databaseHelper.writableDatabase
        database.beginTransactionNonExclusive()
        try {
            val game = database.rawQuery(
                "SELECT id, title, game_uuid, content_version, updated_at, scoring_mode FROM games WHERE id = ?",
                arrayOf(gameId.toString())
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                Game(
                    id = cursor.getLong(0),
                    title = cursor.getString(1),
                    stations = getStations(database, gameId),
                    gameUuid = cursor.getString(2),
                    contentVersion = cursor.getInt(3),
                    updatedAt = cursor.getLong(4),
                    scoringMode = TaskScoringMode.valueOf(cursor.getString(5)),
                    route = getGameRoute(database, gameId)
                )
            }
            database.setTransactionSuccessful()
            return game
        } finally {
            database.endTransaction()
        }
    }

    fun importGame(
        draft: GameDraft,
        gameUuid: String,
        mediaByStation: List<List<StationMedia>>,
        route: GameRouteDraft? = null,
        sourceCatalogPublicationId: String? = null,
        sourceCatalogRevisionId: String? = null
    ): Game {
        GameDraftValidator.validationError(draft)?.let { throw UserMessageException(it) }
        if (!isCanonicalUuid(gameUuid) || mediaByStation.size != draft.stations.size) {
            throw UserMessageException(UserMessageKey.ARCHIVE_INVALID)
        }
        mediaByStation.forEach { media ->
            if (media.size > 2 || media.map { it.mediaType }.toSet().size != media.size || media.any {
                    !isCanonicalUuid(it.id) ||
                        !isSafeArchivePath(it.relativePath) ||
                        !Regex("[0-9a-f]{64}").matches(it.checksum) ||
                        it.byteSize <= 0L
                }
            ) throw UserMessageException(UserMessageKey.ARCHIVE_INVALID)
        }

        route?.let {
            GameRouteValidator.validationError(
                draft.stations.mapIndexed { index, station -> GameRouteValidator.Node(index, station.tasks.size) }, it
            )?.let { error -> throw UserMessageException(error) }
        }
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        return try {
            if (sourceCatalogPublicationId != null && hasCatalogImport(database, sourceCatalogPublicationId)) {
                throw UserMessageException(UserMessageKey.CATALOG_ALREADY_IMPORTED)
            }
            val now = nowMillis()
            val gameId = database.insertOrThrow(
                "games",
                null,
                ContentValues().apply {
                    put("title", draft.title.trim())
                    put("game_uuid", gameUuid)
                    put("content_version", 1)
                    put("updated_at", now)
                    put("scoring_mode", draft.scoringMode.name)
                    if (sourceCatalogPublicationId != null) put("source_catalog_publication_id", sourceCatalogPublicationId)
                    if (sourceCatalogRevisionId != null) put("source_catalog_revision_id", sourceCatalogRevisionId)
                }
            )
            val importedStations = mutableListOf<Station>()
            draft.stations.forEachIndexed { index, stationDraft ->
                val qrToken = UUID.randomUUID().toString()
                val stationId = database.insertOrThrow(
                    "stations",
                    null,
                    ContentValues().apply {
                        put("game_id", gameId)
                        put("title", stationDraft.title.trim())
                        put("body_text", stationDraft.bodyText.trim())
                        put("position", index)
                        put("qr_token", qrToken)
                    }
                )
                insertStationTasks(database, stationId, stationDraft.tasks)
                mediaByStation[index].forEach { media ->
                    database.insertOrThrow("station_media", null, media.toContentValues(stationId))
                }
                importedStations += Station(
                    id = stationId,
                    gameId = gameId,
                    title = stationDraft.title.trim(),
                    bodyText = stationDraft.bodyText.trim(),
                    position = index,
                    qrToken = qrToken,
                    media = mediaByStation[index].map { it.copy(stationId = stationId) },
                    tasks = stationDraft.tasks.map { it.toTask(stationId) }
                )
            }
            route?.let { saveGameRoute(database, gameId, it, importedStations) }
            val importedGame = Game(
                id = gameId,
                title = draft.title.trim(),
                stations = importedStations,
                gameUuid = gameUuid,
                contentVersion = 1,
                updatedAt = now,
                scoringMode = draft.scoringMode,
                route = route?.let { routeDraftToModel(it, importedStations) } ?: GameRoute()
            )
            database.setTransactionSuccessful()
            importedGame
        } finally {
            database.endTransaction()
        }
    }

    fun findCatalogImportedGameId(publicationId: String): Long? = databaseHelper.readableDatabase.rawQuery(
        "SELECT id FROM games WHERE source_catalog_publication_id = ? LIMIT 1",
        arrayOf(publicationId)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    fun getCatalogImportIds(): Set<String> = databaseHelper.readableDatabase.rawQuery(
        "SELECT source_catalog_publication_id FROM games WHERE source_catalog_publication_id IS NOT NULL", null
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    private fun hasCatalogImport(database: SQLiteDatabase, publicationId: String): Boolean = database.rawQuery(
        "SELECT 1 FROM games WHERE source_catalog_publication_id = ? LIMIT 1",
        arrayOf(publicationId)
    ).use { it.moveToFirst() }

    fun updateGameRoute(gameId: Long, route: GameRouteDraft): Boolean {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val stations = getStations(database, gameId)
            if (stations.isEmpty()) throw UserMessageException(UserMessageKey.GAME_HAS_NO_STATIONS)
            if (database.rawQuery(
                    "SELECT 1 FROM game_sessions WHERE game_id = ? AND status = 'IN_PROGRESS' AND is_test = 0 LIMIT 1",
                    arrayOf(gameId.toString())
                ).use { it.moveToFirst() }
            ) throw UserMessageException(UserMessageKey.ROUTE_ACTIVE_SESSION)
            val draftNodes = stations.map { GameRouteValidator.Node(it.position, it.tasks.size) }
            GameRouteValidator.validationError(draftNodes, route)?.let { throw UserMessageException(it) }
            if (route.mode == GameProgressionMode.BRANCHED) {
                saveGameRoute(database, gameId, route, stations)
            } else {
                database.delete("station_transitions", "source_station_id IN (SELECT id FROM stations WHERE game_id = ?)", arrayOf(gameId.toString()))
                database.delete("game_routes", "game_id = ?", arrayOf(gameId.toString()))
            }
            incrementContentVersion(database, gameId)
            database.setTransactionSuccessful()
            return true
        } finally {
            database.endTransaction()
        }
    }

    fun updateGameScoringMode(gameId: Long, scoringMode: TaskScoringMode): Boolean {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val exists = database.rawQuery(
                "SELECT 1 FROM games WHERE id = ?",
                arrayOf(gameId.toString())
            ).use { it.moveToFirst() }
            if (!exists) return false
            database.execSQL(
                "UPDATE games SET scoring_mode = ? WHERE id = ?",
                arrayOf(scoringMode.name, gameId)
            )
            incrementContentVersion(database, gameId)
            database.setTransactionSuccessful()
            return true
        } finally {
            database.endTransaction()
        }
    }

    fun updateStationContent(
        stationId: Long,
        title: String,
        bodyText: String,
        replacements: List<StationMedia> = emptyList(),
        tasks: List<StationTaskDraft>? = null
    ): List<StationMedia>? {
        if (title.isBlank()) throw UserMessageException(UserMessageKey.STATION_TITLE_REQUIRED)
        tasks?.let { drafts ->
            GameDraftValidator.taskValidationError(drafts)?.let { throw UserMessageException(it) }
        }
        val database = databaseHelper.writableDatabase
        val previous = mutableListOf<StationMedia>()
        database.beginTransaction()
        try {
            val gameId = database.rawQuery(
                "SELECT game_id FROM stations WHERE id = ?",
                arrayOf(stationId.toString())
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else return null }
            replacements.forEach { media ->
                getStationMedia(database, stationId, media.mediaType)?.let(previous::add)
                database.delete(
                    "station_media",
                    "station_id = ? AND media_type = ?",
                    arrayOf(stationId.toString(), media.mediaType.name)
                )
                database.insertOrThrow(
                    "station_media",
                    null,
                    ContentValues().apply {
                        put("id", media.id)
                        put("station_id", stationId)
                        put("media_type", media.mediaType.name)
                        put("relative_path", media.relativePath)
                        put("mime_type", media.mimeType)
                        put("original_filename", media.originalFilename)
                        put("checksum", media.checksum)
                        put("byte_size", media.byteSize)
                        put("display_order", if (media.mediaType == StationMediaType.IMAGE) 0 else 1)
                    }
                )
            }
            database.execSQL(
                "UPDATE stations SET title = ?, body_text = ? WHERE id = ?",
                arrayOf(title.trim(), bodyText.trim(), stationId)
            )
            if (tasks != null) {
                if (getGameRoute(database, gameId).mode == GameProgressionMode.BRANCHED && tasks.size > 1) {
                    throw UserMessageException(UserMessageKey.ROUTE_MULTIPLE_TASKS)
                }
                replaceStationTasks(database, stationId, gameId, tasks)
                if (getGameRoute(database, gameId).mode == GameProgressionMode.BRANCHED) {
                    reconcileStationRoute(database, stationId, tasks.isEmpty())
                    validateStoredGameRoute(database, gameId)
                }
            }
            incrementContentVersion(database, gameId)
            database.setTransactionSuccessful()
            return previous
        } finally {
            database.endTransaction()
        }
    }

    fun getGameUuidForStation(stationId: Long): String? =
        databaseHelper.readableDatabase.rawQuery(
            """SELECT games.game_uuid FROM games
                INNER JOIN stations ON stations.game_id = games.id WHERE stations.id = ?""",
            arrayOf(stationId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    fun getGameIdForStation(stationId: Long): Long? =
        databaseHelper.readableDatabase.rawQuery(
            "SELECT game_id FROM stations WHERE id = ?",
            arrayOf(stationId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    fun replaceStationMedia(stationId: Long, media: StationMedia): StationMedia? {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val gameId = database.rawQuery(
                "SELECT game_id FROM stations WHERE id = ?",
                arrayOf(stationId.toString())
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else return null }
            val previous = getStationMedia(database, stationId, media.mediaType)
            database.delete(
                "station_media",
                "station_id = ? AND media_type = ?",
                arrayOf(stationId.toString(), media.mediaType.name)
            )
            database.insertOrThrow(
                "station_media",
                null,
                ContentValues().apply {
                    put("id", media.id)
                    put("station_id", stationId)
                    put("media_type", media.mediaType.name)
                    put("relative_path", media.relativePath)
                    put("mime_type", media.mimeType)
                    put("original_filename", media.originalFilename)
                    put("checksum", media.checksum)
                    put("byte_size", media.byteSize)
                    put("display_order", if (media.mediaType == StationMediaType.IMAGE) 0 else 1)
                }
            )
            incrementContentVersion(database, gameId)
            database.setTransactionSuccessful()
            return previous
        } finally {
            database.endTransaction()
        }
    }

    fun replaceGameStationMedia(replacements: List<Pair<Long, StationMedia>>): List<StationMedia> {
        val database = databaseHelper.writableDatabase
        val previous = mutableListOf<StationMedia>()
        database.beginTransaction()
        try {
            val changedGameIds = mutableSetOf<Long>()
            replacements.forEach { (stationId, media) ->
                val gameId = database.rawQuery(
                    "SELECT game_id FROM stations WHERE id = ?",
                    arrayOf(stationId.toString())
                ).use { cursor ->
                    check(cursor.moveToFirst()) { "station_missing:$stationId" }
                    cursor.getLong(0)
                }
                getStationMedia(database, stationId, media.mediaType)?.let(previous::add)
                database.delete(
                    "station_media",
                    "station_id = ? AND media_type = ?",
                    arrayOf(stationId.toString(), media.mediaType.name)
                )
                database.insertOrThrow("station_media", null, media.toContentValues(stationId))
                changedGameIds += gameId
            }
            changedGameIds.forEach { incrementContentVersion(database, it) }
            database.setTransactionSuccessful()
            return previous
        } finally {
            database.endTransaction()
        }
    }

    fun removeStationMedia(stationId: Long, mediaType: StationMediaType): StationMedia? {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val gameId = database.rawQuery(
                "SELECT game_id FROM stations WHERE id = ?",
                arrayOf(stationId.toString())
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else return null }
            val previous = getStationMedia(database, stationId, mediaType) ?: return null
            database.delete(
                "station_media",
                "station_id = ? AND media_type = ?",
                arrayOf(stationId.toString(), mediaType.name)
            )
            incrementContentVersion(database, gameId)
            database.setTransactionSuccessful()
            return previous
        } finally {
            database.endTransaction()
        }
    }

    fun findStationByQrToken(qrToken: String): StationQrLookup? {
        val database = databaseHelper.readableDatabase
        return findStationByQrToken(database, qrToken)
    }

    fun getActiveSessions(): List<GameSession> {
        val sessions = mutableListOf<GameSession>()
        databaseHelper.readableDatabase.rawQuery(
            """SELECT game_sessions.id, game_sessions.game_id, game_sessions.status,
                game_sessions.created_at, game_sessions.updated_at, game_sessions.completed_at,
                game_sessions.scoring_mode, game_sessions.expected_station_id, game_sessions.is_test,
                (SELECT COUNT(*) FROM station_visits
                    WHERE station_visits.session_id = game_sessions.id AND station_visits.completed_at IS NOT NULL),
                (SELECT COUNT(*) FROM stations WHERE stations.game_id = game_sessions.game_id)
                FROM game_sessions
                WHERE game_sessions.status = 'IN_PROGRESS' AND game_sessions.is_test = 0
                ORDER BY game_sessions.updated_at DESC""",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) sessions += cursor.toGameSession()
        }
        return sessions
    }

    fun getActiveSession(gameId: Long): GameSession? =
        databaseHelper.readableDatabase.rawQuery(
            """SELECT id, game_id, status, created_at, updated_at, completed_at, scoring_mode, expected_station_id, is_test
                FROM game_sessions WHERE game_id = ? AND status = 'IN_PROGRESS' AND is_test = 0""",
            arrayOf(gameId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.toGameSession() else null }

    fun getCompletedSessionResults(): List<CompletedSessionResult> {
        val results = mutableListOf<CompletedSessionResult>()
        databaseHelper.readableDatabase.rawQuery(
            """SELECT game_sessions.id, game_sessions.game_id, games.title, game_sessions.completed_at,
                COALESCE((SELECT SUM(awarded_points) FROM task_attempts
                    WHERE task_attempts.session_id = game_sessions.id), 0),
                (SELECT COUNT(DISTINCT task_id) FROM task_attempts
                    WHERE task_attempts.session_id = game_sessions.id
                        AND ((correctness = 1 AND submitted_at IS NOT NULL) OR is_finalized = 1)),
                game_sessions.total_task_count,
                (SELECT COUNT(*) FROM station_visits
                    WHERE station_visits.session_id = game_sessions.id AND completed_at IS NOT NULL),
                game_sessions.total_station_count
                FROM game_sessions INNER JOIN games ON games.id = game_sessions.game_id
                WHERE game_sessions.status = 'COMPLETED' AND game_sessions.is_test = 0
                ORDER BY game_sessions.completed_at DESC, game_sessions.id DESC""",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) results += cursor.toCompletedSessionResult()
        }
        return results
    }

    fun startOrResumeSession(gameId: Long): SessionProgress = startSession(gameId, isTest = false, resume = true)

    fun startTestSession(gameId: Long): SessionProgress = startSession(gameId, isTest = true, resume = false)

    private fun startSession(gameId: Long, isTest: Boolean, resume: Boolean): SessionProgress {
        val database = databaseHelper.writableDatabase
        var sessionId: Long? = null
        database.beginTransaction()
        try {
            database.rawQuery(
                "SELECT id FROM game_sessions WHERE game_id = ? AND status = 'IN_PROGRESS' AND is_test = ?",
                arrayOf(gameId.toString(), if (isTest) "1" else "0")
            ).use { cursor -> if (resume && cursor.moveToFirst()) sessionId = cursor.getLong(0) }

            if (sessionId == null) {
                val scoringMode = database.rawQuery(
                    "SELECT scoring_mode FROM games WHERE id = ?",
                    arrayOf(gameId.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) TaskScoringMode.valueOf(cursor.getString(0)) else null
                } ?: throw UserMessageException(UserMessageKey.GAME_UNAVAILABLE)

                val hasStations = database.rawQuery(
                    "SELECT 1 FROM stations WHERE game_id = ? LIMIT 1",
                    arrayOf(gameId.toString())
                ).use { it.moveToFirst() }
                if (!hasStations) throw UserMessageException(UserMessageKey.GAME_HAS_NO_STATIONS)

                val now = System.currentTimeMillis()
                val routeStartId = getGameRoute(database, gameId).startStationId
                sessionId = database.insertOrThrow(
                    "game_sessions",
                    null,
                    ContentValues().apply {
                        put("game_id", gameId)
                        put("status", GameSessionStatus.IN_PROGRESS.name)
                        put("is_test", if (isTest) 1 else 0)
                        put("scoring_mode", scoringMode.name)
                        put("created_at", now)
                        put("updated_at", now)
                        if (routeStartId == null) putNull("expected_station_id") else put("expected_station_id", routeStartId)
                        put("total_task_count", database.rawQuery(
                            "SELECT COUNT(*) FROM tasks INNER JOIN stations ON stations.id = tasks.station_id WHERE stations.game_id = ?",
                            arrayOf(gameId.toString())
                        ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) })
                        put("total_station_count", database.rawQuery(
                            "SELECT COUNT(*) FROM stations WHERE game_id = ?",
                            arrayOf(gameId.toString())
                        ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) })
                    }
                )
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        return checkNotNull(getSessionProgress(checkNotNull(sessionId)))
    }

    fun getTestNextStationToken(sessionId: Long): String? {
        val progress = getSessionProgress(sessionId) ?: return null
        if (!progress.session.isTest || progress.session.status != GameSessionStatus.IN_PROGRESS) return null
        return progress.nextStation?.qrToken
    }

    fun getSessionProgress(sessionId: Long): SessionProgress? {
        val database = databaseHelper.readableDatabase
        val session: GameSession
        val gameTitle: String
        database.rawQuery(
            """SELECT game_sessions.id, game_sessions.game_id, game_sessions.status,
                game_sessions.created_at, game_sessions.updated_at, game_sessions.completed_at,
                game_sessions.scoring_mode, game_sessions.expected_station_id, game_sessions.is_test,
                games.title
                FROM game_sessions INNER JOIN games ON games.id = game_sessions.game_id
                WHERE game_sessions.id = ?""",
            arrayOf(sessionId.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            session = cursor.toGameSession()
            gameTitle = cursor.getString(9)
        }
        return loadSessionProgress(database, session, gameTitle)
    }

    fun recordStationScan(sessionId: Long, qrToken: String): StationScanResult {
        val database = databaseHelper.writableDatabase
        var acceptedStation: Station? = null
        var resumed = false
        database.beginTransaction()
        try {
            val session = database.rawQuery(
                """SELECT id, game_id, status, created_at, updated_at, completed_at, scoring_mode, expected_station_id, is_test
                    FROM game_sessions WHERE id = ?""",
                arrayOf(sessionId.toString())
            ).use { cursor -> if (cursor.moveToFirst()) cursor.toGameSession() else null }
                ?: return StationScanResult.SessionUnavailable

            if (session.status == GameSessionStatus.COMPLETED) {
                return StationScanResult.SessionCompleted
            }

            val lookup = findStationByQrToken(database, qrToken)
                ?: return StationScanResult.UnknownQr
            val station = lookup.station
            if (station.gameId != session.gameId) return StationScanResult.WrongGame(station)

            val visit = getStationVisit(database, sessionId, station.id)
            if (visit?.isCompleted == true) {
                val progress = checkNotNull(getSessionProgress(sessionId))
                return StationScanResult.AlreadyVisited(station, progress)
            }

            val expectedStation = findNextStation(database, sessionId, session.gameId)
                ?: return StationScanResult.SessionCompleted
            if (station.id != expectedStation.id) {
                return StationScanResult.OutOfOrder(expectedStation, station)
            }

            val now = System.currentTimeMillis()
            if (visit == null) {
                database.insertOrThrow(
                    "station_visits",
                    null,
                    ContentValues().apply {
                        put("session_id", sessionId)
                        put("station_id", station.id)
                        put("visited_at", now)
                    }
                )
            } else {
                resumed = true
            }
            acceptedStation = station
            if (getTasks(database, station.id).isEmpty()) completeStation(database, session, station.id, now, RouteCondition.INFO)
            database.execSQL("UPDATE game_sessions SET updated_at = ? WHERE id = ?", arrayOf(now, sessionId))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }

        val progress = checkNotNull(getSessionProgress(sessionId))
        return StationScanResult.Accepted(checkNotNull(acceptedStation), progress, resumed)
    }

    fun savePendingTaskSelection(sessionId: Long, taskId: String, optionId: String): SessionProgress {
        return savePendingTaskAnswer(sessionId, taskId, TaskAnswer.Option(optionId))
    }

    fun savePendingTaskAnswer(sessionId: Long, taskId: String, answer: TaskAnswer): SessionProgress {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val session = getSession(database, sessionId)
                ?: throw UserMessageException(UserMessageKey.SESSION_UNAVAILABLE)
            if (session.status != GameSessionStatus.IN_PROGRESS) {
                throw UserMessageException(UserMessageKey.SESSION_COMPLETED)
            }
            val stationId = getTaskStationId(database, taskId)
                ?: throw UserMessageException(UserMessageKey.TASK_UNAVAILABLE)
            if (!isCurrentVisitedStation(database, session, stationId)) {
                throw UserMessageException(UserMessageKey.TASK_NOT_CURRENT)
            }
            if (isTaskCompleted(database, sessionId, taskId)) {
                throw UserMessageException(UserMessageKey.TASK_ALREADY_COMPLETED)
            }
            val task = getTasks(database, stationId).first { it.id == taskId }
            val (optionId, answerSnapshot) = when {
                task is MultipleChoiceTask && answer is TaskAnswer.Option -> {
                    val option = task.options.firstOrNull { it.id == answer.optionId }
                        ?: throw UserMessageException(UserMessageKey.ANSWER_UNAVAILABLE)
                    option.id to option.text
                }
                task is TrueFalseTask && answer is TaskAnswer.BooleanValue ->
                    null to if (answer.value) TRUE_ANSWER_TOKEN else FALSE_ANSWER_TOKEN
                task is ShortTextTask && answer is TaskAnswer.TextValue -> null to answer.value
                else -> throw UserMessageException(UserMessageKey.ANSWER_UNAVAILABLE)
            }
            val now = nowMillis()
            val pendingId = database.rawQuery(
                "SELECT id FROM task_attempts WHERE session_id = ? AND task_id = ? AND submitted_at IS NULL",
                arrayOf(sessionId.toString(), taskId)
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            if (pendingId == null) {
                database.insertOrThrow(
                    "task_attempts",
                    null,
                    ContentValues().apply {
                        put("id", UUID.randomUUID().toString())
                        put("session_id", sessionId)
                        put("task_id", taskId)
                        put("selected_option_id", optionId)
                        put("selected_option_text_snapshot", answerSnapshot)
                        put("prompt_text_snapshot", task.prompt)
                        putNull("correctness")
                        put("selected_at", now)
                        putNull("submitted_at")
                    }
                )
            } else {
                database.execSQL(
                    """UPDATE task_attempts SET selected_option_id = ?, selected_option_text_snapshot = ?,
                        prompt_text_snapshot = ?, selected_at = ? WHERE id = ?""",
                    arrayOf(optionId, answerSnapshot, task.prompt, now, pendingId)
                )
            }
            database.execSQL("UPDATE game_sessions SET updated_at = ? WHERE id = ?", arrayOf(now, sessionId))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        return checkNotNull(getSessionProgress(sessionId))
    }

    fun activateTaskTimer(
        sessionId: Long,
        taskId: String,
        activatedAtMillis: Long = nowMillis()
    ): Long? {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val session = getSession(database, sessionId)
                ?: throw UserMessageException(UserMessageKey.SESSION_UNAVAILABLE)
            if (session.status != GameSessionStatus.IN_PROGRESS || isTaskCompleted(database, sessionId, taskId)) {
                database.setTransactionSuccessful()
                return null
            }
            val stationId = getTaskStationId(database, taskId)
                ?: throw UserMessageException(UserMessageKey.TASK_UNAVAILABLE)
            if (!isCurrentVisitedStation(database, session, stationId)) throw UserMessageException(UserMessageKey.TASK_NOT_CURRENT)
            val task = getTasks(database, stationId).first { it.id == taskId }
            val limit = task.timeLimitSeconds ?: run {
                database.setTransactionSuccessful()
                return null
            }
            val existing = getTaskDeadline(database, sessionId, taskId)
            val activatedAt = existing?.first ?: activatedAtMillis
            val deadlineAt = existing?.second ?: activatedAt + limit * 1000L
            if (existing == null) database.insertOrThrow("task_timers", null, ContentValues().apply {
                put("session_id", sessionId)
                put("task_id", taskId)
                put("activated_at", activatedAt)
                put("deadline_at", deadlineAt)
            })
            database.setTransactionSuccessful()
            return deadlineAt
        } finally {
            database.endTransaction()
        }
    }

    fun timeoutTask(sessionId: Long, taskId: String): SessionProgress? {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val session = getSession(database, sessionId) ?: return null
            if (session.status != GameSessionStatus.IN_PROGRESS || isTaskCompleted(database, sessionId, taskId)) return null
            val timer = getTaskDeadline(database, sessionId, taskId) ?: return null
            if (nowMillis() < timer.second) return null
            val stationId = getTaskStationId(database, taskId) ?: return null
            if (!isCurrentVisitedStation(database, session, stationId)) return null
            recordTaskTimeout(database, session, stationId, taskId, timer.second)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        return getSessionProgress(sessionId)
    }

    private fun getTaskDeadline(database: SQLiteDatabase, sessionId: Long, taskId: String): Pair<Long, Long>? =
        database.rawQuery(
            "SELECT activated_at, deadline_at FROM task_timers WHERE session_id = ? AND task_id = ?",
            arrayOf(sessionId.toString(), taskId)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) to cursor.getLong(1) else null }

    private fun recordTaskTimeout(
        database: SQLiteDatabase,
        session: GameSession,
        stationId: Long,
        taskId: String,
        deadlineAt: Long
    ) {
        if (isTaskCompleted(database, session.id, taskId)) return
        database.delete("task_attempts", "session_id = ? AND task_id = ? AND submitted_at IS NULL", arrayOf(session.id.toString(), taskId))
        val prompt = getTasks(database, stationId).first { it.id == taskId }.prompt
        database.insertOrThrow("task_attempts", null, ContentValues().apply {
            put("id", UUID.randomUUID().toString())
            put("session_id", session.id)
            put("task_id", taskId)
            putNull("selected_option_id")
            put("selected_option_text_snapshot", "")
            put("prompt_text_snapshot", prompt)
            put("correctness", 0)
            put("selected_at", deadlineAt)
            put("submitted_at", deadlineAt)
            put("awarded_points", 0)
            put("is_finalized", 1)
            put("is_timed_out", 1)
        })
        database.delete("task_timers", "session_id = ? AND task_id = ?", arrayOf(session.id.toString(), taskId))
        completeStation(database, session, stationId, deadlineAt, RouteCondition.INCORRECT)
        database.execSQL("UPDATE game_sessions SET updated_at = ? WHERE id = ?", arrayOf(deadlineAt, session.id))
    }

    fun submitTaskAttempt(sessionId: Long, taskId: String): TaskSubmissionResult {
        val database = databaseHelper.writableDatabase
        var correctness: Boolean? = null
        var awardedPoints = 0
        var timedOut = false
        database.beginTransaction()
        try {
            val session = getSession(database, sessionId)
                ?: return TaskSubmissionResult.SessionUnavailable
            if (session.status != GameSessionStatus.IN_PROGRESS) return TaskSubmissionResult.SessionUnavailable
            val stationId = getTaskStationId(database, taskId)
                ?: return TaskSubmissionResult.TaskUnavailable
            if (isTaskCompleted(database, sessionId, taskId)) return TaskSubmissionResult.TaskAlreadyCompleted
            if (!isCurrentVisitedStation(database, session, stationId)) return TaskSubmissionResult.TaskUnavailable
            val timer = getTaskDeadline(database, sessionId, taskId)
            val decisionAt = nowMillis()
            if (timer != null && decisionAt >= timer.second) {
                recordTaskTimeout(database, session, stationId, taskId, timer.second)
                timedOut = true
                database.setTransactionSuccessful()
            } else {
                val pending = database.rawQuery(
                    "SELECT id, selected_option_id, selected_option_text_snapshot FROM task_attempts WHERE session_id = ? AND task_id = ? AND submitted_at IS NULL",
                    arrayOf(sessionId.toString(), taskId)
                ).use { cursor ->
                    if (cursor.moveToFirst()) Triple(
                        cursor.getString(0),
                        if (cursor.isNull(1)) null else cursor.getString(1),
                        cursor.getString(2)
                    ) else null
                }
                    ?: return TaskSubmissionResult.NoPendingSelection
                val task = getTasks(database, stationId).first { it.id == taskId }
                correctness = when (task) {
                    is MultipleChoiceTask -> task.options.firstOrNull { it.id == pending.second }?.isCorrect
                        ?: throw UserMessageException(UserMessageKey.ANSWER_UNAVAILABLE)
                    is TrueFalseTask -> when (pending.third) {
                        TRUE_ANSWER_TOKEN -> task.correctAnswer
                        FALSE_ANSWER_TOKEN -> !task.correctAnswer
                        else -> throw UserMessageException(UserMessageKey.ANSWER_UNAVAILABLE)
                    }
                    is ShortTextTask -> {
                        if (pending.third.isBlank()) return TaskSubmissionResult.NoPendingSelection
                        ShortAnswerEvaluator.matches(task.correctAnswer, pending.third)
                    }
                }
                val priorSubmissionCount = database.rawQuery(
                    "SELECT COUNT(*) FROM task_attempts WHERE session_id = ? AND task_id = ? AND submitted_at IS NOT NULL",
                    arrayOf(sessionId.toString(), taskId)
                ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
                awardedPoints = if (
                    correctness == true &&
                    (session.scoringMode == TaskScoringMode.EVENTUAL_CORRECT || priorSubmissionCount == 0)
                ) task.points else 0
                database.execSQL(
                    "UPDATE task_attempts SET correctness = ?, submitted_at = ?, awarded_points = ? WHERE id = ? AND submitted_at IS NULL",
                    arrayOf(if (correctness == true) 1 else 0, decisionAt, awardedPoints, pending.first)
                )
                database.delete("task_timers", "session_id = ? AND task_id = ?", arrayOf(sessionId.toString(), taskId))
                completeStation(
                    database, session, stationId, decisionAt,
                    if (correctness == true) RouteCondition.CORRECT else RouteCondition.INCORRECT
                )
                database.execSQL("UPDATE game_sessions SET updated_at = ? WHERE id = ?", arrayOf(decisionAt, sessionId))
                database.setTransactionSuccessful()
            }
        } finally {
            database.endTransaction()
        }
        val progress = checkNotNull(getSessionProgress(sessionId))
        if (timedOut) return TaskSubmissionResult.TimedOut(progress)
        return TaskSubmissionResult.Submitted(
            isCorrect = checkNotNull(correctness),
            progress = progress,
            pointsAwarded = awardedPoints
        )
    }

    fun continueTaskAfterWrongAnswer(sessionId: Long, taskId: String): SessionProgress {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val session = getSession(database, sessionId)
                ?: throw UserMessageException(UserMessageKey.SESSION_UNAVAILABLE)
            if (session.status != GameSessionStatus.IN_PROGRESS) {
                throw UserMessageException(UserMessageKey.SESSION_COMPLETED)
            }
            val stationId = getTaskStationId(database, taskId)
                ?: throw UserMessageException(UserMessageKey.TASK_UNAVAILABLE)
            if (!isCurrentVisitedStation(database, session, stationId)) {
                throw UserMessageException(UserMessageKey.TASK_NOT_CURRENT)
            }
            if (isTaskCompleted(database, sessionId, taskId)) {
                throw UserMessageException(UserMessageKey.TASK_ALREADY_COMPLETED)
            }
            val timer = getTaskDeadline(database, sessionId, taskId)
            val decisionAt = nowMillis()
            if (timer != null && decisionAt >= timer.second) {
                recordTaskTimeout(database, session, stationId, taskId, timer.second)
            } else {
                val wrongAttemptId = database.rawQuery(
                    """SELECT id FROM task_attempts WHERE session_id = ? AND task_id = ?
                        AND correctness = 0 AND submitted_at IS NOT NULL AND is_finalized = 0
                        ORDER BY submitted_at DESC LIMIT 1""",
                    arrayOf(sessionId.toString(), taskId)
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    ?: throw UserMessageException(UserMessageKey.TASK_CONTINUE_UNAVAILABLE)

                database.delete(
                    "task_attempts",
                    "session_id = ? AND task_id = ? AND submitted_at IS NULL",
                    arrayOf(sessionId.toString(), taskId)
                )
                database.execSQL(
                    "UPDATE task_attempts SET is_finalized = 1, awarded_points = 0 WHERE id = ? AND correctness = 0 AND submitted_at IS NOT NULL AND is_finalized = 0",
                    arrayOf(wrongAttemptId)
                )
                database.delete("task_timers", "session_id = ? AND task_id = ?", arrayOf(sessionId.toString(), taskId))
                val now = decisionAt
                completeStation(database, session, stationId, now, RouteCondition.INCORRECT)
                database.execSQL("UPDATE game_sessions SET updated_at = ? WHERE id = ?", arrayOf(now, sessionId))
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        return checkNotNull(getSessionProgress(sessionId))
    }

    fun completeSession(sessionId: Long): Boolean {
        val database = databaseHelper.writableDatabase
        database.beginTransaction()
        try {
            val gameId = database.rawQuery(
                "SELECT game_id FROM game_sessions WHERE id = ? AND status = 'IN_PROGRESS'",
                arrayOf(sessionId.toString())
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else return false }
            if (findNextStation(database, sessionId, gameId) != null) return false
            completeSession(database, sessionId, System.currentTimeMillis())
            database.setTransactionSuccessful()
            return true
        } finally {
            database.endTransaction()
        }
    }

    private fun loadSessionProgress(
        database: SQLiteDatabase,
        session: GameSession,
        gameTitle: String
    ): SessionProgress {
        val stations = getStations(database, session.gameId)
        val visits = mutableListOf<StationVisit>()
        database.rawQuery(
            "SELECT session_id, station_id, visited_at, completed_at FROM station_visits WHERE session_id = ?",
            arrayOf(session.id.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                visits += StationVisit(
                    sessionId = cursor.getLong(0),
                    stationId = cursor.getLong(1),
                    visitedAt = cursor.getLong(2),
                    completedAt = if (cursor.isNull(3)) null else cursor.getLong(3)
                )
            }
        }
        val visitedIds = visits.map { it.stationId }.toSet()
        val completedIds = visits.filter { it.isCompleted }.map { it.stationId }.toSet()
        val currentStation = stations.firstOrNull { station ->
            visits.any { it.stationId == station.id && !it.isCompleted }
        }
        val sessionTotals = getSessionTotals(database, session.id)
        val resultTotals = getSessionResultTotals(database, session.id)
        return SessionProgress(
            session = session,
            gameTitle = gameTitle,
            stations = stations,
            visitedStationIds = visitedIds,
            nextStation = findNextStation(database, session.id, session.gameId)
                ?.let { expected -> stations.firstOrNull { it.id == expected.id } },
            completedStationIds = completedIds,
            stationVisits = visits,
            currentStation = currentStation,
            taskProgress = currentStation?.tasks?.map { getTaskProgress(database, session.id, it) }.orEmpty(),
            score = sessionTotals.first,
            completedTaskCount = sessionTotals.second,
            resultTotalTaskCount = resultTotals.first,
            resultTotalStationCount = resultTotals.second,
            routeMode = getGameRoute(database, session.gameId).mode
        )
    }

    private fun getSessionTotals(database: SQLiteDatabase, sessionId: Long): Pair<Long, Int> =
        database.rawQuery(
            """SELECT COALESCE(SUM(awarded_points), 0), COUNT(DISTINCT CASE
                WHEN (correctness = 1 AND submitted_at IS NOT NULL) OR is_finalized = 1 THEN task_id END)
                FROM task_attempts WHERE session_id = ?""",
            arrayOf(sessionId.toString())
        ).use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0) to cursor.getInt(1)
        }

    private fun getSessionResultTotals(database: SQLiteDatabase, sessionId: Long): Pair<Int?, Int?> =
        database.rawQuery(
            "SELECT total_task_count, total_station_count FROM game_sessions WHERE id = ?",
            arrayOf(sessionId.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null to null
            (if (cursor.isNull(0)) null else cursor.getInt(0)) to
                (if (cursor.isNull(1)) null else cursor.getInt(1))
        }

    private fun findNextStation(
        database: SQLiteDatabase,
        sessionId: Long,
        gameId: Long
    ): Station? {
        val route = getGameRoute(database, gameId)
        if (route.mode == GameProgressionMode.BRANCHED) {
            val expectedId = database.rawQuery(
                "SELECT expected_station_id FROM game_sessions WHERE id = ?",
                arrayOf(sessionId.toString())
            ).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null }
            return expectedId?.let { stationId ->
                database.rawQuery(
                    "SELECT id, game_id, title, body_text, position, qr_token FROM stations WHERE id = ? AND game_id = ?",
                    arrayOf(stationId.toString(), gameId.toString())
                ).use { cursor -> if (cursor.moveToFirst()) cursor.toStation() else null }
            }
        }
        return database.rawQuery(
        """SELECT stations.id, stations.game_id, stations.title, stations.body_text,
            stations.position, stations.qr_token
            FROM stations WHERE stations.game_id = ?
            AND NOT EXISTS (
                SELECT 1 FROM station_visits
                WHERE station_visits.session_id = ? AND station_visits.station_id = stations.id
                    AND station_visits.completed_at IS NOT NULL
            ) ORDER BY stations.position ASC LIMIT 1""",
        arrayOf(gameId.toString(), sessionId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.toStation() else null }
    }

    private fun completeSession(database: SQLiteDatabase, sessionId: Long, completedAt: Long) {
        database.execSQL(
            """UPDATE game_sessions SET status = 'COMPLETED', updated_at = ?, completed_at = ?,
                total_station_count = CASE WHEN EXISTS (
                    SELECT 1 FROM game_routes WHERE game_routes.game_id = game_sessions.game_id
                ) THEN (SELECT COUNT(*) FROM station_visits
                    WHERE station_visits.session_id = game_sessions.id AND station_visits.completed_at IS NOT NULL)
                    ELSE total_station_count END,
                total_task_count = CASE WHEN EXISTS (
                    SELECT 1 FROM game_routes WHERE game_routes.game_id = game_sessions.game_id
                ) THEN (SELECT COUNT(*) FROM tasks INNER JOIN station_visits
                    ON station_visits.station_id = tasks.station_id
                    WHERE station_visits.session_id = game_sessions.id AND station_visits.completed_at IS NOT NULL)
                    ELSE total_task_count END
                WHERE id = ? AND status = 'IN_PROGRESS'""",
            arrayOf(completedAt, completedAt, sessionId)
        )
    }

    private fun completeStation(
        database: SQLiteDatabase,
        session: GameSession,
        stationId: Long,
        completedAt: Long,
        routeCondition: RouteCondition
    ) {
        val hasIncompleteTask = database.rawQuery(
            """SELECT 1 FROM tasks WHERE station_id = ? AND NOT EXISTS (
                SELECT 1 FROM task_attempts
                WHERE task_attempts.session_id = ? AND task_attempts.task_id = tasks.id
                    AND ((task_attempts.correctness = 1 AND task_attempts.submitted_at IS NOT NULL)
                        OR task_attempts.is_finalized = 1)
            ) LIMIT 1""",
            arrayOf(stationId.toString(), session.id.toString())
        ).use { it.moveToFirst() }
        if (hasIncompleteTask) return
        database.execSQL(
            "UPDATE station_visits SET completed_at = ? WHERE session_id = ? AND station_id = ? AND completed_at IS NULL",
            arrayOf(completedAt, session.id, stationId)
        )
        val route = getGameRoute(database, session.gameId)
        if (route.mode == GameProgressionMode.BRANCHED) {
            val targetId = database.rawQuery(
                "SELECT target_station_id FROM station_transitions WHERE source_station_id = ? AND condition = ?",
                arrayOf(stationId.toString(), routeCondition.name)
            ).use { cursor ->
                if (!cursor.moveToFirst()) throw UserMessageException(UserMessageKey.ROUTE_TRANSITION_MISSING)
                if (cursor.isNull(0)) null else cursor.getLong(0)
            }
            database.execSQL(
                "UPDATE game_sessions SET expected_station_id = ? WHERE id = ? AND status = 'IN_PROGRESS'",
                arrayOf(targetId, session.id)
            )
            if (targetId == null) completeSession(database, session.id, completedAt)
            return
        }
        if (findNextStation(database, session.id, session.gameId) == null) {
            completeSession(database, session.id, completedAt)
        }
    }

    private fun getSession(database: SQLiteDatabase, sessionId: Long): GameSession? =
        database.rawQuery(
            "SELECT id, game_id, status, created_at, updated_at, completed_at, scoring_mode, expected_station_id, is_test FROM game_sessions WHERE id = ?",
            arrayOf(sessionId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.toGameSession() else null }

    private fun getStationVisit(database: SQLiteDatabase, sessionId: Long, stationId: Long): StationVisit? =
        database.rawQuery(
            "SELECT session_id, station_id, visited_at, completed_at FROM station_visits WHERE session_id = ? AND station_id = ?",
            arrayOf(sessionId.toString(), stationId.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else StationVisit(
                sessionId = cursor.getLong(0),
                stationId = cursor.getLong(1),
                visitedAt = cursor.getLong(2),
                completedAt = if (cursor.isNull(3)) null else cursor.getLong(3)
            )
        }

    private fun getTaskStationId(database: SQLiteDatabase, taskId: String): Long? =
        database.rawQuery("SELECT station_id FROM tasks WHERE id = ?", arrayOf(taskId))
            .use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    private fun isCurrentVisitedStation(database: SQLiteDatabase, session: GameSession, stationId: Long): Boolean {
        val visit = getStationVisit(database, session.id, stationId) ?: return false
        if (visit.isCompleted) return false
        val gameId = database.rawQuery(
            "SELECT game_id FROM stations WHERE id = ?",
            arrayOf(stationId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else return false }
        if (gameId != session.gameId) return false
        return findNextStation(database, session.id, session.gameId)?.id == stationId
    }

    private fun isTaskCompleted(database: SQLiteDatabase, sessionId: Long, taskId: String): Boolean =
        database.rawQuery(
            "SELECT 1 FROM task_attempts WHERE session_id = ? AND task_id = ? AND ((correctness = 1 AND submitted_at IS NOT NULL) OR is_finalized = 1) LIMIT 1",
            arrayOf(sessionId.toString(), taskId)
        ).use { it.moveToFirst() }

    private fun getTaskProgress(
        database: SQLiteDatabase,
        sessionId: Long,
        task: StationTask
    ): TaskProgress {
        val attempts = mutableListOf<TaskAttempt>()
        database.rawQuery(
            """SELECT id, session_id, task_id, selected_option_id, selected_option_text_snapshot,
                prompt_text_snapshot, correctness, selected_at, submitted_at, awarded_points, is_finalized, is_timed_out
                FROM task_attempts WHERE session_id = ? AND task_id = ? ORDER BY selected_at, id""",
            arrayOf(sessionId.toString(), task.id)
        ).use { cursor ->
            while (cursor.moveToNext()) attempts += TaskAttempt(
                id = cursor.getString(0),
                sessionId = cursor.getLong(1),
                taskId = cursor.getString(2),
                selectedOptionId = if (cursor.isNull(3)) null else cursor.getString(3),
                selectedOptionTextSnapshot = cursor.getString(4),
                promptTextSnapshot = cursor.getString(5),
                correctness = if (cursor.isNull(6)) null else cursor.getInt(6) != 0,
                selectedAt = cursor.getLong(7),
                submittedAt = if (cursor.isNull(8)) null else cursor.getLong(8),
                awardedPoints = cursor.getInt(9),
                isFinalized = cursor.getInt(10) != 0,
                isTimedOut = cursor.getInt(11) != 0
            )
        }
        return TaskProgress(
            task = task,
            attempts = attempts,
            pendingAttempt = attempts.firstOrNull { it.isPending },
            isCompleted = attempts.any {
                (it.correctness == true && it.submittedAt != null) || it.isFinalized
            },
            deadlineAt = getTaskDeadline(database, sessionId, task.id)?.second
        )
    }

    private fun findStationByQrToken(database: SQLiteDatabase, qrToken: String): StationQrLookup? {
        database.rawQuery(
            """SELECT games.title, stations.id, stations.game_id, stations.title,
                stations.body_text, stations.position, stations.qr_token
                FROM stations INNER JOIN games ON games.id = stations.game_id
                WHERE stations.qr_token = ?""",
            arrayOf(qrToken)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val station = Station(
                id = cursor.getLong(1),
                gameId = cursor.getLong(2),
                title = cursor.getString(3),
                bodyText = cursor.getString(4),
                position = cursor.getInt(5),
                qrToken = cursor.getString(6)
            ).let { station ->
                station.copy(media = getStationMedia(database, station.id), tasks = getTasks(database, station.id))
            }
            return StationQrLookup(
                gameTitle = cursor.getString(0),
                station = station
            )
        }
    }

    private fun getStations(database: SQLiteDatabase, gameId: Long): List<Station> {
        val stations = mutableListOf<Station>()
        database.rawQuery(
            """SELECT id, game_id, title, body_text, position, qr_token
                FROM stations WHERE game_id = ? ORDER BY position ASC""",
            arrayOf(gameId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val station = cursor.toStation()
                stations += station.copy(
                    media = getStationMedia(database, station.id),
                    tasks = getTasks(database, station.id)
                )
            }
        }
        return stations
    }

    private fun getGameRoute(database: SQLiteDatabase, gameId: Long): GameRoute {
        val startStationId = database.rawQuery(
            "SELECT start_station_id FROM game_routes WHERE game_id = ?",
            arrayOf(gameId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            ?: return GameRoute()
        val transitions = mutableListOf<com.qrhry.app.domain.RouteTransition>()
        database.rawQuery(
            """SELECT station_transitions.source_station_id, station_transitions.condition,
                station_transitions.target_station_id FROM station_transitions
                INNER JOIN stations ON stations.id = station_transitions.source_station_id
                WHERE stations.game_id = ?""",
            arrayOf(gameId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) transitions += com.qrhry.app.domain.RouteTransition(
                sourceStationId = cursor.getLong(0),
                condition = runCatching { RouteCondition.valueOf(cursor.getString(1)) }
                    .getOrElse { throw UserMessageException(UserMessageKey.ROUTE_TRANSITION_INVALID) },
                targetStationId = if (cursor.isNull(2)) null else cursor.getLong(2)
            )
        }
        return GameRoute(GameProgressionMode.BRANCHED, startStationId, transitions)
    }

    private fun saveGameRoute(
        database: SQLiteDatabase,
        gameId: Long,
        route: GameRouteDraft,
        stations: List<Station>
    ) {
        val start = stations.getOrNull(checkNotNull(route.startStationPosition))
            ?: throw UserMessageException(UserMessageKey.ROUTE_START_REQUIRED)
        database.delete(
            "station_transitions",
            "source_station_id IN (SELECT id FROM stations WHERE game_id = ?)",
            arrayOf(gameId.toString())
        )
        database.delete("game_routes", "game_id = ?", arrayOf(gameId.toString()))
        database.insertOrThrow(
            "game_routes", null,
            ContentValues().apply { put("game_id", gameId); put("start_station_id", start.id) }
        )
        route.transitions.forEach { transition ->
            val source = stations.getOrNull(transition.sourceStationPosition)
                ?: throw UserMessageException(UserMessageKey.ROUTE_STATION_INVALID)
            val target = transition.targetStationPosition?.let { stations.getOrNull(it)?.id }
            if (transition.targetStationPosition != null && target == null) {
                throw UserMessageException(UserMessageKey.ROUTE_STATION_INVALID)
            }
            database.insertOrThrow(
                "station_transitions", null,
                ContentValues().apply {
                    put("source_station_id", source.id)
                    put("condition", transition.condition.name)
                    if (target == null) putNull("target_station_id") else put("target_station_id", target)
                }
            )
        }
    }

    private fun reconcileStationRoute(database: SQLiteDatabase, stationId: Long, isInformation: Boolean) {
        val existing = mutableListOf<Pair<RouteCondition, Long?>>()
        database.rawQuery(
            "SELECT condition, target_station_id FROM station_transitions WHERE source_station_id = ?",
            arrayOf(stationId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) existing += RouteCondition.valueOf(cursor.getString(0)) to
                if (cursor.isNull(1)) null else cursor.getLong(1)
        }
        if (isInformation && existing.none { it.first == RouteCondition.INFO }) {
            val correctTarget = existing.firstOrNull { it.first == RouteCondition.CORRECT }?.second
            val incorrectTarget = existing.firstOrNull { it.first == RouteCondition.INCORRECT }?.second
            if (correctTarget != incorrectTarget) throw UserMessageException(UserMessageKey.ROUTE_TRANSITION_INVALID)
            val destination = correctTarget
            database.delete("station_transitions", "source_station_id = ?", arrayOf(stationId.toString()))
            database.insertOrThrow("station_transitions", null, ContentValues().apply {
                put("source_station_id", stationId)
                put("condition", RouteCondition.INFO.name)
                if (destination == null) putNull("target_station_id") else put("target_station_id", destination)
            })
        } else if (!isInformation && existing.none { it.first == RouteCondition.CORRECT }) {
            val destination = existing.firstOrNull { it.first == RouteCondition.INFO }?.second
            database.delete("station_transitions", "source_station_id = ?", arrayOf(stationId.toString()))
            listOf(RouteCondition.CORRECT, RouteCondition.INCORRECT).forEach { condition ->
                database.insertOrThrow("station_transitions", null, ContentValues().apply {
                    put("source_station_id", stationId)
                    put("condition", condition.name)
                    if (destination == null) putNull("target_station_id") else put("target_station_id", destination)
                })
            }
        }
    }

    private fun validateStoredGameRoute(database: SQLiteDatabase, gameId: Long) {
        val stations = getStations(database, gameId)
        val idToPosition = stations.associate { it.id to it.position }
        val route = getGameRoute(database, gameId)
        val draft = GameRouteDraft(
            route.mode,
            route.startStationId?.let(idToPosition::get),
            route.transitions.map { edge ->
                RouteTransitionDraft(
                    idToPosition[edge.sourceStationId] ?: -1,
                    edge.condition,
                    edge.targetStationId?.let { idToPosition[it] ?: -1 }
                )
            }
        )
        GameRouteValidator.validationError(stations.map { GameRouteValidator.Node(it.position, it.tasks.size) }, draft)
            ?.let { throw UserMessageException(it) }
    }

    private fun routeDraftToModel(route: GameRouteDraft, stations: List<Station>): GameRoute = GameRoute(
        mode = route.mode,
        startStationId = route.startStationPosition?.let { stations.getOrNull(it)?.id },
        transitions = route.transitions.mapNotNull { transition ->
            stations.getOrNull(transition.sourceStationPosition)?.let { source ->
                com.qrhry.app.domain.RouteTransition(
                    source.id,
                    transition.condition,
                    transition.targetStationPosition?.let { stations.getOrNull(it)?.id }
                )
            }
        }
    )

    private fun getTasks(database: SQLiteDatabase, stationId: Long): List<StationTask> {
        val tasks = mutableListOf<StationTask>()
        database.rawQuery(
            "SELECT id, station_id, type, prompt, position, points, time_limit_seconds FROM tasks WHERE station_id = ? ORDER BY position",
            arrayOf(stationId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val taskId = cursor.getString(0)
                val stationIdValue = cursor.getLong(1)
                val type = runCatching { StationTaskType.valueOf(cursor.getString(2)) }
                    .getOrElse { throw UserMessageException(UserMessageKey.TASK_DEFINITION_INVALID) }
                val prompt = cursor.getString(3)
                val position = cursor.getInt(4)
                val points = cursor.getInt(5)
                val timeLimit = if (cursor.isNull(6)) null else cursor.getInt(6)
                if (!com.qrhry.app.domain.TaskTimerLimits.isValid(timeLimit)) throw UserMessageException(UserMessageKey.TASK_DEFINITION_INVALID)
                val options = getTaskOptions(database, taskId)
                tasks += when (type) {
                    StationTaskType.MULTIPLE_CHOICE -> {
                        if (options.size < 2 || options.count { it.isCorrect } != 1 ||
                            options.map { it.position } != options.indices.toList()
                        ) throw UserMessageException(UserMessageKey.TASK_DEFINITION_INVALID)
                        MultipleChoiceTask(taskId, stationIdValue, prompt, position, options, points, timeLimit)
                    }
                    StationTaskType.TRUE_FALSE -> {
                        val validTokens = options.map { it.text }.toSet() == setOf(TRUE_ANSWER_TOKEN, FALSE_ANSWER_TOKEN) &&
                            options.size == 2 && options.map { it.position } == listOf(0, 1)
                        val correct = options.singleOrNull { it.isCorrect }?.text
                        if (!validTokens || correct !in setOf(TRUE_ANSWER_TOKEN, FALSE_ANSWER_TOKEN)) {
                            throw UserMessageException(UserMessageKey.TASK_DEFINITION_INVALID)
                        }
                        TrueFalseTask(taskId, stationIdValue, prompt, position, correct == TRUE_ANSWER_TOKEN, points, timeLimit)
                    }
                    StationTaskType.SHORT_TEXT -> {
                        val correct = options.singleOrNull { it.isCorrect }?.text
                            ?: throw UserMessageException(UserMessageKey.TASK_DEFINITION_INVALID)
                        if (options.size != 1) throw UserMessageException(UserMessageKey.TASK_DEFINITION_INVALID)
                        ShortTextTask(taskId, stationIdValue, prompt, position, correct, points, timeLimit)
                    }
                }
            }
        }
        if (tasks.map { it.position } != tasks.indices.toList()) {
            throw UserMessageException(UserMessageKey.TASK_DEFINITION_INVALID)
        }
        return tasks
    }

    private fun getTaskOptions(database: SQLiteDatabase, taskId: String): List<TaskOption> {
        val options = mutableListOf<TaskOption>()
        database.rawQuery(
            "SELECT id, task_id, text, position, is_correct FROM task_options WHERE task_id = ? ORDER BY position",
            arrayOf(taskId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                options += TaskOption(
                    id = cursor.getString(0),
                    taskId = cursor.getString(1),
                    text = cursor.getString(2),
                    position = cursor.getInt(3),
                    isCorrect = cursor.getInt(4) != 0
                )
            }
        }
        return options
    }

    private fun replaceStationTasks(
        database: SQLiteDatabase,
        stationId: Long,
        gameId: Long,
        drafts: List<StationTaskDraft>
    ) {
        val current = getTasks(database, stationId)
        if (current.matchesDrafts(drafts)) return
        val hasActiveSession = database.rawQuery(
            "SELECT 1 FROM game_sessions WHERE game_id = ? AND status = 'IN_PROGRESS' AND is_test = 0 LIMIT 1",
            arrayOf(gameId.toString())
        ).use { it.moveToFirst() }
        if (hasActiveSession) throw UserMessageException(UserMessageKey.TASK_EDIT_ACTIVE_SESSION)

        val retainedIds = drafts.map { it.id }.toSet()
        current.filter { it.id in retainedIds }.forEach { existing ->
            val next = drafts.first { it.id == existing.id }
            if (existing.type != next.type) {
                val hasAttempts = database.rawQuery(
                    "SELECT 1 FROM task_attempts WHERE task_id = ? LIMIT 1",
                    arrayOf(existing.id)
                ).use { it.moveToFirst() }
                if (hasAttempts) throw UserMessageException(UserMessageKey.TASK_TYPE_CHANGE_HAS_ATTEMPTS)
            }
        }
        current.filter { it.id !in retainedIds }.forEach { task ->
            val hasAttempts = database.rawQuery(
                "SELECT 1 FROM task_attempts WHERE task_id = ? LIMIT 1",
                arrayOf(task.id)
            ).use { it.moveToFirst() }
            if (hasAttempts) throw UserMessageException(UserMessageKey.TASK_DELETE_HAS_ATTEMPTS)
        }

        database.execSQL("UPDATE tasks SET position = position + 100000 WHERE station_id = ?", arrayOf(stationId))
        drafts.forEach { draft ->
            val existing = current.firstOrNull { it.id == draft.id }
            if (existing == null) {
                database.insertOrThrow(
                    "tasks",
                    null,
                    ContentValues().apply {
                        put("id", draft.id)
                        put("station_id", stationId)
                        put("type", draft.type.name)
                        put("prompt", draft.prompt.trim())
                        put("position", draft.position)
                        put("points", draft.points)
                        if (draft.timeLimitSeconds == null) putNull("time_limit_seconds") else put("time_limit_seconds", draft.timeLimitSeconds)
                    }
                )
            } else {
                database.execSQL(
                    "UPDATE tasks SET type = ?, prompt = ?, position = ?, points = ?, time_limit_seconds = ? WHERE id = ? AND station_id = ?",
                    arrayOf(draft.type.name, draft.prompt.trim(), draft.position, draft.points, draft.timeLimitSeconds, draft.id, stationId)
                )
            }
            database.delete("task_options", "task_id = ?", arrayOf(draft.id))
            insertTaskOptions(database, draft)
        }
        current.filter { it.id !in retainedIds }.forEach { task ->
            database.delete("tasks", "id = ?", arrayOf(task.id))
        }
    }

    private fun List<StationTask>.matchesDrafts(drafts: List<StationTaskDraft>): Boolean =
        size == drafts.size && zip(drafts).all { (task, draft) ->
            if (task.id != draft.id || task.type != draft.type || task.prompt != draft.prompt.trim() ||
                task.position != draft.position || task.points != draft.points || task.timeLimitSeconds != draft.timeLimitSeconds
            ) return@all false
            when {
                task is MultipleChoiceTask && draft is MultipleChoiceTaskDraft ->
                    task.options.size == draft.options.size && task.options.zip(draft.options).all { (option, item) ->
                        option.id == item.id && option.text == item.text.trim() &&
                            option.position == item.position && option.isCorrect == item.isCorrect
                    }
                task is TrueFalseTask && draft is TrueFalseTaskDraft -> task.correctAnswer == draft.correctAnswer
                task is ShortTextTask && draft is ShortTextTaskDraft -> task.correctAnswer == draft.correctAnswer.trim()
                else -> false
            }
        }

    private fun insertStationTasks(
        database: SQLiteDatabase,
        stationId: Long,
        drafts: List<StationTaskDraft>
    ) {
        drafts.forEach { task ->
            database.insertOrThrow(
                "tasks",
                null,
                ContentValues().apply {
                    put("id", task.id)
                    put("station_id", stationId)
                    put("type", task.type.name)
                    put("prompt", task.prompt.trim())
                    put("position", task.position)
                    put("points", task.points)
                    if (task.timeLimitSeconds == null) putNull("time_limit_seconds") else put("time_limit_seconds", task.timeLimitSeconds)
                }
            )
            insertTaskOptions(database, task)
        }
    }

    private fun insertTaskOptions(database: SQLiteDatabase, task: StationTaskDraft) {
        val options = when (task) {
            is MultipleChoiceTaskDraft -> task.options
            is TrueFalseTaskDraft -> listOf(
                TaskOptionDraft(UUID.randomUUID().toString(), TRUE_ANSWER_TOKEN, 0, task.correctAnswer),
                TaskOptionDraft(UUID.randomUUID().toString(), FALSE_ANSWER_TOKEN, 1, !task.correctAnswer)
            )
            is ShortTextTaskDraft -> listOf(
                TaskOptionDraft(UUID.randomUUID().toString(), task.correctAnswer.trim(), 0, true)
            )
        }
        options.forEach { insertTaskOption(database, task.id, it) }
    }

    private fun StationTaskDraft.toTask(stationId: Long): StationTask = when (this) {
        is MultipleChoiceTaskDraft -> MultipleChoiceTask(
            id, stationId, prompt.trim(), position,
            options.map { TaskOption(it.id, id, it.text.trim(), it.position, it.isCorrect) }, points, timeLimitSeconds
        )
        is TrueFalseTaskDraft -> TrueFalseTask(id, stationId, prompt.trim(), position, correctAnswer, points, timeLimitSeconds)
        is ShortTextTaskDraft -> ShortTextTask(id, stationId, prompt.trim(), position, correctAnswer.trim(), points, timeLimitSeconds)
    }

    private fun insertTaskOption(database: SQLiteDatabase, taskId: String, option: TaskOptionDraft) {
        database.insertOrThrow(
            "task_options",
            null,
            ContentValues().apply {
                put("id", option.id)
                put("task_id", taskId)
                put("text", option.text.trim())
                put("position", option.position)
                put("is_correct", if (option.isCorrect) 1 else 0)
            }
        )
    }

    private fun getStationMedia(database: SQLiteDatabase, stationId: Long): List<StationMedia> {
        val items = mutableListOf<StationMedia>()
        database.rawQuery(
            """SELECT id, station_id, media_type, relative_path, mime_type,
                original_filename, checksum, byte_size, display_order
                FROM station_media WHERE station_id = ? ORDER BY display_order""",
            arrayOf(stationId.toString())
        ).use { cursor -> while (cursor.moveToNext()) items += cursor.toStationMedia() }
        return items
    }

    private fun getStationMedia(
        database: SQLiteDatabase,
        stationId: Long,
        mediaType: StationMediaType
    ): StationMedia? = database.rawQuery(
        """SELECT id, station_id, media_type, relative_path, mime_type,
            original_filename, checksum, byte_size, display_order
            FROM station_media WHERE station_id = ? AND media_type = ?""",
        arrayOf(stationId.toString(), mediaType.name)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toStationMedia() else null }

    private fun incrementContentVersion(database: SQLiteDatabase, gameId: Long) {
        database.execSQL(
            "UPDATE games SET content_version = content_version + 1, updated_at = ? WHERE id = ?",
            arrayOf(System.currentTimeMillis(), gameId)
        )
    }

    private fun isCanonicalUuid(value: String): Boolean = runCatching {
        UUID.fromString(value).toString() == value
    }.getOrDefault(false)

    private fun isSafeArchivePath(value: String): Boolean =
        value.startsWith("assets/") && !value.contains('\\') &&
            value.split('/').none { it.isBlank() || it == "." || it == ".." }

    private fun StationMedia.toContentValues(stationId: Long) = ContentValues().apply {
        put("id", id)
        put("station_id", stationId)
        put("media_type", mediaType.name)
        put("relative_path", relativePath)
        put("mime_type", mimeType)
        put("original_filename", originalFilename)
        put("checksum", checksum)
        put("byte_size", byteSize)
        put("display_order", if (mediaType == StationMediaType.IMAGE) 0 else 1)
    }

    private fun android.database.Cursor.toStation() = Station(
        id = getLong(0),
        gameId = getLong(1),
        title = getString(2),
        bodyText = getString(3),
        position = getInt(4),
        qrToken = getString(5)
    )

    private fun android.database.Cursor.toGameSession() = GameSession(
        id = getLong(0),
        gameId = getLong(1),
        status = GameSessionStatus.valueOf(getString(2)),
        createdAt = getLong(3),
        updatedAt = getLong(4),
        completedAt = if (isNull(5)) null else getLong(5),
        scoringMode = TaskScoringMode.valueOf(getString(6)),
        expectedStationId = if (columnCount > 7 && !isNull(7)) getLong(7) else null,
        isTest = columnCount > 8 && getInt(8) == 1,
        completedStationCount = if (columnCount > 9) getInt(9) else 0,
        totalStationCount = if (columnCount > 10) getInt(10) else 0
    )

    private fun android.database.Cursor.toCompletedSessionResult() = CompletedSessionResult(
        sessionId = getLong(0),
        gameId = getLong(1),
        gameTitle = getString(2),
        completedAt = if (isNull(3)) 0L else getLong(3),
        score = getLong(4),
        completedTaskCount = getInt(5),
        totalTaskCount = if (isNull(6)) null else getInt(6),
        completedStationCount = getInt(7),
        totalStationCount = if (isNull(8)) null else getInt(8)
    )

    private fun android.database.Cursor.toStationMedia() = StationMedia(
        id = getString(0),
        stationId = getLong(1),
        mediaType = StationMediaType.valueOf(getString(2)),
        relativePath = getString(3),
        mimeType = getString(4),
        originalFilename = if (isNull(5)) null else getString(5),
        checksum = getString(6),
        byteSize = getLong(7),
        displayOrder = getInt(8)
    )

    private fun SQLiteDatabase.beginTransactionAndInsertGame(draft: GameDraft): Long {
        beginTransaction()
        try {
            val gameId = insertOrThrow(
                "games",
                null,
                ContentValues().apply {
                    put("title", draft.title.trim())
                    put("game_uuid", UUID.randomUUID().toString())
                    put("updated_at", System.currentTimeMillis())
                    put("scoring_mode", draft.scoringMode.name)
                }
            )
            draft.stations.forEachIndexed { index, station ->
                val stationId = insertOrThrow(
                    "stations",
                    null,
                    ContentValues().apply {
                        put("game_id", gameId)
                        put("title", station.title.trim())
                        put("body_text", station.bodyText.trim())
                        put("position", index)
                        put("qr_token", UUID.randomUUID().toString())
                    }
                )
                insertStationTasks(this, stationId, station.tasks)
            }
            setTransactionSuccessful()
            return gameId
        } finally {
            endTransaction()
        }
    }
}

private const val TRUE_ANSWER_TOKEN = "TRUE"
private const val FALSE_ANSWER_TOKEN = "FALSE"

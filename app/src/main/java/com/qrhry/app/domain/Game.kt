package com.qrhry.app.domain

import java.util.Locale

data class Game(
    val id: Long,
    val title: String,
    val stations: List<Station>,
    val gameUuid: String = "",
    val contentVersion: Int = 1,
    val updatedAt: Long = 0L,
    val scoringMode: TaskScoringMode = TaskScoringMode.EVENTUAL_CORRECT,
    val route: GameRoute = GameRoute()
)

enum class GameProgressionMode { LINEAR, BRANCHED }
enum class RouteCondition { CORRECT, INCORRECT, INFO }

data class RouteTransition(
    val sourceStationId: Long,
    val condition: RouteCondition,
    /** A null destination is an explicit end of the game. */
    val targetStationId: Long?
)

data class GameRoute(
    val mode: GameProgressionMode = GameProgressionMode.LINEAR,
    val startStationId: Long? = null,
    val transitions: List<RouteTransition> = emptyList()
)

/** Route editor/archive draft addresses stations by their stable position within the game. */
data class GameRouteDraft(
    val mode: GameProgressionMode,
    val startStationPosition: Int?,
    val transitions: List<RouteTransitionDraft>
)

data class RouteTransitionDraft(
    val sourceStationPosition: Int,
    val condition: RouteCondition,
    val targetStationPosition: Int?
)

enum class TaskScoringMode {
    EVENTUAL_CORRECT,
    FIRST_TRY_ONLY
}

data class Station(
    val id: Long,
    val gameId: Long,
    val title: String,
    val bodyText: String,
    val position: Int,
    val qrToken: String,
    val media: List<StationMedia> = emptyList(),
    val tasks: List<StationTask> = emptyList()
)

enum class StationTaskType {
    MULTIPLE_CHOICE,
    TRUE_FALSE,
    SHORT_TEXT
}

sealed interface StationTask {
    val id: String
    val stationId: Long
    val prompt: String
    val position: Int
    val points: Int
    val type: StationTaskType
    val timeLimitSeconds: Int?
}

data class MultipleChoiceTask(
    override val id: String,
    override val stationId: Long,
    override val prompt: String,
    override val position: Int,
    val options: List<TaskOption>,
    override val points: Int = 100,
    override val timeLimitSeconds: Int? = null
) : StationTask {
    override val type: StationTaskType = StationTaskType.MULTIPLE_CHOICE
}

data class TrueFalseTask(
    override val id: String,
    override val stationId: Long,
    override val prompt: String,
    override val position: Int,
    val correctAnswer: Boolean,
    override val points: Int = 100,
    override val timeLimitSeconds: Int? = null
) : StationTask {
    override val type: StationTaskType = StationTaskType.TRUE_FALSE
}

data class ShortTextTask(
    override val id: String,
    override val stationId: Long,
    override val prompt: String,
    override val position: Int,
    val correctAnswer: String,
    override val points: Int = 100,
    override val timeLimitSeconds: Int? = null
) : StationTask {
    override val type: StationTaskType = StationTaskType.SHORT_TEXT
}

data class TaskOption(
    val id: String,
    val taskId: String,
    val text: String,
    val position: Int,
    val isCorrect: Boolean
)

sealed interface StationTaskDraft {
    val id: String
    val prompt: String
    val position: Int
    val points: Int
    val type: StationTaskType
    val timeLimitSeconds: Int?
}

data class MultipleChoiceTaskDraft(
    override val id: String,
    override val prompt: String,
    override val position: Int,
    val options: List<TaskOptionDraft>,
    override val points: Int = 100,
    override val timeLimitSeconds: Int? = null
) : StationTaskDraft {
    override val type: StationTaskType = StationTaskType.MULTIPLE_CHOICE
}

data class TrueFalseTaskDraft(
    override val id: String,
    override val prompt: String,
    override val position: Int,
    val correctAnswer: Boolean,
    override val points: Int = 100,
    override val timeLimitSeconds: Int? = null
) : StationTaskDraft {
    override val type: StationTaskType = StationTaskType.TRUE_FALSE
}

data class ShortTextTaskDraft(
    override val id: String,
    override val prompt: String,
    override val position: Int,
    val correctAnswer: String,
    override val points: Int = 100,
    override val timeLimitSeconds: Int? = null
) : StationTaskDraft {
    override val type: StationTaskType = StationTaskType.SHORT_TEXT
}

data class TaskOptionDraft(
    val id: String,
    val text: String,
    val position: Int,
    val isCorrect: Boolean
)

sealed interface TaskAnswer {
    data class Option(val optionId: String) : TaskAnswer
    data class BooleanValue(val value: Boolean) : TaskAnswer
    data class TextValue(val value: String) : TaskAnswer
}

data class StationVisit(
    val sessionId: Long,
    val stationId: Long,
    val visitedAt: Long,
    val completedAt: Long?
) {
    val isCompleted: Boolean
        get() = completedAt != null
}

data class TaskAttempt(
    val id: String,
    val sessionId: Long,
    val taskId: String,
    val selectedOptionId: String?,
    val selectedOptionTextSnapshot: String,
    val promptTextSnapshot: String,
    val correctness: Boolean?,
    val selectedAt: Long,
    val submittedAt: Long?,
    val awardedPoints: Int = 0,
    val isFinalized: Boolean = false,
    val isTimedOut: Boolean = false
) {
    val isPending: Boolean
        get() = submittedAt == null
}

data class TaskProgress(
    val task: StationTask,
    val attempts: List<TaskAttempt>,
    val pendingAttempt: TaskAttempt?,
    val isCompleted: Boolean,
    val deadlineAt: Long? = null
) {
    val lastSubmittedAttempt: TaskAttempt?
        get() = attempts.lastOrNull { it.submittedAt != null }

    val awardedPoints: Int
        get() = attempts.firstOrNull { it.correctness == true && it.submittedAt != null }?.awardedPoints ?: 0

    val isSkipped: Boolean
        get() = isCompleted && attempts.none { it.correctness == true && it.submittedAt != null }

    val hasIncorrectSubmission: Boolean
        get() = attempts.any { it.correctness == false && it.submittedAt != null }
}

object TaskTimerLimits {
    const val MIN_SECONDS = 10
    const val MAX_SECONDS = 1800

    fun isValid(seconds: Int?): Boolean = seconds == null || seconds in MIN_SECONDS..MAX_SECONDS

    fun remainingSeconds(deadlineAtMillis: Long, nowMillis: Long): Int =
        (((deadlineAtMillis - nowMillis).coerceAtLeast(0L) + 999L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    fun format(seconds: Int): String = String.format(
        Locale.ROOT, "%02d:%02d", seconds.coerceAtLeast(0) / 60, seconds.coerceAtLeast(0) % 60
    )
}

enum class StationMediaType {
    IMAGE,
    AUDIO
}

data class StationMedia(
    val id: String,
    val stationId: Long,
    val mediaType: StationMediaType,
    val relativePath: String,
    val mimeType: String,
    val originalFilename: String?,
    val checksum: String,
    val byteSize: Long,
    val displayOrder: Int,
    val localPath: String? = null,
    val isAvailable: Boolean = true
)

data class GameDraft(
    val title: String,
    val stations: List<StationDraft>,
    val scoringMode: TaskScoringMode = TaskScoringMode.EVENTUAL_CORRECT
)

data class StationDraft(
    val title: String,
    val bodyText: String,
    val tasks: List<StationTaskDraft> = emptyList()
)

data class StationQrLookup(
    val gameTitle: String,
    val station: Station
)

enum class GameSessionStatus {
    IN_PROGRESS,
    COMPLETED
}

data class GameSession(
    val id: Long,
    val gameId: Long,
    val status: GameSessionStatus,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long?,
    val scoringMode: TaskScoringMode = TaskScoringMode.EVENTUAL_CORRECT,
    val expectedStationId: Long? = null,
    val isTest: Boolean = false,
    val completedStationCount: Int = 0,
    val totalStationCount: Int = 0
)

data class CompletedSessionResult(
    val sessionId: Long,
    val gameId: Long,
    val gameTitle: String,
    val completedAt: Long,
    val score: Long,
    val completedTaskCount: Int,
    val totalTaskCount: Int?,
    val completedStationCount: Int,
    val totalStationCount: Int?
)

data class SessionProgress(
    val session: GameSession,
    val gameTitle: String,
    val stations: List<Station>,
    val visitedStationIds: Set<Long>,
    val nextStation: Station?,
    val completedStationIds: Set<Long> = emptySet(),
    val stationVisits: List<StationVisit> = emptyList(),
    val currentStation: Station? = null,
    val taskProgress: List<TaskProgress> = emptyList(),
    val score: Long = 0L,
    val completedTaskCount: Int = 0,
    val resultTotalTaskCount: Int? = null,
    val resultTotalStationCount: Int? = null,
    val routeMode: GameProgressionMode = GameProgressionMode.LINEAR
) {
    val completedStationCount: Int
        get() = completedStationIds.size

    val totalStationCount: Int
        get() = stations.size
}

sealed interface StationScanResult {
    data class Accepted(
        val station: Station,
        val progress: SessionProgress,
        val resumed: Boolean = false
    ) : StationScanResult
    data object UnknownQr : StationScanResult
    data class WrongGame(val station: Station) : StationScanResult
    data class OutOfOrder(val expectedStation: Station, val scannedStation: Station) : StationScanResult
    data class AlreadyVisited(val station: Station, val progress: SessionProgress) : StationScanResult
    data object SessionCompleted : StationScanResult
    data object SessionUnavailable : StationScanResult
}

sealed interface TaskSubmissionResult {
    data class Submitted(
        val isCorrect: Boolean,
        val progress: SessionProgress,
        val pointsAwarded: Int = 0
    ) : TaskSubmissionResult
    data class TimedOut(val progress: SessionProgress) : TaskSubmissionResult
    data object NoPendingSelection : TaskSubmissionResult
    data object TaskAlreadyCompleted : TaskSubmissionResult
    data object TaskUnavailable : TaskSubmissionResult
    data object SessionUnavailable : TaskSubmissionResult
}

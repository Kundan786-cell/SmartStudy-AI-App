package com.example.data.export

import com.squareup.moshi.JsonClass

/**
 * Versioned portable JSON backup schema for SmartStudy AI (Task 6B.4.2).
 *
 * Schema contract & future import compatibility expectations:
 * - [formatVersion]: Monotonically increasing integer schema version (currently `1`). Incremented
 *   only when breaking structural or semantic changes are introduced. Future importers must reject
 *   unsupported future major versions cleanly without modifying the local Room database.
 * - [formatId]: Constant schema magic identifier (`"smartstudy.backup"`). Importers must validate
 *   this exact value before parsing payload tables.
 * - [exportedAt] / [exportedAtEpochMillis]: ISO-8601 UTC timestamp and corresponding epoch millis
 *   (`>= 0`).
 * - [roomSchemaVersion]: SQLite `PRAGMA user_version` (`2` at v2 schema). Future importers must
 *   check `roomSchemaVersion <= appSchemaVersion` and apply any required versioned table mapping
 *   before writing into Room.
 * - [recordCounts]: Exact element counts for every table array under [data]. Importers must verify
 *   `recordCounts` equals the actual parsed array lengths to detect truncated files.
 * - [data]: Snapshot of all seven Room entities (`user_profile`, `subjects`, `chapters`, `tasks`,
 *   `backlogs`, `study_logs`, `chat_messages`), preserving primary keys, timestamps, explicit JSON
 *   `null` values, foreign references, and detached study logs (`taskId = null`).
 */
@JsonClass(generateAdapter = true)
data class StudyDataExportDocument(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val formatId: String = FORMAT_ID,
    val exportedAt: String,
    val exportedAtEpochMillis: Long,
    val roomSchemaVersion: Int,
    val recordCounts: ExportRecordCounts,
    val data: ExportTablesData
) {
    companion object {
        const val CURRENT_FORMAT_VERSION = 1
        const val FORMAT_ID = "smartstudy.backup"

        val ALLOWED_TOP_LEVEL_KEYS = setOf(
            "formatVersion",
            "formatId",
            "exportedAt",
            "exportedAtEpochMillis",
            "roomSchemaVersion",
            "recordCounts",
            "data"
        )

        val ALLOWED_DATA_KEYS = setOf(
            "userProfiles",
            "subjects",
            "chapters",
            "tasks",
            "backlogs",
            "studyLogs",
            "chatMessages"
        )
    }
}

@JsonClass(generateAdapter = true)
data class ExportRecordCounts(
    val userProfiles: Int,
    val subjects: Int,
    val chapters: Int,
    val tasks: Int,
    val backlogs: Int,
    val studyLogs: Int,
    val chatMessages: Int
) {
    val totalRecords: Int
        get() = userProfiles + subjects + chapters + tasks + backlogs + studyLogs + chatMessages
}

@JsonClass(generateAdapter = true)
data class ExportTablesData(
    val userProfiles: List<ExportUserProfile>,
    val subjects: List<ExportSubject>,
    val chapters: List<ExportChapter>,
    val tasks: List<ExportTask>,
    val backlogs: List<ExportBacklog>,
    val studyLogs: List<ExportStudyLog>,
    val chatMessages: List<ExportChatMessage>
)

/**
 * Mirrors `user_profile`.
 * Field constraints:
 * - [id]: Primary key (typically `1`).
 * - [grade]: `"11"`, `"12"`, or `"Dropper"`.
 * - [stream]: `"PCM"`, `"PCB"`, or `"PCMB"`.
 * - [targetExams] / [productiveTimeSlots]: Comma-separated identifier lists.
 * - [dailyTargetHours]: Positive finite float; [breakPreferenceMinutes], [streakCurrent],
 *   [streakLongest]: non-negative integers.
 * - [lastActiveDate]: `YYYY-MM-DD` or `""`.
 */
@JsonClass(generateAdapter = true)
data class ExportUserProfile(
    val id: Long,
    val displayName: String,
    val grade: String,
    val stream: String,
    val targetExams: String,
    val targetYear: Int,
    val schoolOrCoaching: String,
    val dailyTargetHours: Float,
    val productiveTimeSlots: String,
    val breakPreferenceMinutes: Int,
    val streakCurrent: Int,
    val streakLongest: Int,
    val lastActiveDate: String,
    val onboardingCompleted: Boolean
)

/** Mirrors `subjects`. [id] is a stable subject key (e.g., `"physics"`). */
@JsonClass(generateAdapter = true)
data class ExportSubject(
    val id: String,
    val name: String,
    val colorHex: String,
    val iconName: String,
    val totalChapters: Int,
    val completedChapters: Int,
    val priorityScore: Int
)

/**
 * Mirrors `chapters`.
 * [subjectId] references `subjects.id`.
 * [weightageInTargetExam]: `"HIGH"`, `"MEDIUM"`, `"LOW"`.
 * [status]: `"NOT_STARTED"`, `"THEORY_IN_PROGRESS"`, `"PRACTICE_PENDING"`,
 * `"REVISION_PENDING"`, `"MASTERED"`.
 * [confidenceLevel]: `1..5`.
 */
@JsonClass(generateAdapter = true)
data class ExportChapter(
    val id: String,
    val subjectId: String,
    val name: String,
    val classLevel: String,
    val weightageInTargetExam: String,
    val status: String,
    val confidenceLevel: Int,
    val keyFormulaSummary: String
)

/**
 * Mirrors `tasks`.
 * [subjectId] references `subjects.id`; [chapterId] optionally references `chapters.id`;
 * [backlogReferenceId] optionally references `backlogs.id`.
 * [scheduledDate]: `YYYY-MM-DD`; [scheduledStartTime]: `HH:mm` or `null`.
 * [taskType]: `"THEORY"`, `"PROBLEM_SOLVING"`, `"REVISION"`, `"MOCK_TEST"`.
 * [priority]: `"LOW"`, `"MEDIUM"`, `"HIGH"`, `"CRITICAL"`.
 * [status]: `"PENDING"`, `"IN_PROGRESS"`, `"COMPLETED"`, `"MISSED"`.
 */
@JsonClass(generateAdapter = true)
data class ExportTask(
    val id: Long,
    val subjectId: String,
    val chapterId: String?,
    val title: String,
    val description: String,
    val taskType: String,
    val priority: String,
    val status: String,
    val scheduledDate: String,
    val scheduledStartTime: String?,
    val estimatedMinutes: Int,
    val actualMinutesSpent: Int,
    val isBacklog: Boolean,
    val backlogReferenceId: String?,
    val createdAt: Long,
    val completedAt: Long?
)

/**
 * Mirrors `backlogs`.
 * [subjectId] references `subjects.id`.
 * [urgency]: `"CRITICAL"`, `"HIGH"`, `"MODERATE"`.
 * [difficulty]: `"EASY"`, `"MODERATE"`, `"HARD"`.
 * [status]: `"UNRESOLVED"`, `"SCHEDULED"`, `"PARTIALLY_RECOVERED"`, `"CLEARED"`.
 * [scheduledRecoveryDate]: `YYYY-MM-DD` or `null`.
 * [createdReason]: `"MISSED_DEADLINE"`, `"UNATTENDED_COACHING"`, `"MANUAL_ENTRY"`.
 */
@JsonClass(generateAdapter = true)
data class ExportBacklog(
    val id: String,
    val subjectId: String,
    val chapterName: String,
    val topicTitle: String,
    val urgency: String,
    val difficulty: String,
    val estimatedHoursToClear: Float,
    val recoveredHours: Float,
    val status: String,
    val scheduledRecoveryDate: String?,
    val createdReason: String,
    val createdAt: Long
)

/**
 * Mirrors `study_logs`.
 * [taskId] optionally references `tasks.id` and may be `null` for standalone Pomodoro sessions or
 * historical logs preserved after task deletion.
 * [sessionDate]: `YYYY-MM-DD`; [timestamp]: epoch milliseconds.
 */
@JsonClass(generateAdapter = true)
data class ExportStudyLog(
    val id: Long,
    val taskId: Long?,
    val subjectId: String,
    val sessionMinutes: Int,
    val sessionDate: String,
    val timestamp: Long
)

/**
 * Mirrors `chat_messages`.
 * [role]: `"user"` or `"model"`; [timestamp]: epoch milliseconds.
 */
@JsonClass(generateAdapter = true)
data class ExportChatMessage(
    val id: Long,
    val role: String,
    val content: String,
    val timestamp: Long
)

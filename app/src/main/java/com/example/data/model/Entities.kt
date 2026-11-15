package com.example.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "user_profile")
data class UserProfileEntity(
    @PrimaryKey val id: Long = 1L,
    val displayName: String = "Student",
    val grade: String = "12", // 11, 12, Dropper
    val stream: String = "PCM", // PCM, PCB, PCMB
    val targetExams: String = "JEE_MAIN,CBSE", // comma-separated
    val targetYear: Int = 2026,
    val schoolOrCoaching: String = "Allen / Self-Study",
    val dailyTargetHours: Float = 6.5f,
    val productiveTimeSlots: String = "EARLY_MORNING,EVENING,LATE_NIGHT", // comma-separated
    val breakPreferenceMinutes: Int = 10,
    val streakCurrent: Int = 1,
    val streakLongest: Int = 1,
    val lastActiveDate: String = "",
    val onboardingCompleted: Boolean = false
)

@Entity(tableName = "subjects")
data class SubjectEntity(
    @PrimaryKey val id: String, // physics, chemistry, mathematics, biology
    val name: String,
    val colorHex: String,
    val iconName: String,
    val totalChapters: Int,
    val completedChapters: Int,
    val priorityScore: Int // 1 (lowest) to 5 (highest urgency)
)

@Entity(
    tableName = "chapters",
    indices = [
        Index(value = ["subjectId"], name = "idx_chapters_subject_id")
    ]
)
data class ChapterEntity(
    @PrimaryKey val id: String,
    val subjectId: String,
    val name: String,
    val classLevel: String, // 11, 12
    val weightageInTargetExam: String, // HIGH, MEDIUM, LOW
    val status: String, // NOT_STARTED, THEORY_IN_PROGRESS, PRACTICE_PENDING, REVISION_PENDING, MASTERED
    val confidenceLevel: Int, // 1 to 5
    val keyFormulaSummary: String = ""
)

@Entity(
    tableName = "tasks",
    indices = [
        Index(value = ["scheduledDate"], name = "idx_tasks_scheduled_date"),
        Index(value = ["backlogReferenceId"], name = "idx_tasks_backlog_reference_id"),
        Index(value = ["status", "scheduledDate"], name = "idx_tasks_status_scheduled_date")
    ]
)
data class TaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val subjectId: String,
    val chapterId: String? = null,
    val title: String,
    val description: String = "",
    val taskType: String = "THEORY", // THEORY, PROBLEM_SOLVING, REVISION, MOCK_TEST
    val priority: String = "MEDIUM", // LOW, MEDIUM, HIGH, CRITICAL
    val status: String = "PENDING", // PENDING, IN_PROGRESS, COMPLETED, MISSED
    val scheduledDate: String, // YYYY-MM-DD
    val scheduledStartTime: String? = "08:00", // HH:mm
    val estimatedMinutes: Int = 60,
    val actualMinutesSpent: Int = 0,
    val isBacklog: Boolean = false,
    val backlogReferenceId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null
)

@Entity(tableName = "backlogs")
data class BacklogEntity(
    @PrimaryKey val id: String,
    val subjectId: String,
    val chapterName: String,
    val topicTitle: String,
    val urgency: String = "HIGH", // CRITICAL, HIGH, MODERATE
    val difficulty: String = "MODERATE", // EASY, MODERATE, HARD
    val estimatedHoursToClear: Float = 3.0f,
    val recoveredHours: Float = 0f,
    val status: String = "UNRESOLVED", // UNRESOLVED, SCHEDULED, PARTIALLY_RECOVERED, CLEARED
    val scheduledRecoveryDate: String? = null,
    val createdReason: String = "MISSED_DEADLINE", // MISSED_DEADLINE, UNATTENDED_COACHING, MANUAL_ENTRY
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "study_logs",
    indices = [
        Index(value = ["taskId"], name = "idx_study_logs_task_id"),
        Index(value = ["sessionDate"], name = "idx_study_logs_session_date")
    ]
)
data class StudyLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: Long? = null,
    val subjectId: String,
    val sessionMinutes: Int,
    val sessionDate: String, // YYYY-MM-DD
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "chat_messages")
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val role: String, // user, model
    val content: String,
    val timestamp: Long = System.currentTimeMillis()
)

package com.example.data.db

import androidx.room.*
import com.example.data.model.*
import kotlinx.coroutines.flow.Flow

@Dao
interface UserProfileDao {
    @Query("SELECT * FROM user_profile WHERE id = 1 LIMIT 1")
    fun getProfileFlow(): Flow<UserProfileEntity?>

    @Query("SELECT * FROM user_profile WHERE id = 1 LIMIT 1")
    suspend fun getProfile(): UserProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(profile: UserProfileEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOrAbort(profile: UserProfileEntity)

    @Query("DELETE FROM user_profile")
    suspend fun deleteAll()
}

@Dao
interface SubjectDao {
    @Query("SELECT * FROM subjects")
    fun getAllSubjects(): Flow<List<SubjectEntity>>

    @Query("SELECT * FROM subjects")
    suspend fun getAllSubjectsSync(): List<SubjectEntity>

    @Query("SELECT * FROM subjects WHERE id = :id LIMIT 1")
    suspend fun getSubjectById(id: String): SubjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(subjects: List<SubjectEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAllOrAbort(subjects: List<SubjectEntity>)

    @Query("DELETE FROM subjects")
    suspend fun deleteAll()

    @Update
    suspend fun updateSubject(subject: SubjectEntity)
}

@Dao
interface ChapterDao {
    @Query("SELECT * FROM chapters WHERE subjectId = :subjectId")
    fun getChaptersForSubject(subjectId: String): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapters WHERE subjectId = :subjectId")
    suspend fun getChaptersForSubjectSync(subjectId: String): List<ChapterEntity>

    @Query("SELECT * FROM chapters")
    fun getAllChapters(): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapters")
    suspend fun getAllChaptersSync(): List<ChapterEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(chapters: List<ChapterEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAllOrAbort(chapters: List<ChapterEntity>)

    @Query("DELETE FROM chapters")
    suspend fun deleteAll()

    @Query("SELECT * FROM chapters WHERE id = :id LIMIT 1")
    suspend fun getChapterByIdSync(id: String): ChapterEntity?

    @Query("UPDATE chapters SET confidenceLevel = :confidenceLevel WHERE id = :id")
    suspend fun updateChapterConfidence(id: String, confidenceLevel: Int): Int

    @Query("UPDATE chapters SET status = :status WHERE id = :id")
    suspend fun updateChapterStatusOnly(id: String, status: String): Int
}

@Dao
interface TaskDao {
    @Query("SELECT * FROM tasks WHERE scheduledDate = :date ORDER BY scheduledStartTime ASC, id ASC")
    fun getTasksForDate(date: String): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks ORDER BY scheduledDate DESC, scheduledStartTime ASC, id DESC")
    fun getAllTasks(): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks ORDER BY scheduledDate DESC, scheduledStartTime ASC, id DESC")
    suspend fun getAllTasksSync(): List<TaskEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTask(task: TaskEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTasks(tasks: List<TaskEntity>): List<Long>

    @Update
    suspend fun updateTask(task: TaskEntity)

    @Query("SELECT * FROM tasks WHERE id = :id LIMIT 1")
    suspend fun getTaskById(id: Long): TaskEntity?

    @Query("SELECT * FROM tasks WHERE scheduledDate >= :startDate ORDER BY scheduledDate ASC, scheduledStartTime ASC, id ASC")
    suspend fun getTasksFromDateSync(startDate: String): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE scheduledDate < :todayDate AND backlogReferenceId IS NOT NULL AND status IN ('PENDING', 'IN_PROGRESS') ORDER BY scheduledDate ASC, scheduledStartTime ASC, id ASC")
    suspend fun getOverdueActiveBacklogTasksSync(todayDate: String): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE backlogReferenceId = :backlogId")
    suspend fun getTasksForBacklogSync(backlogId: String): List<TaskEntity>

    @Delete
    suspend fun deleteTask(task: TaskEntity)

    @Query("DELETE FROM tasks")
    suspend fun deleteAll()
}

@Dao
interface BacklogDao {
    @Query("SELECT * FROM backlogs ORDER BY CASE urgency WHEN 'CRITICAL' THEN 1 WHEN 'HIGH' THEN 2 ELSE 3 END, createdAt DESC")
    fun getAllBacklogs(): Flow<List<BacklogEntity>>

    @Query("SELECT * FROM backlogs ORDER BY CASE urgency WHEN 'CRITICAL' THEN 1 WHEN 'HIGH' THEN 2 ELSE 3 END, createdAt DESC")
    suspend fun getAllBacklogsSync(): List<BacklogEntity>

    @Query("SELECT * FROM backlogs WHERE status != 'CLEARED'")
    fun getActiveBacklogs(): Flow<List<BacklogEntity>>

    @Query("SELECT * FROM backlogs WHERE id = :id LIMIT 1")
    suspend fun getBacklogById(id: String): BacklogEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertBacklog(backlog: BacklogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(backlogs: List<BacklogEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAllOrAbort(backlogs: List<BacklogEntity>)

    @Query("DELETE FROM backlogs")
    suspend fun deleteAll()

    @Update
    suspend fun updateBacklog(backlog: BacklogEntity)

    @Delete
    suspend fun deleteBacklog(backlog: BacklogEntity)
}

@Dao
interface StudyLogDao {
    @Query("SELECT * FROM study_logs WHERE sessionDate = :date")
    fun getLogsForDate(date: String): Flow<List<StudyLogEntity>>

    @Query("SELECT * FROM study_logs ORDER BY timestamp DESC")
    fun getAllLogs(): Flow<List<StudyLogEntity>>

    @Query("SELECT * FROM study_logs ORDER BY timestamp DESC")
    suspend fun getAllLogsSync(): List<StudyLogEntity>

    @Query("SELECT * FROM study_logs WHERE taskId = :taskId")
    suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity>

    @Query("SELECT * FROM study_logs WHERE taskId IN (:taskIds)")
    suspend fun getLogsForTaskIds(taskIds: List<Long>): List<StudyLogEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLog(log: StudyLogEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLogsOrAbort(logs: List<StudyLogEntity>)

    @Query("DELETE FROM study_logs")
    suspend fun deleteAll()

    @Query("UPDATE study_logs SET taskId = NULL WHERE taskId = :taskId")
    suspend fun detachLogsFromTask(taskId: Long)

    @Query("DELETE FROM study_logs WHERE id = :logId")
    suspend fun deleteLogById(logId: Long)
}

@Dao
interface ChatDao {
    @Query("SELECT * FROM chat_messages ORDER BY timestamp ASC")
    fun getAllMessages(): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages ORDER BY timestamp ASC")
    suspend fun getAllMessagesSync(): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: ChatMessageEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessagesOrAbort(messages: List<ChatMessageEntity>)

    @Query("DELETE FROM chat_messages")
    suspend fun clearHistory()
}

package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.model.*

@Database(
    entities = [
        UserProfileEntity::class,
        SubjectEntity::class,
        ChapterEntity::class,
        TaskEntity::class,
        BacklogEntity::class,
        StudyLogEntity::class,
        ChatMessageEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userProfileDao(): UserProfileDao
    abstract fun subjectDao(): SubjectDao
    abstract fun chapterDao(): ChapterDao
    abstract fun taskDao(): TaskDao
    abstract fun backlogDao(): BacklogDao
    abstract fun studyLogDao(): StudyLogDao
    abstract fun chatDao(): ChatDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_chapters_subject_id` ON `chapters` (`subjectId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_tasks_scheduled_date` ON `tasks` (`scheduledDate`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_tasks_backlog_reference_id` ON `tasks` (`backlogReferenceId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_tasks_status_scheduled_date` ON `tasks` (`status`, `scheduledDate`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_study_logs_task_id` ON `study_logs` (`taskId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_study_logs_session_date` ON `study_logs` (`sessionDate`)"
                )
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "smartstudy_db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}

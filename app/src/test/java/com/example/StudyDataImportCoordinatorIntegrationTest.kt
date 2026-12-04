package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTableLockedException
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.export.CleanupStatus
import com.example.data.export.ExportBacklog
import com.example.data.export.ExportChapter
import com.example.data.export.ExportChatMessage
import com.example.data.export.ExportRecordCounts
import com.example.data.export.ExportStudyLog
import com.example.data.export.ExportSubject
import com.example.data.export.ExportTablesData
import com.example.data.export.ExportTask
import com.example.data.export.ExportUserProfile
import com.example.data.export.ImportProfileSummary
import com.example.data.export.StagedBackupPreview
import com.example.data.export.StagedFileIntegrityResult
import com.example.data.export.StudyDataExportDocument
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyExportFailureReason
import com.example.data.export.StudyExportResult
import com.example.data.export.StudyImportExecuteResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportPrepareResult
import com.example.data.export.StudyImportSessionPreview
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.StudyRepository
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class StudyDataImportCoordinatorIntegrationTest {

    private lateinit var context: Context
    private lateinit var cacheRoot: File
    private val openDatabases = mutableListOf<AppDatabase>()
    private val moshi: Moshi = Moshi.Builder().build()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cacheRoot = File(context.cacheDir, "import_coord_tests_${System.nanoTime()}").apply { mkdirs() }
        IntegrationSafDocumentsProvider.reset()
        registerSafProvider()
    }

    @After
    fun tearDown() {
        openDatabases.forEach { db ->
            runCatching { db.close() }
        }
        openDatabases.clear()
        cacheRoot.deleteRecursively()
        IntegrationSafDocumentsProvider.reset()
    }

    private fun newInMemoryDb(): AppDatabase {
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also { openDatabases.add(it) }
    }

    private fun newWalFileBackedDb(dbFile: File): AppDatabase {
        return Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
            .also { openDatabases.add(it) }
    }

    private fun newRepository(
        database: AppDatabase,
        beforeStreamReadInTransactionHook: ((File) -> Unit)? = null,
        beforeBatchInsertHook: (suspend (tableName: String, batchIndex: Int) -> Unit)? = null
    ): StudyRepository {
        return StudyRepository(
            database = database,
            ioDispatcher = Dispatchers.IO,
            aiResponseProvider = { Result.success("Test AI reply") },
            importerFactory = { cacheDir ->
                StudyDataImporter(
                    cacheDir = cacheDir,
                    ioDispatcher = Dispatchers.IO,
                    inputStreamWrapper = null,
                    beforeStreamReadInTransactionHook = beforeStreamReadInTransactionHook,
                    beforeBatchInsertHook = beforeBatchInsertHook
                )
            }
        )
    }

    private fun importsDir(): File = File(cacheRoot, StudyDataImporter.IMPORTS_CACHE_DIR_NAME)

    private fun assertNoStagedFilesRemain() {
        val dir = importsDir()
        if (dir.exists()) {
            val remaining = dir.listFiles()?.toList().orEmpty()
            assertTrue("Expected no staged files to remain, found: $remaining", remaining.isEmpty())
        }
    }

    private fun registerSafProvider() {
        val providerInfo = ProviderInfo().apply {
            authority = TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = IntegrationSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(IntegrationSafDocumentsProvider::class.java).create(providerInfo)
        val resolveInfo = ResolveInfo().apply {
            this.providerInfo = providerInfo
        }
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            resolveInfo
        )
    }

    private suspend fun seedSampleDatasetA(database: AppDatabase): FullDbSnapshot {
        val profile = UserProfileEntity(
            id = 1L,
            displayName = "Ananya Verma",
            grade = "12",
            stream = "PCM",
            targetExams = "JEE_MAIN,JEE_ADVANCED,CBSE",
            targetYear = 2027,
            schoolOrCoaching = "FIITJEE South Delhi",
            dailyTargetHours = 8.0f,
            productiveTimeSlots = "EARLY_MORNING,EVENING",
            breakPreferenceMinutes = 15,
            streakCurrent = 12,
            streakLongest = 18,
            lastActiveDate = "2026-04-01",
            onboardingCompleted = true
        )
        val subjects = listOf(
            SubjectEntity("physics", "Physics", "#3B82F6", "atom", 2, 1, 5),
            SubjectEntity("chemistry", "Chemistry", "#10B981", "flask", 1, 0, 4)
        )
        val chapters = listOf(
            ChapterEntity("phy_rot", "physics", "Rotational Motion", "12", "HIGH", "MASTERED", 5, "tau = I * alpha"),
            ChapterEntity("phy_opt", "physics", "Ray Optics", "12", "MEDIUM", "PRACTICE_PENDING", 3, "1/f = 1/v - 1/u"),
            ChapterEntity("chem_goc", "chemistry", "General Organic Chemistry", "11", "HIGH", "THEORY_IN_PROGRESS", 4, "+I > -I")
        )
        val backlogs = listOf(
            BacklogEntity(
                id = "bl_rot_1",
                subjectId = "physics",
                chapterName = "Rotational Motion",
                topicTitle = "Rolling on incline",
                urgency = "CRITICAL",
                difficulty = "HARD",
                estimatedHoursToClear = 4.0f,
                recoveredHours = 1.5f,
                status = "SCHEDULED",
                scheduledRecoveryDate = "2026-04-02",
                createdReason = "MISSED_DEADLINE",
                createdAt = 10_000L
            )
        )
        val tasks = listOf(
            TaskEntity(
                id = 101L,
                subjectId = "physics",
                chapterId = "phy_rot",
                title = "Solve Irodov Rotational",
                description = "Problems 1.240-1.260",
                taskType = "PROBLEM_SOLVING",
                priority = "CRITICAL",
                status = "COMPLETED",
                scheduledDate = "2026-04-01",
                scheduledStartTime = "06:30",
                estimatedMinutes = 90,
                actualMinutesSpent = 95,
                isBacklog = false,
                backlogReferenceId = null,
                createdAt = 11_000L,
                completedAt = 12_000L
            ),
            TaskEntity(
                id = 102L,
                subjectId = "physics",
                chapterId = "phy_opt",
                title = "Revise Lens Maker Formula",
                description = "NCERT derivations",
                taskType = "REVISION",
                priority = "HIGH",
                status = "PENDING",
                scheduledDate = "2026-04-02",
                scheduledStartTime = null,
                estimatedMinutes = 45,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = "bl_rot_1",
                createdAt = 13_000L,
                completedAt = null
            )
        )
        val logs = listOf(
            StudyLogEntity(201L, 101L, "physics", 95, "2026-04-01", 12_500L),
            StudyLogEntity(202L, null, "general", 25, "2026-04-01", 14_000L) // detached Pomodoro session
        )
        val chats = listOf(
            ChatMessageEntity(301L, "user", "Derive moment of inertia of solid sphere", 15_000L),
            ChatMessageEntity(302L, "model", "I = (2/5) M R^2 by shell integration.", 15_500L)
        )

        database.userProfileDao().insertOrAbort(profile)
        database.subjectDao().insertAllOrAbort(subjects)
        database.chapterDao().insertAllOrAbort(chapters)
        database.backlogDao().insertAllOrAbort(backlogs)
        database.taskDao().insertTasks(tasks)
        database.studyLogDao().insertLogsOrAbort(logs)
        database.chatDao().insertMessagesOrAbort(chats)

        return captureSnapshot(database)
    }

    private suspend fun seedDifferentDatasetB(database: AppDatabase): FullDbSnapshot {
        val profile = UserProfileEntity(
            id = 1L,
            displayName = "Rohan Kulkarni",
            grade = "Dropper",
            stream = "PCB",
            targetExams = "NEET",
            targetYear = 2026,
            schoolOrCoaching = "Self Study",
            dailyTargetHours = 5.0f,
            productiveTimeSlots = "LATE_NIGHT",
            breakPreferenceMinutes = 5,
            streakCurrent = 2,
            streakLongest = 3,
            lastActiveDate = "2026-03-15",
            onboardingCompleted = false
        )
        val subjects = listOf(
            SubjectEntity("biology", "Biology", "#22C55E", "dna", 1, 0, 5)
        )
        val chapters = listOf(
            ChapterEntity("bio_cell", "biology", "Cell Cycle", "11", "HIGH", "NOT_STARTED", 2, "")
        )
        val backlogs = listOf(
            BacklogEntity("bl_bio_1", "biology", "Cell Cycle", "Meiosis II", "MODERATE", "EASY", 1.5f, 0f, "UNRESOLVED", null, "MANUAL_ENTRY", 50_000L)
        )
        val tasks = listOf(
            TaskEntity(5L, "biology", "bio_cell", "Read NCERT Cell Cycle", "", "THEORY", "MEDIUM", "PENDING", "2026-03-16", "21:00", 60, 0, false, null, 51_000L, null)
        )
        val logs = listOf(
            StudyLogEntity(9L, 5L, "biology", 30, "2026-03-15", 52_000L)
        )
        val chats = listOf(
            ChatMessageEntity(12L, "user", "What is synaptonemal complex?", 53_000L)
        )

        database.userProfileDao().insertOrAbort(profile)
        database.subjectDao().insertAllOrAbort(subjects)
        database.chapterDao().insertAllOrAbort(chapters)
        database.backlogDao().insertAllOrAbort(backlogs)
        database.taskDao().insertTasks(tasks)
        database.studyLogDao().insertLogsOrAbort(logs)
        database.chatDao().insertMessagesOrAbort(chats)

        return captureSnapshot(database)
    }

    private suspend fun captureSnapshot(database: AppDatabase): FullDbSnapshot {
        return FullDbSnapshot(
            profile = database.userProfileDao().getProfile(),
            subjects = database.subjectDao().getAllSubjectsSync().sortedBy { it.id },
            chapters = database.chapterDao().getAllChaptersSync().sortedBy { it.id },
            backlogs = database.backlogDao().getAllBacklogsSync().sortedBy { it.id },
            tasks = database.taskDao().getAllTasksSync().sortedBy { it.id },
            logs = database.studyLogDao().getAllLogsSync().sortedBy { it.id },
            chats = database.chatDao().getAllMessagesSync().sortedBy { it.id }
        )
    }

    private fun buildBackupBytes(
        displayName: String = "Imported Student",
        taskCount: Int = 1,
        chapterCount: Int = 1,
        logCount: Int = 1,
        explicitTaskIds: List<Long>? = null,
        explicitLogIds: List<Long>? = null,
        explicitChatIds: List<Long>? = null,
        declaredTaskCountOverride: Int? = null
    ): ByteArray {
        val chapters = (1..chapterCount).map { idx ->
            ExportChapter(
                id = "ch_$idx",
                subjectId = "physics",
                name = "Chapter $idx",
                classLevel = if (idx % 2 == 0) "12" else "11",
                weightageInTargetExam = "HIGH",
                status = "THEORY_IN_PROGRESS",
                confidenceLevel = 3,
                keyFormulaSummary = "F = ma ($idx)"
            )
        }
        val taskIds = explicitTaskIds ?: (1L..taskCount.toLong()).toList()
        val tasks = taskIds.mapIndexed { i, id ->
            ExportTask(
                id = id,
                subjectId = "physics",
                chapterId = chapters.firstOrNull()?.id,
                title = "Imported Task ${i + 1}",
                description = "Batch item #${i + 1}",
                taskType = "PROBLEM_SOLVING",
                priority = "HIGH",
                status = "PENDING",
                scheduledDate = "2026-04-10",
                scheduledStartTime = "09:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = false,
                backlogReferenceId = null,
                createdAt = 1_000L + id,
                completedAt = null
            )
        }
        val logIds = explicitLogIds ?: (1L..logCount.toLong()).toList()
        val logs = logIds.mapIndexed { i, id ->
            ExportStudyLog(
                id = id,
                taskId = if (i % 2 == 0) tasks.firstOrNull()?.id else null,
                subjectId = if (i % 2 == 0) "physics" else "general",
                sessionMinutes = 30 + (i % 30),
                sessionDate = "2026-04-10",
                timestamp = 2_000L + id
            )
        }
        val chatIds = explicitChatIds ?: listOf(1L, 2L)
        val chats = chatIds.mapIndexed { i, id ->
            ExportChatMessage(
                id = id,
                role = if (i % 2 == 0) "user" else "model",
                content = "Imported chat message $id",
                timestamp = 3_000L + id
            )
        }
        val doc = StudyDataExportDocument(
            formatVersion = StudyDataExportDocument.CURRENT_FORMAT_VERSION,
            formatId = StudyDataExportDocument.FORMAT_ID,
            exportedAt = Instant.ofEpochMilli(1_775_000_000_000L).toString(),
            exportedAtEpochMillis = 1_775_000_000_000L,
            roomSchemaVersion = 2,
            recordCounts = ExportRecordCounts(
                userProfiles = 1,
                subjects = 1,
                chapters = chapters.size,
                tasks = declaredTaskCountOverride ?: tasks.size,
                backlogs = 1,
                studyLogs = logs.size,
                chatMessages = chats.size
            ),
            data = ExportTablesData(
                userProfiles = listOf(
                    ExportUserProfile(
                        id = 1L,
                        displayName = displayName,
                        grade = "12",
                        stream = "PCM",
                        targetExams = "JEE_MAIN",
                        targetYear = 2027,
                        schoolOrCoaching = "Coaching X",
                        dailyTargetHours = 7.5f,
                        productiveTimeSlots = "MORNING,EVENING",
                        breakPreferenceMinutes = 10,
                        streakCurrent = 5,
                        streakLongest = 10,
                        lastActiveDate = "2026-04-10",
                        onboardingCompleted = true
                    )
                ),
                subjects = listOf(
                    ExportSubject(
                        id = "physics",
                        name = "Physics",
                        colorHex = "#3B82F6",
                        iconName = "atom",
                        totalChapters = chapters.size,
                        completedChapters = 0,
                        priorityScore = 5
                    )
                ),
                chapters = chapters,
                tasks = tasks,
                backlogs = listOf(
                    ExportBacklog(
                        id = "bl_imp_1",
                        subjectId = "physics",
                        chapterName = chapters.first().name,
                        topicTitle = "Backlog Topic",
                        urgency = "HIGH",
                        difficulty = "MODERATE",
                        estimatedHoursToClear = 2.0f,
                        recoveredHours = 0.0f,
                        status = "UNRESOLVED",
                        scheduledRecoveryDate = null,
                        createdReason = "MANUAL_ENTRY",
                        createdAt = 900L
                    )
                ),
                studyLogs = logs,
                chatMessages = chats
            )
        )
        val adapter = moshi.adapter(StudyDataExportDocument::class.java).serializeNulls()
        return adapter.toJson(doc).toByteArray(Charsets.UTF_8)
    }

    private suspend fun stageBackupFromBytes(
        repository: StudyRepository,
        docId: String,
        bytes: ByteArray
    ): StudyImportSessionPreview {
        val uri = IntegrationSafDocumentsProvider.putPopulatedDocument(docId, "$docId.json", bytes)
        val prepareResult = repository.stageImportFromUri(
            contentResolver = context.contentResolver,
            sourceUri = uri,
            cacheDir = cacheRoot
        )
        assertTrue("Expected PreviewReady, got $prepareResult", prepareResult is StudyImportPrepareResult.PreviewReady)
        return (prepareResult as StudyImportPrepareResult.PreviewReady).sessionPreview
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ============================================================================================
    // 1. Seven-table export/import round-trip
    // ============================================================================================
    @Test
    fun sevenTableExportImportRoundTripPreservesAllRecordsAndDetachedLogs() = runBlocking {
        val sourceDb = newInMemoryDb()
        val expectedSnapshot = seedSampleDatasetA(sourceDb)
        val exportUri = IntegrationSafDocumentsProvider.putEmptyDocument("roundtrip_export", "roundtrip.json")
        val exporter = StudyDataExporter(sourceDb, cacheRoot)
        val exportResult = exporter.exportToUri(context.contentResolver, exportUri)
        assertTrue("Expected export Success, got $exportResult", exportResult is StudyExportResult.Success)

        val targetDb = newInMemoryDb()
        val differentBefore = seedDifferentDatasetB(targetDb)
        assertNotEquals(expectedSnapshot, differentBefore)

        val targetRepo = newRepository(targetDb)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(targetDb)
        assertEquals(0L, coordinator.dbGeneration.value)

        val prepare = targetRepo.stageImportFromUri(context.contentResolver, exportUri, cacheRoot)
        assertTrue("Expected PreviewReady, got $prepare", prepare is StudyImportPrepareResult.PreviewReady)
        val sessionPreview = (prepare as StudyImportPrepareResult.PreviewReady).sessionPreview
        assertEquals(0L, sessionPreview.baselineGeneration)
        assertTrue(sessionPreview.preview.stagedFile.exists())

        val execute = targetRepo.executeStagedImport(sessionPreview, cacheRoot)
        assertTrue("Expected Success, got $execute", execute is StudyImportExecuteResult.Success)
        val success = execute as StudyImportExecuteResult.Success
        assertEquals(1L, success.resultingGeneration)
        assertEquals(1L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)

        val importedSnapshot = captureSnapshot(targetDb)
        assertEquals(expectedSnapshot, importedSnapshot)
        val detachedLogs = importedSnapshot.logs.filter { it.taskId == null }
        assertEquals(1, detachedLogs.size)
        assertEquals("general", detachedLogs.single().subjectId)
        assertEquals(25, detachedLogs.single().sessionMinutes)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 2. More than 250 records and multiple batches
    // ============================================================================================
    @Test
    fun multiBatchImportExceeding250RecordsPerTableCommitsAllRecordsAcrossBatches() = runBlocking {
        val db = newInMemoryDb()
        seedDifferentDatasetB(db)

        val recordedBatches = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, batchIndex ->
                recordedBatches.add(tableName to batchIndex)
            }
        )

        val bytes = buildBackupBytes(
            displayName = "Multi-Batch Student",
            taskCount = 550,
            chapterCount = 260,
            logCount = 300
        )
        val preview = stageBackupFromBytes(repo, "multi_batch", bytes)
        val result = repo.executeStagedImport(preview, cacheRoot)
        assertTrue("Expected Success, got $result", result is StudyImportExecuteResult.Success)

        val snapshot = captureSnapshot(db)
        assertEquals("Multi-Batch Student", snapshot.profile?.displayName)
        assertEquals(260, snapshot.chapters.size)
        assertEquals(550, snapshot.tasks.size)
        assertEquals(300, snapshot.logs.size)
        val sortedTaskIds = snapshot.tasks.map { it.id }.sorted()
        assertEquals(1L, sortedTaskIds.first())
        assertEquals(250L, sortedTaskIds[249])
        assertEquals(251L, sortedTaskIds[250])
        assertEquals(550L, sortedTaskIds.last())

        assertEquals(listOf(0, 1), recordedBatches.filter { it.first == "chapters" }.map { it.second })
        assertEquals(listOf(0, 1, 2), recordedBatches.filter { it.first == "tasks" }.map { it.second })
        assertEquals(listOf(0, 1), recordedBatches.filter { it.first == "study_logs" }.map { it.second })
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 3. ABORT conflict after an earlier batch has succeeded
    // ============================================================================================
    @Test
    fun abortConflictAfterEarlierBatchSucceededRollsBackCompletelyAndDeletesStagedFile() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, batchIndex ->
                if (tableName == "tasks" && batchIndex == 1) {
                    // Task 251 is inside batch 1 (items 251..300); inserting it beforehand forces
                    // batch 1's INSERT OR ABORT to hit SQLiteConstraintException after batch 0 succeeded.
                    db.taskDao().insertTask(
                        TaskEntity(
                            id = 251L,
                            subjectId = "physics",
                            chapterId = "ch_1",
                            title = "Conflicting PK row",
                            scheduledDate = "2026-04-10"
                        )
                    )
                }
            }
        )

        val bytes = buildBackupBytes(displayName = "Should Rollback", taskCount = 300)
        val preview = stageBackupFromBytes(repo, "abort_batch1", bytes)
        val result = repo.executeStagedImport(preview, cacheRoot)

        assertTrue("Expected Failure, got $result", result is StudyImportExecuteResult.Failure)
        val failure = result as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.DATABASE_CONSTRAINT_OR_WRITE_ERROR, failure.reason)
        assertFalse(failure.isRetryable)
        assertFalse(failure.stagedFilePreserved)

        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 4. Full rollback after an insertion failure
    // ============================================================================================
    @Test
    fun insertionFailureOnLaterTableRollsBackAllEarlierDeletesAndInserts() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, _ ->
                if (tableName == "chat_messages") {
                    throw IllegalStateException("Injected write failure on final table")
                }
            }
        )

        val bytes = buildBackupBytes(displayName = "Late Failure", taskCount = 10)
        val preview = stageBackupFromBytes(repo, "late_failure", bytes)
        val result = repo.executeStagedImport(preview, cacheRoot)

        assertTrue(result is StudyImportExecuteResult.Failure)
        val failure = result as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.DATABASE_CONSTRAINT_OR_WRITE_ERROR, failure.reason)
        assertFalse(failure.isRetryable)
        assertFalse(failure.stagedFilePreserved)

        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 5. Record-count mismatch rollback
    // ============================================================================================
    @Test
    fun recordCountMismatchDuringTransactionRollsBackAllWritesBeforeCommit() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repo = newRepository(db)

        // Stage 1 itself also rejects mismatched recordCounts; verify that AND test Stage 2 pre-commit gate.
        val mismatchBytes = buildBackupBytes(
            displayName = "Mismatch Backup",
            taskCount = 1,
            declaredTaskCountOverride = 2
        )
        val stageUri = IntegrationSafDocumentsProvider.putPopulatedDocument("stage1_mismatch", "mismatch.json", mismatchBytes)
        val stageResult = repo.stageImportFromUri(context.contentResolver, stageUri, cacheRoot)
        assertTrue(stageResult is StudyImportPrepareResult.Failure)
        assertEquals(StudyImportFailureReason.RECORD_COUNT_MISMATCH, (stageResult as StudyImportPrepareResult.Failure).reason)

        // Now place valid-SHA staged bytes directly under cacheDir/imports with preview expecting 2 tasks
        // while array holds 1 task, verifying Stage 2 enters tx, writes, detects mismatch pre-commit & rolls back.
        val importsDirectory = importsDir().apply { mkdirs() }
        val stagedFile = File(importsDirectory, "staged_mismatch_test.json").apply {
            writeBytes(mismatchBytes)
        }
        val syntheticSessionPreview = StudyImportSessionPreview(
            preview = StagedBackupPreview(
                stagedFile = stagedFile,
                sourceFileName = "mismatch.json",
                byteCount = mismatchBytes.size.toLong(),
                sha256Hex = sha256Hex(mismatchBytes),
                formatVersion = StudyDataExportDocument.CURRENT_FORMAT_VERSION,
                formatId = StudyDataExportDocument.FORMAT_ID,
                exportedAt = Instant.ofEpochMilli(1_775_000_000_000L).toString(),
                exportedAtEpochMillis = 1_775_000_000_000L,
                roomSchemaVersion = 2,
                recordCounts = ExportRecordCounts(
                    userProfiles = 1,
                    subjects = 1,
                    chapters = 1,
                    tasks = 2,
                    backlogs = 1,
                    studyLogs = 1,
                    chatMessages = 2
                ),
                profileSummary = ImportProfileSummary("Mismatch Backup", "12", "PCM", 2027, true)
            ),
            baselineGeneration = 0L
        )

        val result = repo.executeStagedImport(syntheticSessionPreview, cacheRoot)
        assertTrue("Expected Failure, got $result", result is StudyImportExecuteResult.Failure)
        val failure = result as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.RECORD_COUNT_MISMATCH, failure.reason)
        assertFalse(failure.isRetryable)
        assertFalse(failure.stagedFilePreserved)

        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 6. Cooperative cancellation via isCancelled
    // ============================================================================================
    @Test
    fun cooperativeCancellationDuringExecutionRollsBackTransactionAndDeletesStagedFile() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val cancelFlag = AtomicBoolean(false)

        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, batchIndex ->
                if (tableName == "tasks" && batchIndex == 1) {
                    cancelFlag.set(true)
                }
            }
        )

        val bytes = buildBackupBytes(displayName = "Coop Cancel", taskCount = 300)
        val preview = stageBackupFromBytes(repo, "coop_cancel", bytes)
        val result = repo.executeStagedImport(
            sessionPreview = preview,
            cacheDir = cacheRoot,
            isCancelled = { cancelFlag.get() }
        )

        assertEquals(StudyImportExecuteResult.Cancelled, result)
        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 7. Coroutine CancellationException
    // ============================================================================================
    @Test
    fun coroutineCancellationExceptionMidBatchRollsBackClearsStagedFileAndRethrows() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val reachedBatch1 = CompletableDeferred<Unit>()
        val holdInBatch1 = CompletableDeferred<Unit>()

        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, batchIndex ->
                if (tableName == "tasks" && batchIndex == 1) {
                    reachedBatch1.complete(Unit)
                    holdInBatch1.await()
                }
            }
        )

        val bytes = buildBackupBytes(displayName = "Job Cancel", taskCount = 300)
        val preview = stageBackupFromBytes(repo, "job_cancel", bytes)

        var caughtCancellation: CancellationException? = null
        val job = async(Dispatchers.IO) {
            try {
                repo.executeStagedImport(preview, cacheRoot)
                fail("Expected CancellationException to be rethrown")
            } catch (ce: CancellationException) {
                caughtCancellation = ce
                throw ce
            }
        }

        reachedBatch1.await()
        assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)
        job.cancelAndJoin()

        assertNotNull("CancellationException must propagate instead of being swallowed", caughtCancellation)
        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 8. Stale-generation rejection
    // ============================================================================================
    @Test
    fun staleGenerationRejectionWhenCompetingImportCommitsBeforeConfirmation() = runBlocking {
        val db = newInMemoryDb()
        seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repo = newRepository(db)

        val staleBytes = buildBackupBytes(displayName = "Stale Backup A")
        val stalePreview = stageBackupFromBytes(repo, "stale_a", staleBytes)
        assertEquals(0L, stalePreview.baselineGeneration)

        val competingBytes = buildBackupBytes(displayName = "Winning Backup B")
        val competingPreview = stageBackupFromBytes(repo, "winner_b", competingBytes)
        val competingResult = repo.executeStagedImport(competingPreview, cacheRoot)
        assertTrue(competingResult is StudyImportExecuteResult.Success)
        assertEquals(1L, (competingResult as StudyImportExecuteResult.Success).resultingGeneration)

        val rejected = repo.executeStagedImport(stalePreview, cacheRoot)
        assertTrue("Expected Failure, got $rejected", rejected is StudyImportExecuteResult.Failure)
        val failure = rejected as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.STALE_GENERATION, failure.reason)
        assertFalse(failure.isRetryable)
        assertFalse(failure.stagedFilePreserved)

        assertEquals("Winning Backup B", db.userProfileDao().getProfile()?.displayName)
        assertEquals(1L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 9. SHA-256 mismatch (PENDING check)
    // ============================================================================================
    @Test
    fun sha256MismatchDuringPendingIntegrityCheckRejectsBeforeEnteringActiveAndDeletesStagedFile() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repo = newRepository(db)

        val bytes = buildBackupBytes(displayName = "Pending Tamper")
        val preview = stageBackupFromBytes(repo, "pending_tamper", bytes)

        // Mutate the staged cache file before confirmation.
        val modified = preview.preview.stagedFile.readText().replace("Pending Tamper", "Tampered Value")
        preview.preview.stagedFile.writeText(modified)

        val result = repo.executeStagedImport(preview, cacheRoot)
        assertTrue("Expected Failure, got $result", result is StudyImportExecuteResult.Failure)
        val failure = result as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.SHA256_MISMATCH, failure.reason)
        assertFalse(failure.isRetryable)
        assertFalse(failure.stagedFilePreserved)

        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 10. In-transaction TOCTOU tampering
    // ============================================================================================
    @Test
    fun inTransactionToctouTamperingCaughtByLiveDigestRollsBackAllTables() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val repo = newRepository(
            database = db,
            beforeStreamReadInTransactionHook = { canonicalFile ->
                // Runs INSIDE ACTIVE transaction AFTER PENDING SHA-256 check passed.
                // Replace same-length JSON content so JSON parses cleanly while SHA-256 diverges.
                val tampered = canonicalFile.readText().replace("ToctouBefore", "ToctouAfter!")
                assertEquals(canonicalFile.length(), tampered.toByteArray(Charsets.UTF_8).size.toLong())
                canonicalFile.writeText(tampered)
            }
        )

        val bytes = buildBackupBytes(displayName = "ToctouBefore")
        val preview = stageBackupFromBytes(repo, "toctou_tx", bytes)
        val result = repo.executeStagedImport(preview, cacheRoot)

        assertTrue("Expected Failure, got $result", result is StudyImportExecuteResult.Failure)
        val failure = result as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.SHA256_MISMATCH, failure.reason)
        assertFalse(failure.isRetryable)
        assertFalse(failure.stagedFilePreserved)

        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 11. Concurrent import rejection (IMPORT_IN_PROGRESS)
    // ============================================================================================
    @Test
    fun concurrentImportRejectionReturnsImportInProgressAndPreservesSecondStagedFile() = runBlocking {
        val db = newInMemoryDb()
        seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repo = newRepository(db)

        val secondBytes = buildBackupBytes(displayName = "Second Queued Import")
        val secondPreview = stageBackupFromBytes(repo, "concurrent_second", secondBytes)

        val acquired = coordinator.beginImport()
        assertTrue(acquired is ImportBeginResult.Acquired)
        val firstSession = (acquired as ImportBeginResult.Acquired).session
        assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)

        val rejected = repo.executeStagedImport(secondPreview, cacheRoot)
        assertTrue("Expected Failure, got $rejected", rejected is StudyImportExecuteResult.Failure)
        val failure = rejected as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.IMPORT_IN_PROGRESS, failure.reason)
        assertTrue(failure.isRetryable)
        assertTrue(failure.stagedFilePreserved)
        assertTrue(secondPreview.preview.stagedFile.exists())

        // Release first PENDING session without committing; retry preserved second preview cleanly.
        coordinator.endImportAfterFailureOrCancellation(firstSession)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)

        val retrySuccess = repo.executeStagedImport(secondPreview, cacheRoot)
        assertTrue("Expected retry Success, got $retrySuccess", retrySuccess is StudyImportExecuteResult.Success)
        assertEquals("Second Queued Import", db.userProfileDao().getProfile()?.displayName)
        assertEquals(1L, coordinator.dbGeneration.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 12. Active Pomodoro rejection BEFORE beginImport()
    // ============================================================================================
    @Test
    fun activePomodoroSessionBlocksConfirmationBeforeBeginImportAndPreservesStagedFile() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repo = newRepository(db)

        val bytes = buildBackupBytes(displayName = "Post-Pomodoro Import")
        val preview = stageBackupFromBytes(repo, "pomodoro_block", bytes)
        val initialRevision = coordinator.importStateRevision.value

        val blocked = repo.executeStagedImport(
            sessionPreview = preview,
            cacheDir = cacheRoot,
            isPomodoroSessionActive = true
        )
        assertTrue("Expected Failure, got $blocked", blocked is StudyImportExecuteResult.Failure)
        val failure = blocked as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.ACTIVE_POMODORO_SESSION, failure.reason)
        assertTrue(failure.isRetryable)
        assertTrue(failure.stagedFilePreserved)

        // Confirm beginImport() was never entered.
        assertEquals(initialRevision, coordinator.importStateRevision.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(originalSnapshot, captureSnapshot(db))
        assertTrue(preview.preview.stagedFile.exists())

        // Once Pomodoro ends, retrying the exact same preserved preview commits cleanly.
        val succeeded = repo.executeStagedImport(
            sessionPreview = preview,
            cacheDir = cacheRoot,
            isPomodoroSessionActive = false
        )
        assertTrue("Expected Success after Pomodoro ends, got $succeeded", succeeded is StudyImportExecuteResult.Success)
        assertEquals("Post-Pomodoro Import", db.userProfileDao().getProfile()?.displayName)
        assertEquals(1L, coordinator.dbGeneration.value)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 13. Import/export concurrency
    // ============================================================================================
    @Test
    fun importExportConcurrencyFailsExportFastAndSucceedsAfterImportCommits() = runBlocking {
        val db = newInMemoryDb()
        seedSampleDatasetA(db)

        val enteredActiveTx = CompletableDeferred<Unit>()
        val releaseActiveTx = CompletableDeferred<Unit>()
        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, _ ->
                if (tableName == "tasks") {
                    enteredActiveTx.complete(Unit)
                    releaseActiveTx.await()
                }
            }
        )
        val exporter = StudyDataExporter(db, context)
        val preview = stageBackupFromBytes(repo, "import_vs_export", buildBackupBytes(displayName = "New Backup Owner"))

        val importJob = async(Dispatchers.IO) {
            repo.executeStagedImport(preview, cacheRoot)
        }
        enteredActiveTx.await()

        val blockedExportUri = IntegrationSafDocumentsProvider.putEmptyDocument("blocked_exp", "blocked.json")
        val exportDuringImport = exporter.exportToUri(context.contentResolver, blockedExportUri)
        assertTrue("Expected export Failure, got $exportDuringImport", exportDuringImport is StudyExportResult.Failure)
        val exportFailure = exportDuringImport as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.IMPORT_IN_PROGRESS, exportFailure.reason)
        assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, exportFailure.cleanupStatus)
        assertFalse(IntegrationSafDocumentsProvider.hasDocument("blocked_exp"))

        releaseActiveTx.complete(Unit)
        val importResult = importJob.await()
        assertTrue(importResult is StudyImportExecuteResult.Success)

        val postImportExportUri = IntegrationSafDocumentsProvider.putEmptyDocument("after_exp", "after.json")
        val exportAfterImport = exporter.exportToUri(context.contentResolver, postImportExportUri)
        assertTrue("Expected export Success after import, got $exportAfterImport", exportAfterImport is StudyExportResult.Success)
        val exportSuccess = exportAfterImport as StudyExportResult.Success
        assertEquals(1L, exportSuccess.exportedGeneration)
        val exportedJson = IntegrationSafDocumentsProvider.getBackingFile("after_exp")!!.readText()
        assertTrue(exportedJson.contains("New Backup Owner"))
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 14. Empty database without existing sqlite_sequence table
    // ============================================================================================
    @Test
    fun emptyDatabaseWithoutSqliteSequenceImportsCleanly() = runBlocking {
        val emptyDb = newInMemoryDb()
        val sequenceRowsBefore = emptyDb.openHelper.readableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='sqlite_sequence'"
        ).use { masterCursor ->
            if (masterCursor.count == 0) 0
            else emptyDb.openHelper.readableDatabase.query("SELECT COUNT(*) FROM sqlite_sequence")
                .use { countCursor -> if (countCursor.moveToFirst()) countCursor.getInt(0) else 0 }
        }
        assertEquals("Fresh empty Room DB must have zero sqlite_sequence rows before import", 0, sequenceRowsBefore)

        val repo = newRepository(emptyDb)
        val preview = stageBackupFromBytes(
            repo,
            "into_empty",
            buildBackupBytes(displayName = "Fresh Seeded Student", taskCount = 5, logCount = 3)
        )
        val result = repo.executeStagedImport(preview, cacheRoot)
        assertTrue("Expected Success, got $result", result is StudyImportExecuteResult.Success)
        assertEquals(1L, (result as StudyImportExecuteResult.Success).resultingGeneration)

        assertEquals("Fresh Seeded Student", emptyDb.userProfileDao().getProfile()?.displayName)
        assertEquals(5, emptyDb.taskDao().getAllTasksSync().size)
        assertEquals(3, emptyDb.studyLogDao().getAllLogsSync().size)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 15. Auto-generated IDs after importing explicit IDs
    // ============================================================================================
    @Test
    fun autoGeneratedIdsAfterImportingExplicitIdsExceedImportedMaxWithoutCollisions() = runBlocking {
        val db = newInMemoryDb()
        val repo = newRepository(db)
        val preview = stageBackupFromBytes(
            repo,
            "explicit_ids",
            buildBackupBytes(
                displayName = "Explicit ID Owner",
                explicitTaskIds = listOf(10L, 42L),
                explicitLogIds = listOf(7L, 99L),
                explicitChatIds = listOf(5L, 20L)
            )
        )
        val importRes = repo.executeStagedImport(preview, cacheRoot)
        assertTrue(importRes is StudyImportExecuteResult.Success)
        val gen = (importRes as StudyImportExecuteResult.Success).resultingGeneration

        val addedTaskRes = repo.addTask(
            TaskEntity(
                id = 0L,
                subjectId = "physics",
                chapterId = "ch_1",
                title = "Post-Import New Task",
                scheduledDate = "2026-04-12"
            ),
            expectedGeneration = gen
        )
        assertTrue(addedTaskRes is MutationResult.Success)
        val newTaskId = (addedTaskRes as MutationResult.Success).value
        assertTrue("New taskId ($newTaskId) must exceed imported max (42)", newTaskId > 42L)

        val logRes = repo.recordStudySession(
            taskId = newTaskId,
            subjectId = "physics",
            minutes = 35,
            expectedGeneration = gen
        )
        assertTrue(logRes is MutationResult.Success)
        val allLogs = db.studyLogDao().getAllLogsSync()
        val newLog = allLogs.first { it.taskId == newTaskId }
        assertTrue("New study log id (${newLog.id}) must exceed imported max (99)", newLog.id > 99L)

        val chatRes = repo.sendChatMessage("New post-import question", expectedGeneration = gen)
        assertTrue(chatRes is MutationResult.Success)
        val allChats = db.chatDao().getAllMessagesSync()
        val postImportChats = allChats.filter { it.id !in setOf(5L, 20L) }
        assertEquals(2, postImportChats.size)
        assertTrue(postImportChats.all { it.id > 20L })
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 16. In-memory database behavior
    // ============================================================================================
    @Test
    fun inMemoryDatabaseSupportsImportRollbackAndGenerationProgression() = runBlocking {
        val db = newInMemoryDb()
        val original = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repo = newRepository(db)

        val p1 = stageBackupFromBytes(repo, "mem_1", buildBackupBytes(displayName = "Mem Gen 1"))
        val r1 = repo.executeStagedImport(p1, cacheRoot)
        assertTrue(r1 is StudyImportExecuteResult.Success)
        assertEquals(1L, (r1 as StudyImportExecuteResult.Success).resultingGeneration)

        val p2 = stageBackupFromBytes(repo, "mem_2", buildBackupBytes(displayName = "Mem Gen 2"))
        val r2 = repo.executeStagedImport(p2, cacheRoot)
        assertTrue(r2 is StudyImportExecuteResult.Success)
        assertEquals(2L, (r2 as StudyImportExecuteResult.Success).resultingGeneration)
        assertEquals(2L, coordinator.dbGeneration.value)
        assertNotEquals(original.profile?.displayName, db.userProfileDao().getProfile()?.displayName)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 17. File-backed WAL database behavior
    // ============================================================================================
    @Test
    fun fileBackedWalDatabaseCommitsAndRollsBackPersistentlyAcrossReopen() = runBlocking {
        val dbFile = File(cacheRoot, "wal_integration_${System.nanoTime()}.db")
        val walDb = newWalFileBackedDb(dbFile)
        val journalMode = walDb.openHelper.readableDatabase.query("PRAGMA journal_mode").use { c ->
            if (c.moveToFirst()) c.getString(0)?.lowercase() else null
        }
        assertEquals("wal", journalMode)

        val original = seedSampleDatasetA(walDb)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(walDb)

        // First: verify WAL rollback preserves original state cleanly.
        val cancelFlag = AtomicBoolean(false)
        val cancellingRepo = newRepository(
            database = walDb,
            beforeBatchInsertHook = { tableName, batchIndex ->
                if (tableName == "tasks" && batchIndex == 1) {
                    cancelFlag.set(true)
                }
            }
        )
        val rollbackPreview = stageBackupFromBytes(cancellingRepo, "wal_rb", buildBackupBytes(displayName = "WAL Cancelled", taskCount = 300))
        val cancelledResult = cancellingRepo.executeStagedImport(rollbackPreview, cacheRoot, isCancelled = { cancelFlag.get() })
        assertEquals(StudyImportExecuteResult.Cancelled, cancelledResult)
        assertEquals(original, captureSnapshot(walDb))
        assertEquals(0L, coordinator.dbGeneration.value)

        // Second: perform clean multi-batch WAL import & verify persistence after closing + reopening DB.
        val commitRepo = newRepository(walDb)
        val walPreview = stageBackupFromBytes(commitRepo, "wal_ok", buildBackupBytes(displayName = "WAL Persisted Owner", taskCount = 275))
        val commitResult = commitRepo.executeStagedImport(walPreview, cacheRoot)
        assertTrue(commitResult is StudyImportExecuteResult.Success)
        assertEquals(1L, (commitResult as StudyImportExecuteResult.Success).resultingGeneration)
        assertEquals(1L, coordinator.dbGeneration.value)

        walDb.close()
        openDatabases.remove(walDb)

        val reopenedWalDb = newWalFileBackedDb(dbFile)
        val persistedSnapshot = captureSnapshot(reopenedWalDb)
        assertEquals("WAL Persisted Owner", persistedSnapshot.profile?.displayName)
        assertEquals(275, persistedSnapshot.tasks.size)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 18. Exact resulting-generation reporting (baseline + 1, not post-commit coordinator read)
    // ============================================================================================
    @Test
    fun exactResultingGenerationReportedEvenWhenSubsequentImportCommitsConcurrently() = runBlocking {
        val db = newInMemoryDb()
        seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repo1 = newRepository(db)
        val repo2 = newRepository(db)

        val preview1 = stageBackupFromBytes(repo1, "gen_1", buildBackupBytes(displayName = "Gen One"))
        assertEquals(0L, preview1.baselineGeneration)

        var res2: StudyImportExecuteResult? = null
        repo1.beforeConstructingImportSuccessHook = {
            // Executed strictly AFTER import 1's transaction committed (generation == 1L, IDLE)
            // and BEFORE import 1 constructs its StudyImportExecuteResult.Success.
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            val preview2 = stageBackupFromBytes(repo2, "gen_2", buildBackupBytes(displayName = "Gen Two"))
            assertEquals(1L, preview2.baselineGeneration)
            res2 = repo2.executeStagedImport(preview2, cacheRoot)
            assertEquals(2L, coordinator.dbGeneration.value)
        }

        val res1 = repo1.executeStagedImport(preview1, cacheRoot)
        assertTrue("Expected import 1 Success, got $res1", res1 is StudyImportExecuteResult.Success)
        assertTrue("Expected import 2 Success, got $res2", res2 is StudyImportExecuteResult.Success)

        // If executeStagedImport read coordinator.dbGeneration.value after commit, res1 would wrongly be 2L.
        assertEquals(1L, (res1 as StudyImportExecuteResult.Success).resultingGeneration)
        assertEquals(2L, (res2 as StudyImportExecuteResult.Success).resultingGeneration)
        assertEquals(2L, coordinator.dbGeneration.value)
        assertEquals("Gen Two", db.userProfileDao().getProfile()?.displayName)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 19. Retryable vs non-retryable database failure cleanup + explicit preview cleanup
    // ============================================================================================
    @Test
    fun retryableBusyErrorPreservesStagedFileWhileNonRetryableAndCleanupDeleteIt() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val faultMode = AtomicInteger(1) // 1 = SQLiteDatabaseLockedException, 2 = SQLiteConstraintException, 0 = succeed

        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, _ ->
                if (tableName == "tasks") {
                    when (faultMode.get()) {
                        1 -> throw SQLiteDatabaseLockedException("Simulated SQLITE_BUSY")
                        2 -> throw SQLiteConstraintException("Simulated constraint violation")
                    }
                }
            }
        )

        val retryablePreview = stageBackupFromBytes(repo, "retryable_busy", buildBackupBytes(displayName = "Recovered After Busy"))
        val busyResult = repo.executeStagedImport(retryablePreview, cacheRoot)
        assertTrue(busyResult is StudyImportExecuteResult.Failure)
        val busyFailure = busyResult as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL, busyFailure.reason)
        assertTrue(busyFailure.isRetryable)
        assertTrue(busyFailure.stagedFilePreserved)
        assertTrue(retryablePreview.preview.stagedFile.exists())
        assertEquals(originalSnapshot, captureSnapshot(db))
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)

        // Retry same preview after clearing lock condition -> succeeds & deletes staged file.
        faultMode.set(0)
        val retrySuccess = repo.executeStagedImport(retryablePreview, cacheRoot)
        assertTrue(retrySuccess is StudyImportExecuteResult.Success)
        assertEquals("Recovered After Busy", db.userProfileDao().getProfile()?.displayName)
        assertEquals(1L, coordinator.dbGeneration.value)
        assertNoStagedFilesRemain()

        // Non-retryable constraint error deletes staged file immediately.
        faultMode.set(2)
        val nonRetryablePreview = stageBackupFromBytes(repo, "non_retryable", buildBackupBytes(displayName = "Non Retryable"))
        val constraintResult = repo.executeStagedImport(nonRetryablePreview, cacheRoot)
        assertTrue(constraintResult is StudyImportExecuteResult.Failure)
        val constraintFailure = constraintResult as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.DATABASE_CONSTRAINT_OR_WRITE_ERROR, constraintFailure.reason)
        assertFalse(constraintFailure.isRetryable)
        assertFalse(constraintFailure.stagedFilePreserved)
        assertNoStagedFilesRemain()

        // Explicit preview cancellation cleanup helper deletes staged file.
        val cancelledPreview = stageBackupFromBytes(repo, "user_cancel", buildBackupBytes(displayName = "User Cancelled"))
        assertTrue(cancelledPreview.preview.stagedFile.exists())
        repo.cleanupStagedImportPreview(cancelledPreview, cacheRoot)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 20. Second real executeStagedImport() while ACTIVE is rejected without corrupting first import
    // ============================================================================================
    @Test
    fun secondExecuteStagedImportWhileFirstIsActiveIsRejectedWithoutCorruptingFirstImport() = runBlocking {
        val db = newInMemoryDb()
        seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val firstEnteredActive = CompletableDeferred<Unit>()
        val releaseFirstImport = CompletableDeferred<Unit>()
        val repo1 = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, _ ->
                if (tableName == "tasks") {
                    firstEnteredActive.complete(Unit)
                    releaseFirstImport.await()
                }
            }
        )
        val repo2 = newRepository(db)

        val preview1 = stageBackupFromBytes(
            repo1,
            "active_first",
            buildBackupBytes(displayName = "Active Winner", taskCount = 8)
        )
        val preview2 = stageBackupFromBytes(
            repo2,
            "active_second",
            buildBackupBytes(displayName = "Blocked Contender", taskCount = 3)
        )

        val firstJob = async(Dispatchers.IO) {
            repo1.executeStagedImport(preview1, cacheRoot)
        }
        firstEnteredActive.await()
        assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)

        val secondResult = repo2.executeStagedImport(preview2, cacheRoot)
        assertTrue("Expected IMPORT_IN_PROGRESS failure, got $secondResult", secondResult is StudyImportExecuteResult.Failure)
        val secondFailure = secondResult as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.IMPORT_IN_PROGRESS, secondFailure.reason)
        assertTrue(secondFailure.isRetryable)
        assertTrue(secondFailure.stagedFilePreserved)
        assertTrue(preview2.preview.stagedFile.exists())

        releaseFirstImport.complete(Unit)
        val firstResult = firstJob.await()
        assertTrue("Expected first import Success, got $firstResult", firstResult is StudyImportExecuteResult.Success)
        assertEquals(1L, (firstResult as StudyImportExecuteResult.Success).resultingGeneration)
        assertEquals(1L, coordinator.dbGeneration.value)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertEquals("Active Winner", db.userProfileDao().getProfile()?.displayName)
        assertEquals(8, db.taskDao().getAllTasksSync().size)
        assertFalse(preview1.preview.stagedFile.exists())
        assertTrue(preview2.preview.stagedFile.exists())

        repo2.cleanupStagedImportPreview(preview2, cacheRoot)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 21. SQLiteTableLockedException, SQLiteFullException, and wrapped cause retry classification
    // ============================================================================================
    @Test
    fun retryableTableLockedFullAndWrappedSqliteExceptionsPreservePreviewAndRecoverOnRetry() = runBlocking {
        val db = newInMemoryDb()
        val originalSnapshot = seedSampleDatasetA(db)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val faultMode = AtomicInteger(0)

        val repo = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, _ ->
                if (tableName == "tasks") {
                    when (faultMode.get()) {
                        1 -> throw SQLiteTableLockedException("Simulated SQLITE_LOCKED")
                        2 -> throw SQLiteFullException("Simulated SQLITE_FULL")
                        3 -> throw RuntimeException(
                            "Outer Room wrapper",
                            IllegalStateException("Middle wrapper", SQLiteFullException("Wrapped SQLITE_FULL"))
                        )
                        4 -> throw IllegalStateException(
                            "Outer wrapper",
                            SQLiteTableLockedException("Wrapped SQLITE_LOCKED")
                        )
                    }
                }
            }
        )

        val preview = stageBackupFromBytes(
            repo,
            "retry_variants",
            buildBackupBytes(displayName = "Recovered Variants", taskCount = 4)
        )

        for (mode in listOf(1, 2, 3, 4)) {
            faultMode.set(mode)
            val result = repo.executeStagedImport(preview, cacheRoot)
            assertTrue("Expected Failure for mode $mode, got $result", result is StudyImportExecuteResult.Failure)
            val failure = result as StudyImportExecuteResult.Failure
            assertEquals(StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL, failure.reason)
            assertTrue("Mode $mode must be retryable", failure.isRetryable)
            assertTrue("Mode $mode must preserve staged file", failure.stagedFilePreserved)
            assertTrue("Staged file missing after mode $mode", preview.preview.stagedFile.exists())
            assertEquals(originalSnapshot, captureSnapshot(db))
            assertEquals(0L, coordinator.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        }

        faultMode.set(0)
        val retrySuccess = repo.executeStagedImport(preview, cacheRoot)
        assertTrue("Expected retry Success, got $retrySuccess", retrySuccess is StudyImportExecuteResult.Success)
        assertEquals(1L, (retrySuccess as StudyImportExecuteResult.Success).resultingGeneration)
        assertEquals("Recovered Variants", db.userProfileDao().getProfile()?.displayName)
        assertEquals(4, db.taskDao().getAllTasksSync().size)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 22. API 24, API 25, and API 26+ path validation, symlink, boundary, and full import checks
    // ============================================================================================
    @Test
    @Config(sdk = [24])
    fun api24PathValidationAndFullImportCompatibility() = runBlocking {
        assertEquals(24, Build.VERSION.SDK_INT)
        verifyPathValidationAndFullImportForCurrentSdk("api24")
    }

    @Test
    @Config(sdk = [25])
    fun api25PathValidationAndFullImportCompatibility() = runBlocking {
        assertEquals(25, Build.VERSION.SDK_INT)
        verifyPathValidationAndFullImportForCurrentSdk("api25")
    }

    @Test
    @Config(sdk = [26])
    fun api26PathValidationCompatibility() = runBlocking {
        assertEquals(26, Build.VERSION.SDK_INT)
        verifyPathValidationAndFullImportForCurrentSdk("api26")
    }

    private suspend fun verifyPathValidationAndFullImportForCurrentSdk(tag: String) {
        val db = newInMemoryDb()
        val original = seedSampleDatasetA(db)
        val repo = newRepository(db)
        val importer = StudyDataImporter(cacheRoot)

        val bytes = buildBackupBytes(displayName = "Compat $tag", taskCount = 3)
        val sessionPreview = stageBackupFromBytes(repo, "compat_$tag", bytes)

        // Stage 1 integrity must succeed without API 26+ java.nio.file dependencies.
        val integrity = importer.verifyStagedBackupIntegrity(sessionPreview.preview)
        assertTrue("Expected Verified on $tag, got $integrity", integrity is StagedFileIntegrityResult.Verified)

        // Directory prefix lookalike (<cache>/imports_backup/...) must be rejected without deletion.
        val prefixLookalikeDir = File(cacheRoot, "imports_backup").apply { mkdirs() }
        val prefixLookalikeFile = File(prefixLookalikeDir, "lookalike_$tag.json").apply { writeBytes(bytes) }
        val lookalikePreview = sessionPreview.preview.copy(stagedFile = prefixLookalikeFile)
        assertTrue(importer.verifyStagedBackupIntegrity(lookalikePreview) is StagedFileIntegrityResult.Failure)
        val lookalikeExec = repo.executeStagedImport(sessionPreview.copy(preview = lookalikePreview), cacheRoot)
        assertEquals(StudyImportFailureReason.SHA256_MISMATCH, (lookalikeExec as StudyImportExecuteResult.Failure).reason)
        assertTrue("Lookalike external file must not be deleted", prefixLookalikeFile.exists())

        // Symlink inside imports/ targeting external file must be rejected without touching target.
        val externalTarget = File(cacheRoot, "symlink_target_$tag.json").apply { writeBytes(bytes) }
        val linkFile = File(importsDir(), "staged_link_$tag.json")
        Files.createSymbolicLink(linkFile.toPath(), externalTarget.toPath())
        val linkPreview = sessionPreview.preview.copy(stagedFile = linkFile)
        assertTrue(importer.verifyStagedBackupIntegrity(linkPreview) is StagedFileIntegrityResult.Failure)
        val linkExec = repo.executeStagedImport(sessionPreview.copy(preview = linkPreview), cacheRoot)
        assertEquals(StudyImportFailureReason.SHA256_MISMATCH, (linkExec as StudyImportExecuteResult.Failure).reason)
        assertTrue("External symlink target must not be deleted", externalTarget.exists())
        assertTrue("Rejected symlink inside imports must not be deleted by unsafe cleanup", Files.isSymbolicLink(linkFile.toPath()))
        Files.deleteIfExists(linkFile.toPath())

        // Database untouched by rejected checks; real staged preview imports cleanly.
        assertEquals(original, captureSnapshot(db))
        val execSuccess = repo.executeStagedImport(sessionPreview, cacheRoot)
        assertTrue("Expected full import Success on $tag, got $execSuccess", execSuccess is StudyImportExecuteResult.Success)
        assertEquals("Compat $tag", db.userProfileDao().getProfile()?.displayName)
        assertEquals(3, db.taskDao().getAllTasksSync().size)
        assertNoStagedFilesRemain()
    }

    // ============================================================================================
    // 23. Safe staged-file cleanup containment, null cacheDir, symlinks, and external previews
    // ============================================================================================
    @Test
    fun safeCleanupContainmentProtectsExternalFilesSymlinksAndNullCacheDir() = runBlocking {
        val db = newInMemoryDb()
        seedSampleDatasetA(db)
        val repo = newRepository(db)
        val importer = StudyDataImporter(cacheRoot)

        val bytes1 = buildBackupBytes(displayName = "Cleanup Active 1")
        val bytes2 = buildBackupBytes(displayName = "Cleanup Active 2")
        val preview1 = stageBackupFromBytes(repo, "cleanup_1", bytes1)
        val preview2 = stageBackupFromBytes(repo, "cleanup_2", bytes2)

        // 1. Null cacheDir fails closed: does not delete staged or external files.
        StudyDataImporter(cacheDir = null).cleanupStagedFile(preview1.preview.stagedFile)
        repo.cleanupStagedImportFile(preview1.preview.stagedFile, cacheDir = null)
        repo.cleanupStagedImportPreview(preview1, cacheDir = null)
        assertTrue("cacheDir == null must not delete file", preview1.preview.stagedFile.exists())

        // 2. External files (direct sibling, imports_backup prefix trap, other/imports name trap, traversal)
        val siblingExternal = File(cacheRoot, "external_keep.json").apply { writeBytes(bytes1) }
        val prefixExternal = File(cacheRoot, "imports_backup/prefix_keep.json").apply {
            parentFile?.mkdirs()
            writeBytes(bytes1)
        }
        val fakeParentExternal = File(cacheRoot, "other/imports/name_trap_keep.json").apply {
            parentFile?.mkdirs()
            writeBytes(bytes1)
        }
        val traversalExternal = File(importsDir(), "../external_keep.json")

        for (outside in listOf(siblingExternal, prefixExternal, fakeParentExternal, traversalExternal)) {
            importer.cleanupStagedFile(outside)
            repo.cleanupStagedImportFile(outside, cacheRoot)
            repo.cleanupStagedImportPreview(preview1.copy(preview = preview1.preview.copy(stagedFile = outside)), cacheRoot)
        }
        assertTrue("Sibling external file deleted!", siblingExternal.exists())
        assertTrue("imports_backup external file deleted!", prefixExternal.exists())
        assertTrue("other/imports name-trap file deleted!", fakeParentExternal.exists())

        // 3. External staged-file preview rejected by executeStagedImport without deleting external file.
        val externalBytes = siblingExternal.readBytes()
        val externalPreview = preview1.copy(
            preview = preview1.preview.copy(
                stagedFile = siblingExternal,
                byteCount = externalBytes.size.toLong(),
                sha256Hex = sha256Hex(externalBytes)
            )
        )
        val externalExec = repo.executeStagedImport(externalPreview, cacheRoot)
        assertTrue(externalExec is StudyImportExecuteResult.Failure)
        val externalFailure = externalExec as StudyImportExecuteResult.Failure
        assertEquals(StudyImportFailureReason.SHA256_MISMATCH, externalFailure.reason)
        assertFalse(externalFailure.stagedFilePreserved)
        assertTrue("Rejected external preview must not delete external file", siblingExternal.exists())
        assertEquals(externalBytes.toList(), siblingExternal.readBytes().toList())

        // 4. Symlinks targeting external or sibling staged files are rejected and targets untouched.
        val externalSymlink = File(importsDir(), "staged_ext_symlink.json")
        Files.createSymbolicLink(externalSymlink.toPath(), siblingExternal.toPath())
        val internalSymlink = File(importsDir(), "staged_int_symlink.json")
        Files.createSymbolicLink(internalSymlink.toPath(), preview2.preview.stagedFile.toPath())

        importer.cleanupStagedFile(externalSymlink)
        repo.cleanupStagedImportPreview(
            preview1.copy(preview = preview1.preview.copy(stagedFile = externalSymlink)),
            cacheRoot
        )
        importer.cleanupStagedFile(internalSymlink)

        assertTrue("External target must survive symlink cleanup", siblingExternal.exists())
        assertTrue("Active operation staged file must survive symlink cleanup", preview2.preview.stagedFile.exists())
        assertTrue("External symlink should fail closed", Files.isSymbolicLink(externalSymlink.toPath()))
        assertTrue("Internal symlink should fail closed", Files.isSymbolicLink(internalSymlink.toPath()))
        Files.deleteIfExists(externalSymlink.toPath())
        Files.deleteIfExists(internalSymlink.toPath())

        // 5. Legitimate cleanup inside trusted imports/ deletes only the specified file and is idempotent.
        importer.cleanupStagedFile(preview1.preview.stagedFile)
        importer.cleanupStagedFile(preview1.preview.stagedFile) // idempotent second call
        assertFalse(preview1.preview.stagedFile.exists())
        assertTrue("Cleanup of preview1 must not delete preview2", preview2.preview.stagedFile.exists())

        repo.cleanupStagedImportPreview(preview2, cacheRoot)
        assertNoStagedFilesRemain()
    }

    /**
     * API 26 cleanup-containment verification exercising all canonical boundary, traversal,
     * symlink, null-cacheDir, forged external preview, isolation, and idempotency paths using
     * the cached Robolectric SDK 26 artifact.
     *
     * Coverage boundary:
     * - Covered here under Robolectric API 26: canonical directory boundary containment,
     *   prefix-lookalike rejection, nested name-trap rejection, lexical traversal rejection,
     *   fail-closed null `cacheDir`, symlink rejection via `java.nio.file.Files` + production
     *   containment probes, forged external preview rejection in `executeStagedImport`,
     *   active preview isolation, and idempotent cleanup.
     * - Still requires real-device / SDK 36 verification: Android 16 (SDK 36) framework
     *   runtime parity and kernel-level bionic `Os.lstat` / `Os.open(..., O_NOFOLLOW)`
     *   `ELOOP` enforcement (Robolectric shadows fall back to canonical path resolution when
     *   `Os` returns dummy/null descriptors).
     */
    @Test
    @Config(sdk = [26])
    fun api26SafeCleanupContainmentCompatibility() = runBlocking {
        assertEquals(26, Build.VERSION.SDK_INT)

        val uniqueTag = "api26_${System.nanoTime()}"
        val db = newInMemoryDb()
        seedSampleDatasetA(db)
        val repo = newRepository(db)
        val importer = StudyDataImporter(cacheRoot)

        val bytes1 = buildBackupBytes(displayName = "API26 Cleanup Active 1")
        val bytes2 = buildBackupBytes(displayName = "API26 Cleanup Active 2")
        val preview1 = stageBackupFromBytes(repo, "cleanup_1_$uniqueTag", bytes1)
        val preview2 = stageBackupFromBytes(repo, "cleanup_2_$uniqueTag", bytes2)

        val siblingExternal = File(cacheRoot, "external_keep_$uniqueTag.json").apply { writeBytes(bytes1) }
        val prefixLookalikeDir = File(cacheRoot, "imports_backup_$uniqueTag").apply { mkdirs() }
        val prefixExternal = File(prefixLookalikeDir, "prefix_keep_$uniqueTag.json").apply {
            writeBytes(bytes1)
        }
        val nestedOtherImportsDir = File(cacheRoot, "other_$uniqueTag/imports").apply { mkdirs() }
        val fakeParentExternal = File(nestedOtherImportsDir, "name_trap_keep_$uniqueTag.json").apply {
            writeBytes(bytes1)
        }
        val traversalSibling = File(importsDir(), "../external_keep_$uniqueTag.json")
        val traversalPrefix = File(importsDir(), "../imports_backup_$uniqueTag/prefix_keep_$uniqueTag.json")

        val externalSymlink = File(importsDir(), "staged_ext_symlink_$uniqueTag.json")
        val internalSymlink = File(importsDir(), "staged_int_symlink_$uniqueTag.json")

        try {
            // 1. Null cacheDir fails closed across importer and repository cleanup APIs.
            StudyDataImporter(cacheDir = null).cleanupStagedFile(preview1.preview.stagedFile)
            repo.cleanupStagedImportFile(preview1.preview.stagedFile, cacheDir = null)
            repo.cleanupStagedImportPreview(preview1, cacheDir = null)
            assertTrue("cacheDir == null must not delete staged file", preview1.preview.stagedFile.exists())

            // 2. External sibling, prefix-lookalike, nested other/imports, and lexical traversal paths are rejected.
            val outsideTargets = listOf(
                siblingExternal,
                prefixExternal,
                fakeParentExternal,
                traversalSibling,
                traversalPrefix
            )
            for (outside in outsideTargets) {
                importer.cleanupStagedFile(outside)
                repo.cleanupStagedImportFile(outside, cacheRoot)
                repo.cleanupStagedImportPreview(
                    preview1.copy(preview = preview1.preview.copy(stagedFile = outside)),
                    cacheRoot
                )
            }
            assertTrue("Sibling external file must survive cleanup", siblingExternal.exists())
            assertTrue("Prefix-lookalike external file must survive cleanup", prefixExternal.exists())
            assertTrue("Nested other/imports name-trap file must survive cleanup", fakeParentExternal.exists())

            // 3. Forged external staged-file preview is rejected without deleting or modifying the external file.
            val externalBytes = siblingExternal.readBytes()
            val externalPreview = preview1.copy(
                preview = preview1.preview.copy(
                    stagedFile = siblingExternal,
                    byteCount = externalBytes.size.toLong(),
                    sha256Hex = sha256Hex(externalBytes)
                )
            )
            val externalExec = repo.executeStagedImport(externalPreview, cacheRoot)
            assertTrue("Expected Failure for forged external preview, got $externalExec", externalExec is StudyImportExecuteResult.Failure)
            val externalFailure = externalExec as StudyImportExecuteResult.Failure
            assertEquals(StudyImportFailureReason.SHA256_MISMATCH, externalFailure.reason)
            assertFalse(externalFailure.stagedFilePreserved)
            assertTrue("Rejected external preview must not delete external file", siblingExternal.exists())
            assertEquals(externalBytes.toList(), siblingExternal.readBytes().toList())

            // 4. Legitimate internal cleanup deletes only preview1, is idempotent, and preserves preview2.
            importer.cleanupStagedFile(preview1.preview.stagedFile)
            assertFalse("Legitimate staged file should be deleted", preview1.preview.stagedFile.exists())
            assertTrue("Cleanup of preview1 must isolate and preserve preview2", preview2.preview.stagedFile.exists())

            importer.cleanupStagedFile(preview1.preview.stagedFile)
            repo.cleanupStagedImportFile(preview1.preview.stagedFile, cacheRoot)
            assertFalse(preview1.preview.stagedFile.exists())
            assertTrue("Repeated idempotent cleanup must not delete preview2", preview2.preview.stagedFile.exists())

            // 5. Symlinks inside imports/ targeting external or active sibling staged files fail closed.
            Files.createSymbolicLink(externalSymlink.toPath(), siblingExternal.toPath())
            Files.createSymbolicLink(internalSymlink.toPath(), preview2.preview.stagedFile.toPath())

            importer.cleanupStagedFile(externalSymlink)
            repo.cleanupStagedImportFile(externalSymlink, cacheRoot)
            repo.cleanupStagedImportPreview(
                preview2.copy(preview = preview2.preview.copy(stagedFile = externalSymlink)),
                cacheRoot
            )
            importer.cleanupStagedFile(internalSymlink)
            repo.cleanupStagedImportFile(internalSymlink, cacheRoot)
            val internalSymlinkPreview = preview2.copy(
                preview = preview2.preview.copy(stagedFile = internalSymlink)
            )
            repo.cleanupStagedImportPreview(internalSymlinkPreview, cacheRoot)
            assertTrue(
                "Integrity check must reject internal symlink",
                importer.verifyStagedBackupIntegrity(internalSymlinkPreview.preview) is StagedFileIntegrityResult.Failure
            )
            val internalLinkExec = repo.executeStagedImport(internalSymlinkPreview, cacheRoot)
            assertTrue("executeStagedImport must reject internal symlink, got $internalLinkExec", internalLinkExec is StudyImportExecuteResult.Failure)
            assertEquals(StudyImportFailureReason.SHA256_MISMATCH, (internalLinkExec as StudyImportExecuteResult.Failure).reason)

            assertTrue("External target must survive symlink cleanup", siblingExternal.exists())
            assertTrue("Active sibling staged file must survive symlink cleanup", preview2.preview.stagedFile.exists())
            assertTrue("External symlink should fail closed", Files.isSymbolicLink(externalSymlink.toPath()))
            assertTrue("Internal symlink should fail closed", Files.isSymbolicLink(internalSymlink.toPath()))
            Files.deleteIfExists(externalSymlink.toPath())
            Files.deleteIfExists(internalSymlink.toPath())

            repo.cleanupStagedImportPreview(preview2, cacheRoot)
            assertFalse("preview2 staged file should be deleted", preview2.preview.stagedFile.exists())
            assertNoStagedFilesRemain()
        } finally {
            Files.deleteIfExists(externalSymlink.toPath())
            Files.deleteIfExists(internalSymlink.toPath())
            repo.cleanupStagedImportPreview(preview1, cacheRoot)
            repo.cleanupStagedImportPreview(preview2, cacheRoot)
            siblingExternal.delete()
            prefixLookalikeDir.deleteRecursively()
            File(cacheRoot, "other_$uniqueTag").deleteRecursively()
        }
    }

    /**
     * API 26 ACTIVE concurrent-import verification exercising genuine two-coroutine execution on
     * [Dispatchers.IO] using the cached Robolectric SDK 26 artifact.
     *
     * Coverage boundary:
     * - Covered here under Robolectric API 26: [DatabaseMutationCoordinator] ACTIVE phase mutex
     *   gating, rejection of concurrent second import with retryable [StudyImportFailureReason.IMPORT_IN_PROGRESS],
     *   staged file preservation on rejection, deterministic transactional completion of first import,
     *   generation increment, and explicit cleanup isolation.
     * - Still requires real-device / SDK 36 verification: Android 16 (SDK 36) framework runtime and
     *   SQLite library parity plus real-device kernel `O_NOFOLLOW` FD pinning.
     */
    @Test
    @Config(sdk = [26])
    fun api26SecondExecuteStagedImportWhileFirstIsActiveIsRejectedWithoutCorruptingFirstImport() = runBlocking {
        assertEquals(26, Build.VERSION.SDK_INT)

        val uniqueTag = "api26_active_${System.nanoTime()}"
        val db = newInMemoryDb()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val firstEnteredActive = CompletableDeferred<Unit>()
        val releaseFirstImport = CompletableDeferred<Unit>()

        val repo1 = newRepository(
            database = db,
            beforeBatchInsertHook = { tableName, _ ->
                if (tableName == "tasks") {
                    firstEnteredActive.complete(Unit)
                    releaseFirstImport.await()
                }
            }
        )
        val repo2 = newRepository(db)

        var preview1: StudyImportSessionPreview? = null
        var preview2: StudyImportSessionPreview? = null
        var firstJob: Deferred<StudyImportExecuteResult>? = null

        try {
            seedSampleDatasetA(db)
            val expectedDisplayName = "Active Winner $uniqueTag"
            preview1 = stageBackupFromBytes(
                repo1,
                "active_first_$uniqueTag",
                buildBackupBytes(displayName = expectedDisplayName, taskCount = 8)
            )
            preview2 = stageBackupFromBytes(
                repo2,
                "active_second_$uniqueTag",
                buildBackupBytes(displayName = "Blocked Contender $uniqueTag", taskCount = 3)
            )

            firstJob = async(Dispatchers.IO) {
                repo1.executeStagedImport(preview1, cacheRoot)
            }
            firstEnteredActive.await()
            assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)

            val secondResult = repo2.executeStagedImport(preview2, cacheRoot)
            assertTrue(
                "Expected IMPORT_IN_PROGRESS failure, got $secondResult",
                secondResult is StudyImportExecuteResult.Failure
            )
            val secondFailure = secondResult as StudyImportExecuteResult.Failure
            assertEquals(StudyImportFailureReason.IMPORT_IN_PROGRESS, secondFailure.reason)
            assertTrue(secondFailure.isRetryable)
            assertTrue(secondFailure.stagedFilePreserved)
            assertTrue(preview2.preview.stagedFile.exists())

            releaseFirstImport.complete(Unit)
            val firstResult = firstJob.await()
            assertTrue(
                "Expected first import Success, got $firstResult",
                firstResult is StudyImportExecuteResult.Success
            )
            assertEquals(1L, (firstResult as StudyImportExecuteResult.Success).resultingGeneration)
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(expectedDisplayName, db.userProfileDao().getProfile()?.displayName)
            assertEquals(8, db.taskDao().getAllTasksSync().size)
            assertFalse(preview1.preview.stagedFile.exists())
            assertTrue(preview2.preview.stagedFile.exists())

            repo2.cleanupStagedImportPreview(preview2, cacheRoot)
            assertFalse(preview2.preview.stagedFile.exists())
            assertNoStagedFilesRemain()
        } finally {
            firstEnteredActive.complete(Unit)
            releaseFirstImport.complete(Unit)
            withContext(NonCancellable) {
                firstJob?.let { job ->
                    if (!job.isCompleted) {
                        runCatching { job.cancelAndJoin() }
                    }
                }
                repo1.cleanupStagedImportPreview(preview1, cacheRoot)
                repo2.cleanupStagedImportPreview(preview2, cacheRoot)
                runCatching { db.close() }
            }
        }
    }

    private data class FullDbSnapshot(
        val profile: UserProfileEntity?,
        val subjects: List<SubjectEntity>,
        val chapters: List<ChapterEntity>,
        val backlogs: List<BacklogEntity>,
        val tasks: List<TaskEntity>,
        val logs: List<StudyLogEntity>,
        val chats: List<ChatMessageEntity>
    )

    companion object {
        const val TEST_SAF_AUTHORITY = "com.example.test.import.coordinator.documents"
    }

    class IntegrationSafDocumentsProvider : DocumentsProvider() {

        data class DocEntry(
            val docId: String,
            val displayName: String,
            val file: File,
            val supportsDelete: Boolean
        )

        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor =
            MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                DocumentsContract.Document.COLUMN_FLAGS,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val cursor = MatrixCursor(cols)
            val row = cols.map<String, Any?> { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry.docId
                    OpenableColumns.DISPLAY_NAME -> entry.displayName
                    OpenableColumns.SIZE -> entry.file.length()
                    DocumentsContract.Document.COLUMN_FLAGS ->
                        if (entry.supportsDelete) DocumentsContract.Document.FLAG_SUPPORTS_DELETE else 0
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/json"
                    else -> null
                }
            }.toTypedArray()
            cursor.addRow(row)
            return cursor
        }

        override fun queryChildDocuments(
            parentDocumentId: String?,
            projection: Array<out String>?,
            sortOrder: String?
        ): Cursor = MatrixCursor(projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            if (mode.contains("w")) {
                return ParcelFileDescriptor.open(
                    entry.file,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun deleteDocument(documentId: String) {
            val entry = entries.remove(documentId) ?: throw FileNotFoundException("Missing doc $documentId")
            entry.file.delete()
        }

        companion object {
            private val entries = ConcurrentHashMap<String, DocEntry>()
            private val rootDir: File by lazy {
                File(
                    ApplicationProvider.getApplicationContext<Context>().cacheDir,
                    "import_coord_saf_provider"
                ).apply { mkdirs() }
            }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
            }

            fun putEmptyDocument(docId: String, displayName: String, supportsDelete: Boolean = true): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(0))
                }
                entries[docId] = DocEntry(docId, displayName, file, supportsDelete)
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun putPopulatedDocument(docId: String, displayName: String, content: ByteArray): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = DocEntry(docId, displayName, file, supportsDelete = true)
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun hasDocument(docId: String): Boolean = entries.containsKey(docId)

            fun getBackingFile(docId: String): File? = entries[docId]?.file
        }
    }
}

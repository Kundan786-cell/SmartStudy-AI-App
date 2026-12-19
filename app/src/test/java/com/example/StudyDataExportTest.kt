package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.export.BackupCacheTempRegistry
import com.example.data.export.CleanupStatus
import com.example.data.export.ExportBacklog
import com.example.data.export.ExportChapter
import com.example.data.export.ExportChatMessage
import com.example.data.export.ExportRecordCounts
import com.example.data.export.ExportStudyLog
import com.example.data.export.ExportSubject
import com.example.data.export.ExportTask
import com.example.data.export.ExportUserProfile
import com.example.data.export.StudyDataExportDocument
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyExportFailureReason
import com.example.data.export.StudyExportResult
import com.example.data.export.StudyImportStageResult
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.StudyRepository
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.StudyViewModel
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Buffer
import okio.BufferedSink
import okio.Source
import okio.Timeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class StudyDataExportTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var repository: StudyRepository
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = StudyRepository(database)
        tempDir = File(context.cacheDir, "export_tests_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        database.close()
        tempDir.deleteRecursively()
        ExportTestSafDocumentsProvider.reset()
    }

    @Test
    fun exportAllSevenTablesPreservesAllFieldsIdsTimestampsAndRelationships() = runBlocking {
        val profile = UserProfileEntity(
            id = 1L,
            displayName = "Aarav Sharma",
            grade = "12",
            stream = "PCM",
            targetExams = "JEE_MAIN,JEE_ADV,CBSE",
            targetYear = 2026,
            schoolOrCoaching = "Resonance",
            dailyTargetHours = 8.5f,
            productiveTimeSlots = "EARLY_MORNING,EVENING",
            breakPreferenceMinutes = 15,
            streakCurrent = 9,
            streakLongest = 21,
            lastActiveDate = "2026-03-14",
            onboardingCompleted = true
        )
        val subjects = listOf(
            SubjectEntity("chemistry", "Chemistry", "#10B981", "flask", 14, 5, 4),
            SubjectEntity("physics", "Physics", "#3B82F6", "atom", 12, 4, 5)
        )
        val chapters = listOf(
            ChapterEntity(
                id = "chem_12_electrochem",
                subjectId = "chemistry",
                name = "Electrochemistry",
                classLevel = "12",
                weightageInTargetExam = "HIGH",
                status = "PRACTICE_PENDING",
                confidenceLevel = 3,
                keyFormulaSummary = "E = E0 - (0.059/n)logQ"
            ),
            ChapterEntity(
                id = "phy_11_rotational",
                subjectId = "physics",
                name = "Rotational Motion",
                classLevel = "11",
                weightageInTargetExam = "HIGH",
                status = "MASTERED",
                confidenceLevel = 5,
                keyFormulaSummary = "I = Sum(m * r^2)"
            )
        )
        val backlogs = listOf(
            BacklogEntity(
                id = "bl_cleared_2",
                subjectId = "chemistry",
                chapterName = "Chemical Kinetics",
                topicTitle = "First Order Decay",
                urgency = "MODERATE",
                difficulty = "EASY",
                estimatedHoursToClear = 2.0f,
                recoveredHours = 2.0f,
                status = "CLEARED",
                scheduledRecoveryDate = null,
                createdReason = "MISSED_DEADLINE",
                createdAt = 1773100000123L
            ),
            BacklogEntity(
                id = "bl_partial_1",
                subjectId = "physics",
                chapterName = "Rotational Motion",
                topicTitle = "Rolling Without Slipping",
                urgency = "CRITICAL",
                difficulty = "HARD",
                estimatedHoursToClear = 3.5f,
                recoveredHours = 1.5f,
                status = "PARTIALLY_RECOVERED",
                scheduledRecoveryDate = "2026-03-16",
                createdReason = "UNATTENDED_COACHING",
                createdAt = 1773000000456L
            )
        )
        val tasks = listOf(
            TaskEntity(
                id = 101L,
                subjectId = "physics",
                chapterId = "phy_11_rotational",
                title = "Rotational Numericals",
                description = "Solve HCV Q1-Q35",
                taskType = "PROBLEM_SOLVING",
                priority = "CRITICAL",
                status = "COMPLETED",
                scheduledDate = "2026-03-13",
                scheduledStartTime = "06:30",
                estimatedMinutes = 90,
                actualMinutesSpent = 90,
                isBacklog = true,
                backlogReferenceId = "bl_partial_1",
                createdAt = 1773200000111L,
                completedAt = 1773205400222L
            ),
            TaskEntity(
                id = 102L,
                subjectId = "chemistry",
                chapterId = null,
                title = "Electrochemistry Formula Sheet",
                description = "",
                taskType = "REVISION",
                priority = "MEDIUM",
                status = "PENDING",
                scheduledDate = "2026-03-15",
                scheduledStartTime = null,
                estimatedMinutes = 45,
                actualMinutesSpent = 0,
                isBacklog = false,
                backlogReferenceId = null,
                createdAt = 1773250000333L,
                completedAt = null
            )
        )
        val studyLogs = listOf(
            StudyLogEntity(
                id = 201L,
                taskId = 101L,
                subjectId = "physics",
                sessionMinutes = 90,
                sessionDate = "2026-03-13",
                timestamp = 1773205400222L
            ),
            StudyLogEntity(
                id = 202L,
                taskId = null, // historical / detached Pomodoro log
                subjectId = "chemistry",
                sessionMinutes = 35,
                sessionDate = "2026-03-10",
                timestamp = 1772950000999L
            )
        )
        val chatMessages = listOf(
            ChatMessageEntity(
                id = 301L,
                role = "user",
                content = "Derive Nernst equation at 298K.",
                timestamp = 1773300000000L
            ),
            ChatMessageEntity(
                id = 302L,
                role = "model",
                content = "E = E0 - (0.0591 / n) * log10(Q)",
                timestamp = 1773300004500L
            )
        )

        database.userProfileDao().insertOrUpdate(profile)
        database.subjectDao().insertAll(subjects)
        database.chapterDao().insertAll(chapters)
        database.backlogDao().insertAll(backlogs)
        database.taskDao().insertTasks(tasks)
        studyLogs.forEach { database.studyLogDao().insertLog(it) }
        chatMessages.forEach { database.chatDao().insertMessage(it) }

        val fixedEpochMillis = 1773500000000L
        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            clockMillis = { fixedEpochMillis }
        )
        val outFile = File(tempDir, "all_seven_tables.json")
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))

        assertTrue("Expected export success, got $result", result is StudyExportResult.Success)
        val success = result as StudyExportResult.Success
        assertEquals(1, success.formatVersion)
        assertEquals(2, success.roomSchemaVersion)
        assertEquals("2026-03-14T14:53:20Z", success.exportedAt)
        assertEquals(
            ExportRecordCounts(
                userProfiles = 1,
                subjects = 2,
                chapters = 2,
                tasks = 2,
                backlogs = 2,
                studyLogs = 2,
                chatMessages = 2
            ),
            success.recordCounts
        )
        assertTrue(outFile.exists() && outFile.length() == success.byteCount)

        // Independent org.json verification
        val jsonText = outFile.readText()
        val rootJson = JSONObject(jsonText)
        assertEquals(1, rootJson.getInt("formatVersion"))
        assertEquals("smartstudy.backup", rootJson.getString("formatId"))
        assertEquals("2026-03-14T14:53:20Z", rootJson.getString("exportedAt"))
        assertEquals(fixedEpochMillis, rootJson.getLong("exportedAtEpochMillis"))
        assertEquals(2, rootJson.getInt("roomSchemaVersion"))

        val dataJson = rootJson.getJSONObject("data")
        assertEquals(1, dataJson.getJSONArray("userProfiles").length())
        assertEquals(2, dataJson.getJSONArray("subjects").length())
        assertEquals(2, dataJson.getJSONArray("chapters").length())
        assertEquals(2, dataJson.getJSONArray("tasks").length())
        assertEquals(2, dataJson.getJSONArray("backlogs").length())
        assertEquals(2, dataJson.getJSONArray("studyLogs").length())
        assertEquals(2, dataJson.getJSONArray("chatMessages").length())

        // Verify nullable fields are preserved explicitly as JSON null
        val secondTaskJson = dataJson.getJSONArray("tasks").getJSONObject(1)
        assertEquals(102L, secondTaskJson.getLong("id"))
        assertTrue(secondTaskJson.isNull("chapterId"))
        assertTrue(secondTaskJson.isNull("scheduledStartTime"))
        assertTrue(secondTaskJson.isNull("backlogReferenceId"))
        assertTrue(secondTaskJson.isNull("completedAt"))

        val secondLogJson = dataJson.getJSONArray("studyLogs").getJSONObject(1)
        assertEquals(202L, secondLogJson.getLong("id"))
        assertTrue(secondLogJson.isNull("taskId"))
        assertEquals("2026-03-10", secondLogJson.getString("sessionDate"))
        assertEquals(1772950000999L, secondLogJson.getLong("timestamp"))

        // Moshi full structural round-trip verification across every entity & field
        val parsedDoc = Moshi.Builder().build()
            .adapter(StudyDataExportDocument::class.java)
            .fromJson(jsonText)
        assertNotNull(parsedDoc)
        assertEquals(listOf(profile.toTestDto()), parsedDoc!!.data.userProfiles)
        assertEquals(subjects.sortedBy { it.id }.map { it.toTestDto() }, parsedDoc.data.subjects)
        assertEquals(chapters.sortedBy { it.id }.map { it.toTestDto() }, parsedDoc.data.chapters)
        assertEquals(tasks.sortedBy { it.id }.map { it.toTestDto() }, parsedDoc.data.tasks)
        assertEquals(backlogs.sortedBy { it.id }.map { it.toTestDto() }, parsedDoc.data.backlogs)
        assertEquals(studyLogs.sortedBy { it.id }.map { it.toTestDto() }, parsedDoc.data.studyLogs)
        assertEquals(chatMessages.sortedBy { it.id }.map { it.toTestDto() }, parsedDoc.data.chatMessages)
    }

    @Test
    fun exportEmptyDatabaseProducesValidVersionedJsonWithZeroCounts() = runBlocking {
        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val outFile = File(tempDir, "empty_db.json")

        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))

        assertTrue("Expected success for empty DB, got $result", result is StudyExportResult.Success)
        val success = result as StudyExportResult.Success
        assertEquals(1, success.formatVersion)
        assertEquals(2, success.roomSchemaVersion)
        assertEquals(0, success.recordCounts.totalRecords)

        val rootJson = JSONObject(outFile.readText())
        assertEquals(1, rootJson.getInt("formatVersion"))
        assertEquals(2, rootJson.getInt("roomSchemaVersion"))
        val dataJson = rootJson.getJSONObject("data")
        listOf(
            "userProfiles",
            "subjects",
            "chapters",
            "tasks",
            "backlogs",
            "studyLogs",
            "chatMessages"
        ).forEach { key ->
            assertEquals("Expected empty array for '$key'", 0, dataJson.getJSONArray(key).length())
        }
    }

    @Test
    fun exportIsStrictlyReadOnlyAndPreservesAllRoomRecords() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val beforeProfile = database.userProfileDao().getProfile()
        val beforeSubjects = database.subjectDao().getAllSubjectsSync()
        val beforeChapters = database.chapterDao().getAllChaptersSync()
        val beforeTasks = database.taskDao().getAllTasks().first()
        val beforeBacklogs = database.backlogDao().getAllBacklogs().first()
        val beforeLogs = database.studyLogDao().getAllLogsSync()
        val beforeChats = database.chatDao().getAllMessages().first()

        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val firstFile = File(tempDir, "read_only_1.json")
        val secondFile = File(tempDir, "read_only_2.json")

        assertTrue(exporter.exportToUri(context.contentResolver, Uri.fromFile(firstFile)) is StudyExportResult.Success)
        assertTrue(exporter.exportToUri(context.contentResolver, Uri.fromFile(secondFile)) is StudyExportResult.Success)

        assertEquals(beforeProfile, database.userProfileDao().getProfile())
        assertEquals(beforeSubjects, database.subjectDao().getAllSubjectsSync())
        assertEquals(beforeChapters, database.chapterDao().getAllChaptersSync())
        assertEquals(beforeTasks, database.taskDao().getAllTasks().first())
        assertEquals(beforeBacklogs, database.backlogDao().getAllBacklogs().first())
        assertEquals(beforeLogs, database.studyLogDao().getAllLogsSync())
        assertEquals(beforeChats, database.chatDao().getAllMessages().first())

        database.openHelper.readableDatabase.query("PRAGMA integrity_check").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("ok", c.getString(0))
        }
    }

    @Test
    fun exportExcludesSecretsApiKeysTokensAndPreferences() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val secretApiKey = "AIzaSySecretUnitTestKey_DoNotExport_9988"
        val secretAuthToken = "Bearer_TestAuthToken_XYZ_7766"
        val secretPassword = "SuperSecretPassword!42"

        context.getSharedPreferences("auth_prefs", Context.MODE_PRIVATE).edit()
            .putString("apiKey", secretApiKey)
            .putString("authToken", secretAuthToken)
            .putString("password", secretPassword)
            .commit()

        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val outFile = File(tempDir, "no_secrets.json")
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))

        assertTrue(result is StudyExportResult.Success)
        val jsonText = outFile.readText()
        assertFalse(jsonText.contains(secretApiKey))
        assertFalse(jsonText.contains(secretAuthToken))
        assertFalse(jsonText.contains(secretPassword))

        val rootJson = JSONObject(jsonText)
        val keys = rootJson.keys().asSequence().toSet()
        assertEquals(StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS, keys)
    }

    @Test
    fun exportRefusesToOverwriteExistingNonEmptyFile() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val existingContent = """{"important":"do-not-overwrite-this-backup"}"""
        val existingFile = File(tempDir, "existing_backup.json").apply {
            writeText(existingContent)
        }

        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(existingFile))

        assertTrue("Expected Failure on non-empty destination, got $result", result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.DESTINATION_NOT_EMPTY, failure.reason)
        assertEquals(existingContent, existingFile.readText())
    }

    @Test
    fun exportHandlesNullOutputStreamAndWriteExceptionsSafely() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)

        // 1. Unwritable / non-existent authority content URI
        val invalidUri = Uri.parse("content://com.example.nonexistent.provider/missing/backup.json")
        val uriFailure = exporter.exportToUri(context.contentResolver, invalidUri)
        assertTrue(uriFailure is StudyExportResult.Failure)
        assertEquals(
            StudyExportFailureReason.DESTINATION_UNVERIFIED,
            (uriFailure as StudyExportResult.Failure).reason
        )

        // 2. Null OutputStream
        val nullStreamResult = exporter.exportToStream { null }
        assertTrue(nullStreamResult is StudyExportResult.Failure)
        assertEquals(
            StudyExportFailureReason.STORAGE_WRITE_ERROR,
            (nullStreamResult as StudyExportResult.Failure).reason
        )

        // 3. Mid-stream IOException
        val throwingStreamResult = exporter.exportToStream {
            object : OutputStream() {
                override fun write(b: Int) {
                    throw IOException("Simulated disk full")
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    throw IOException("Simulated write I/O failure")
                }
            }
        }
        assertTrue(throwingStreamResult is StudyExportResult.Failure)
        assertEquals(
            StudyExportFailureReason.STORAGE_WRITE_ERROR,
            (throwingStreamResult as StudyExportResult.Failure).reason
        )
    }

    @Test
    fun exportAbortsBeforeWritingDestinationWhenValidationFails() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val destinationFile = File(tempDir, "should_remain_empty.json")
        assertFalse(destinationFile.exists())

        // Inject trailing invalid JSON during serialization so validation rejects it pre-write
        val corruptingExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            postSerializeHook = { sink: BufferedSink ->
                sink.writeUtf8("CORRUPTED_TRAILING_BYTES")
            }
        )

        val result = corruptingExporter.exportToUri(context.contentResolver, Uri.fromFile(destinationFile))

        assertTrue("Expected validation Failure, got $result", result is StudyExportResult.Failure)
        assertEquals(
            StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR,
            (result as StudyExportResult.Failure).reason
        )
        assertFalse("Destination file must not be created if validation fails", destinationFile.exists())
    }

    @Test
    fun exportLargeDatasetRunsOffMainThreadAndCompletesCleanly() = runBlocking {
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Bulk Test", onboardingCompleted = true)
        )
        database.subjectDao().insertAll(
            listOf(SubjectEntity("physics", "Physics", "#3B82F6", "atom", 10, 2, 5))
        )
        val bulkTasks = (1..500).map { i ->
            TaskEntity(
                id = i.toLong(),
                subjectId = "physics",
                title = "Bulk Task #$i",
                scheduledDate = "2026-03-14",
                estimatedMinutes = 30
            )
        }
        database.taskDao().insertTasks(bulkTasks)
        (1..600).forEach { i ->
            database.studyLogDao().insertLog(
                StudyLogEntity(
                    id = i.toLong(),
                    taskId = ((i - 1) % 500 + 1).toLong(),
                    subjectId = "physics",
                    sessionMinutes = 25,
                    sessionDate = "2026-03-14",
                    timestamp = 1773400000000L + i * 1000L
                )
            )
        }
        (1..400).forEach { i ->
            database.chatDao().insertMessage(
                ChatMessageEntity(
                    id = i.toLong(),
                    role = if (i % 2 == 0) "model" else "user",
                    content = "Bulk mentor message #$i with study derivation notes",
                    timestamp = 1773450000000L + i * 1000L
                )
            )
        }

        val dispatchedOffMainThread = AtomicBoolean(false)
        val checkingDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.IO.dispatch(context, Runnable {
                    if (Thread.currentThread() !== Looper.getMainLooper().thread) {
                        dispatchedOffMainThread.set(true)
                    }
                    block.run()
                })
            }
        }

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            ioDispatcher = checkingDispatcher
        )
        val outFile = File(tempDir, "large_export.json")
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))

        assertTrue("Expected large export to run off main thread", dispatchedOffMainThread.get())
        assertTrue("Expected success on large dataset, got $result", result is StudyExportResult.Success)
        val success = result as StudyExportResult.Success
        assertEquals(1502, success.recordCounts.totalRecords)
        assertEquals(500, success.recordCounts.tasks)
        assertEquals(600, success.recordCounts.studyLogs)
        assertEquals(400, success.recordCounts.chatMessages)

        val rootJson = JSONObject(outFile.readText())
        assertEquals(500, rootJson.getJSONObject("data").getJSONArray("tasks").length())
        assertEquals(600, rootJson.getJSONObject("data").getJSONArray("studyLogs").length())
        assertEquals(400, rootJson.getJSONObject("data").getJSONArray("chatMessages").length())
    }

    @Test
    fun viewModelAndSettingsScreenHandleExportSuccessCancellationAndFailure() {
        runBlocking {
            assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        }
        val app = context as Application
        val viewModel = StudyViewModel(app, repository, autoInitialize = false)

        // 1. Cancellation state
        viewModel.onExportDestinationCancelled()
        assertEquals(StudyExportResult.Cancelled, viewModel.exportResult.value)

        // 2. Dismiss resets state
        viewModel.dismissExportFeedback()
        assertNull(viewModel.exportResult.value)

        // 3. Export via ViewModel to file URI
        val outFile = File(tempDir, viewModel.suggestedExportFileName())
        viewModel.exportStudyDataToUri(Uri.fromFile(outFile))
        repeat(250) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (viewModel.exportResult.value != null) return@repeat
            Thread.sleep(20)
        }
        val vmResult = viewModel.exportResult.value
        assertTrue("Expected ViewModel export success, got $vmResult", vmResult is StudyExportResult.Success)
        assertFalse(viewModel.isExportingData.value)
        assertTrue(outFile.exists() && outFile.length() > 0L)

        // 4. SettingsScreen UI feedback rendering for Failure, Success, and Dismiss
        var feedbackResult by mutableStateOf<StudyExportResult?>(
            StudyExportResult.Failure(
                reason = StudyExportFailureReason.DESTINATION_NOT_EMPTY,
                message = "Selected file already contains data."
            )
        )
        composeTestRule.setContent {
            MyApplicationTheme {
                SettingsScreen(
                    profile = UserProfileEntity(id = 1L, displayName = "Test Aspirant", onboardingCompleted = true),
                    onUpdateProfile = {},
                    onResetOnboarding = {},
                    isExportingData = false,
                    exportResult = feedbackResult,
                    onDismissExportFeedback = { feedbackResult = null }
                )
            }
        }

        composeTestRule.onNodeWithTag("settings_screen")
            .performScrollToNode(hasTestTag("export_json_button"))
        composeTestRule.onNodeWithTag("export_json_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("settings_screen")
            .performScrollToNode(hasTestTag("export_feedback_banner"))
        composeTestRule.onNodeWithTag("export_feedback_banner").assertIsDisplayed()
        composeTestRule.onNodeWithTag("export_error_message")
            .assertTextContains("Selected file already contains data.")
        composeTestRule.onNodeWithTag("settings_screen")
            .performScrollToNode(hasTestTag("dismiss_export_feedback_button"))
        composeTestRule.onNodeWithTag("dismiss_export_feedback_button").performClick()
        composeTestRule.waitForIdle()
        assertNull(feedbackResult)
        composeTestRule.onNodeWithTag("export_feedback_banner").assertDoesNotExist()
    }

    @Test
    fun exportRefusesExistingZeroByteLocalFileWithoutModifyingOrDeletingIt() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val zeroByteFile = File(tempDir, "existing_empty.json").apply {
            createNewFile()
        }
        assertTrue(zeroByteFile.exists())
        assertEquals(0L, zeroByteFile.length())

        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(zeroByteFile))

        assertTrue("Expected failure on existing 0-byte file, got $result", result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.DESTINATION_ALREADY_EXISTS, failure.reason)
        assertEquals(CleanupStatus.NOT_NEEDED, failure.cleanupStatus)
        assertTrue("Existing 0-byte file must not be deleted", zeroByteFile.exists())
        assertEquals(0L, zeroByteFile.length())
    }

    @Test
    fun exportDeletesNewlyCreatedLocalFileAfterMidWriteIOExceptionAndPreservesDb() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val beforeSubjects = database.subjectDao().getAllSubjectsSync()
        val beforeTasks = database.taskDao().getAllTasks().first()

        val targetFile = File(tempDir, "partial_failure.json")
        assertFalse(targetFile.exists())
        val sawPartialBytes = AtomicBoolean(false)

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            outputStreamWrapper = { delegate ->
                object : OutputStream() {
                    private var written = 0
                    override fun write(b: Int) {
                        if (written >= 64) {
                            sawPartialBytes.set(targetFile.exists() && targetFile.length() > 0L)
                            throw IOException("Simulated mid-write disk failure")
                        }
                        delegate.write(b)
                        written++
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        val toWrite = minOf(len, (64 - written).coerceAtLeast(0))
                        if (toWrite > 0) {
                            delegate.write(b, off, toWrite)
                            delegate.flush()
                            written += toWrite
                        }
                        if (toWrite < len) {
                            sawPartialBytes.set(targetFile.exists() && targetFile.length() > 0L)
                            throw IOException("Simulated mid-write disk failure")
                        }
                    }

                    override fun flush() = delegate.flush()
                    override fun close() = delegate.close()
                }
            }
        )
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(targetFile))

        assertTrue("Expected partial bytes to be flushed before failure", sawPartialBytes.get())
        assertTrue("Expected write failure, got $result", result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.STORAGE_WRITE_ERROR, failure.reason)
        assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, failure.cleanupStatus)
        assertFalse("Incomplete local destination file must be removed after mid-write IOException", targetFile.exists())
        assertEquals(beforeSubjects, database.subjectDao().getAllSubjectsSync())
        assertEquals(beforeTasks, database.taskDao().getAllTasks().first())
    }

    @Test
    fun exportPreservesUnicodeHindiEmojisQuotesBackslashesAndNewlines() = runBlocking {
        val profile = UserProfileEntity(
            id = 1L,
            displayName = "आरव 🎯 Sharma \"AIR-1\" \\ JEE",
            schoolOrCoaching = "Allen\nKota\tBatch-A",
            onboardingCompleted = true
        )
        val subject = SubjectEntity("math", "गणित • Mathematics", "#F59E0B", "sigma", 1, 0, 5)
        val chapter = ChapterEntity(
            id = "math_calc",
            subjectId = "math",
            name = "Integrals ∫ dx",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "IN_PROGRESS",
            confidenceLevel = 4,
            keyFormulaSummary = "∫ e^x [f(x) + f'(x)] dx = e^x f(x) + C\n\\quad \"by parts\""
        )
        val task = TaskEntity(
            id = 51L,
            subjectId = "math",
            chapterId = "math_calc",
            title = "Revise \"Definite Integrals\" 🔥📚",
            description = "Line 1\nLine 2 \\ backslash \"quoted\"",
            taskType = "REVISION",
            priority = "HIGH",
            status = "PENDING",
            scheduledDate = "2026-03-14"
        )
        val chat = ChatMessageEntity(
            id = 91L,
            role = "user",
            content = "नमस्ते Mentor! Explain \\frac{d}{dx}(\"ln x\") 😊",
            timestamp = 1773500000100L
        )
        database.userProfileDao().insertOrUpdate(profile)
        database.subjectDao().insertAll(listOf(subject))
        database.chapterDao().insertAll(listOf(chapter))
        database.taskDao().insertTasks(listOf(task))
        database.chatDao().insertMessage(chat)

        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val outFile = File(tempDir, "unicode_export.json")
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))

        assertTrue("Expected Unicode export success, got $result", result is StudyExportResult.Success)
        val parsed = Moshi.Builder().build()
            .adapter(StudyDataExportDocument::class.java)
            .fromJson(outFile.readText(Charsets.UTF_8))!!

        assertEquals(profile.displayName, parsed.data.userProfiles.single().displayName)
        assertEquals(profile.schoolOrCoaching, parsed.data.userProfiles.single().schoolOrCoaching)
        assertEquals(subject.name, parsed.data.subjects.single().name)
        assertEquals(chapter.keyFormulaSummary, parsed.data.chapters.single().keyFormulaSummary)
        assertEquals(task.title, parsed.data.tasks.single().title)
        assertEquals(task.description, parsed.data.tasks.single().description)
        assertEquals(chat.content, parsed.data.chatMessages.single().content)
    }

    @Test
    fun exportRejectsNonFiniteFloatsBeforeWritingDestination() = runBlocking {
        // SQLite stores Float.POSITIVE_INFINITY / Float.NEGATIVE_INFINITY in NOT NULL REAL columns,
        // whereas Moshi rejects non-finite JSON numbers during serialization/validation.
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                displayName = "Infinity Profile Test",
                dailyTargetHours = Float.POSITIVE_INFINITY,
                onboardingCompleted = true
            )
        )
        val posInfFile = File(tempDir, "pos_inf_should_not_exist.json")
        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val posInfResult = exporter.exportToUri(context.contentResolver, Uri.fromFile(posInfFile))

        assertTrue("Expected serialization failure on Float.POSITIVE_INFINITY, got $posInfResult", posInfResult is StudyExportResult.Failure)
        assertEquals(
            StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR,
            (posInfResult as StudyExportResult.Failure).reason
        )
        assertFalse(posInfFile.exists())

        // Also check Float.NEGATIVE_INFINITY in BacklogEntity
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Valid Profile", dailyTargetHours = 6.0f, onboardingCompleted = true)
        )
        database.subjectDao().insertAll(listOf(SubjectEntity("phy", "Physics", "#3B82F6", "atom", 1, 0, 5)))
        database.backlogDao().insertAll(
            listOf(
                BacklogEntity(
                    id = "bl_inf",
                    subjectId = "phy",
                    chapterName = "Optics",
                    topicTitle = "Lens",
                    urgency = "HIGH",
                    difficulty = "MEDIUM",
                    estimatedHoursToClear = Float.NEGATIVE_INFINITY,
                    recoveredHours = 0f,
                    status = "ACTIVE",
                    scheduledRecoveryDate = null,
                    createdReason = "MISSED",
                    createdAt = 1773500000200L
                )
            )
        )
        val negInfFile = File(tempDir, "neg_inf_should_not_exist.json")
        val negInfResult = exporter.exportToUri(context.contentResolver, Uri.fromFile(negInfFile))

        assertTrue("Expected serialization failure on Float.NEGATIVE_INFINITY, got $negInfResult", negInfResult is StudyExportResult.Failure)
        assertEquals(
            StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR,
            (negInfResult as StudyExportResult.Failure).reason
        )
        assertFalse(negInfFile.exists())
    }

    @Test
    fun exportFailsWithImportInProgressDuringCoordinatorPendingAndCleansSafPlaceholder() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        registerExportTestSafProvider()

        val docId = "pending_empty_doc"
        val docUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "pending_export.json")
        val localFile = File(tempDir, "pending_export.json")

        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)

        try {
            val exporter = StudyDataExporter(
                database = database,
                cacheDir = tempDir,
                appContext = context
            )

            val safResult = exporter.exportToUri(context.contentResolver, docUri)
            assertTrue("Expected Failure during PENDING, got $safResult", safResult is StudyExportResult.Failure)
            val safFailure = safResult as StudyExportResult.Failure
            assertEquals(StudyExportFailureReason.IMPORT_IN_PROGRESS, safFailure.reason)
            assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, safFailure.cleanupStatus)
            assertFalse("Verified empty SAF placeholder must be cleaned up", ExportTestSafDocumentsProvider.hasDocument(docId))
            assertEquals(1, ExportTestSafDocumentsProvider.deleteCalls.get())
            assertEquals(0, ExportTestSafDocumentsProvider.writeOpenCalls.get())

            val fileResult = exporter.exportToUri(context.contentResolver, Uri.fromFile(localFile))
            assertTrue("Expected Failure during PENDING for file URI, got $fileResult", fileResult is StudyExportResult.Failure)
            val fileFailure = fileResult as StudyExportResult.Failure
            assertEquals(StudyExportFailureReason.IMPORT_IN_PROGRESS, fileFailure.reason)
            assertEquals(CleanupStatus.NOT_NEEDED, fileFailure.cleanupStatus)
            assertFalse(localFile.exists())
            assertTrue(listStagingCacheFiles().isEmpty())
        } finally {
            coordinator.endImportAfterFailureOrCancellation(session)
        }
    }

    @Test
    fun exportFailsWithImportInProgressDuringCoordinatorActiveAndCleansSafPlaceholder() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        registerExportTestSafProvider()

        val docId = "active_empty_doc"
        val docUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "active_export.json")

        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        val txEntered = CompletableDeferred<Unit>()
        val releaseTx = CompletableDeferred<Unit>()

        val importJob = async(Dispatchers.IO) {
            coordinator.activateImportAndRunTransaction(database, session) {
                txEntered.complete(Unit)
                releaseTx.await()
            }
        }

        try {
            withTimeout(5_000) { txEntered.await() }
            assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)

            val exporter = StudyDataExporter(
                database = database,
                cacheDir = tempDir,
                appContext = context
            )
            val safResult = withTimeout(5_000) {
                exporter.exportToUri(context.contentResolver, docUri)
            }
            assertTrue("Expected fail-fast Failure during ACTIVE, got $safResult", safResult is StudyExportResult.Failure)
            val failure = safResult as StudyExportResult.Failure
            assertEquals(StudyExportFailureReason.IMPORT_IN_PROGRESS, failure.reason)
            assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, failure.cleanupStatus)
            assertFalse("Verified empty SAF placeholder must be removed during ACTIVE failure", ExportTestSafDocumentsProvider.hasDocument(docId))
            assertEquals(0, ExportTestSafDocumentsProvider.writeOpenCalls.get())

            val streamResult = withTimeout(5_000) {
                exporter.exportToStream { fail("OutputStream must not be opened when import is ACTIVE"); null }
            }
            assertTrue(streamResult is StudyExportResult.Failure)
            assertEquals(StudyExportFailureReason.IMPORT_IN_PROGRESS, (streamResult as StudyExportResult.Failure).reason)
            assertTrue(listStagingCacheFiles().isEmpty())
        } finally {
            releaseTx.complete(Unit)
            importJob.await()
        }
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
    }

    @Test
    fun exportNeverDeletesPreExistingNonEmptySafDocumentEvenDuringImport() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        registerExportTestSafProvider()

        val existingBytes = """{"existing":"keep-me"}""".toByteArray(Charsets.UTF_8)
        val docId = "populated_existing_doc"
        val docUri = ExportTestSafDocumentsProvider.putPopulatedDocument(docId, "existing.json", existingBytes)
        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session

        try {
            val exporter = StudyDataExporter(database = database, cacheDir = tempDir, appContext = context)
            val result = exporter.exportToUri(context.contentResolver, docUri)
            assertTrue(result is StudyExportResult.Failure)
            val failure = result as StudyExportResult.Failure
            assertEquals(StudyExportFailureReason.DESTINATION_NOT_EMPTY, failure.reason)
            assertEquals(CleanupStatus.NOT_NEEDED, failure.cleanupStatus)
            assertTrue(ExportTestSafDocumentsProvider.hasDocument(docId))
            assertEquals(0, ExportTestSafDocumentsProvider.deleteCalls.get())
            assertEquals(String(existingBytes, Charsets.UTF_8), ExportTestSafDocumentsProvider.getBackingFile(docId)?.readText())
        } finally {
            coordinator.endImportAfterFailureOrCancellation(session)
        }
    }

    @Test
    fun exportReleasesCoordinatorMutexBeforeSerializationAndSafOutputOperations() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        val generationAtStart = coordinator.dbGeneration.value

        val serializeHookEntered = AtomicBoolean(false)
        val mutationDuringSerialize = AtomicBoolean(false)
        val streamHookEntered = AtomicBoolean(false)
        val mutationDuringStreamWrite = AtomicBoolean(false)

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            postSerializeHook = { _ ->
                serializeHookEntered.set(true)
                val outcome = runBlocking(Dispatchers.IO) {
                    withTimeout(2_000) {
                        coordinator.withMutation(database, expectedGeneration = generationAtStart) {
                            "mutated-while-serializing"
                        }
                    }
                }
                mutationDuringSerialize.set(outcome is MutationResult.Success)
            },
            outputStreamWrapper = { delegate ->
                object : OutputStream() {
                    private var checkedOnce = false
                    private fun verifyMutexReleased() {
                        if (!checkedOnce) {
                            checkedOnce = true
                            streamHookEntered.set(true)
                            val outcome = runBlocking(Dispatchers.IO) {
                                withTimeout(2_000) {
                                    repository.addTask(
                                        TaskEntity(
                                            subjectId = "physics",
                                            title = "Task added during SAF stream write",
                                            scheduledDate = "2026-03-14",
                                            estimatedMinutes = 30
                                        ),
                                        expectedGeneration = generationAtStart
                                    )
                                }
                            }
                            mutationDuringStreamWrite.set(outcome is MutationResult.Success)
                        }
                    }

                    override fun write(b: Int) {
                        verifyMutexReleased()
                        delegate.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        verifyMutexReleased()
                        delegate.write(b, off, len)
                    }

                    override fun flush() = delegate.flush()
                    override fun close() = delegate.close()
                }
            }
        )

        val outFile = File(tempDir, "mutex_released_test.json")
        val initialTasksCount = database.taskDao().getAllTasksSync().size
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))

        assertTrue("Expected export success, got $result", result is StudyExportResult.Success)
        assertTrue("Expected serialization hook to run", serializeHookEntered.get())
        assertTrue("Coordinator mutex must be released before serialization", mutationDuringSerialize.get())
        assertTrue("Expected output stream hook to run", streamHookEntered.get())
        assertTrue("Coordinator mutex must be released before SAF/output writing", mutationDuringStreamWrite.get())

        val success = result as StudyExportResult.Success
        assertEquals(generationAtStart, success.exportedGeneration)
        // Snapshot was captured before the task mutation occurred during SAF write
        assertEquals(initialTasksCount, success.recordCounts.tasks)
        assertEquals(initialTasksCount + 1, database.taskDao().getAllTasksSync().size)
        assertTrue(listStagingCacheFiles().isEmpty())
    }

    @Test
    fun exportCancellationDuringSerializationPropagatesCancellationExceptionAndCleansArtifacts() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerExportTestSafProvider()
        val docId = "cancel_during_serialize_doc"
        val docUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "cancel_serialize.json")

        val enteredSerialize = CountDownLatch(1)
        val allowSerializeReturn = CountDownLatch(1)
        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            postSerializeHook = { _ ->
                enteredSerialize.countDown()
                allowSerializeReturn.await(5, TimeUnit.SECONDS)
            }
        )

        val job = async(Dispatchers.IO) {
            exporter.exportToUri(context.contentResolver, docUri)
        }
        assertTrue(enteredSerialize.await(5, TimeUnit.SECONDS))
        job.cancel()
        allowSerializeReturn.countDown()

        try {
            job.await()
            fail("Expected CancellationException to propagate from cancelled export")
        } catch (_: CancellationException) {
            // Expected
        }

        assertTrue("Temp staging files must be deleted after cancellation", listStagingCacheFiles().isEmpty())
        assertFalse("Empty SAF placeholder must be cleaned up on cancellation", ExportTestSafDocumentsProvider.hasDocument(docId))
        assertEquals(1, ExportTestSafDocumentsProvider.deleteCalls.get())
        assertEquals(0, ExportTestSafDocumentsProvider.writeOpenCalls.get())
    }

    @Test
    fun exportCancellationDuringStreamCopyPropagatesCancellationExceptionAndCleansPartialDestinations() = runBlocking {
        // Seed enough records to span multiple 8 KiB copy iterations so ensureActive() inside copy loop triggers
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Cancel Stream User", onboardingCompleted = true)
        )
        database.subjectDao().insertAll(listOf(SubjectEntity("physics", "Physics", "#3B82F6", "atom", 10, 2, 5)))
        val manyTasks = (1..250).map { i ->
            TaskEntity(
                id = i.toLong(),
                subjectId = "physics",
                title = "Cancel copy test task #$i with extra padding text",
                description = "Detailed study notes for cancellation test #${i}_".repeat(4),
                scheduledDate = "2026-03-14"
            )
        }
        database.taskDao().insertTasks(manyTasks)

        // 1. SAF destination cancellation mid-copy
        registerExportTestSafProvider()
        val safDocId = "cancel_during_copy_saf_doc"
        val safDocUri = ExportTestSafDocumentsProvider.putEmptyDocument(safDocId, "cancel_copy.json")

        val safFirstChunkWritten = CountDownLatch(1)
        val releaseSafNextChunk = CountDownLatch(1)
        val safWriteChunks = AtomicInteger(0)
        val safExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            outputStreamWrapper = { delegate ->
                object : OutputStream() {
                    override fun write(b: Int) = delegate.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        delegate.write(b, off, len)
                        delegate.flush()
                        if (safWriteChunks.incrementAndGet() == 1) {
                            safFirstChunkWritten.countDown()
                            releaseSafNextChunk.await(5, TimeUnit.SECONDS)
                        }
                    }

                    override fun flush() = delegate.flush()
                    override fun close() = delegate.close()
                }
            }
        )

        val safJob = async(Dispatchers.IO) {
            safExporter.exportToUri(context.contentResolver, safDocUri)
        }
        assertTrue(safFirstChunkWritten.await(5, TimeUnit.SECONDS))
        safJob.cancel()
        releaseSafNextChunk.countDown()

        try {
            safJob.await()
            fail("Expected CancellationException during SAF stream copy")
        } catch (_: CancellationException) {
            // Expected
        }
        assertFalse("Partial SAF document must be cleaned up on cancellation", ExportTestSafDocumentsProvider.hasDocument(safDocId))
        assertEquals(1, ExportTestSafDocumentsProvider.writeOpenCalls.get())
        assertEquals(
            "SAF destination deletion must occur exactly once on cancellation",
            1,
            ExportTestSafDocumentsProvider.deleteCalls.get()
        )
        assertEquals(
            "SAF destination deletion must occur exactly once for $safDocId",
            1,
            ExportTestSafDocumentsProvider.deleteCallsFor(safDocId)
        )
        assertTrue(listStagingCacheFiles().isEmpty())

        // 2. Local file:// destination cancellation mid-copy
        val localPartialFile = File(tempDir, "cancel_local_partial.json")
        val localFirstChunkWritten = CountDownLatch(1)
        val releaseLocalNextChunk = CountDownLatch(1)
        val localWriteChunks = AtomicInteger(0)
        val localExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            outputStreamWrapper = { delegate ->
                object : OutputStream() {
                    override fun write(b: Int) = delegate.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        delegate.write(b, off, len)
                        delegate.flush()
                        if (localWriteChunks.incrementAndGet() == 1) {
                            localFirstChunkWritten.countDown()
                            releaseLocalNextChunk.await(5, TimeUnit.SECONDS)
                        }
                    }

                    override fun flush() = delegate.flush()
                    override fun close() = delegate.close()
                }
            }
        )

        val localJob = async(Dispatchers.IO) {
            localExporter.exportToUri(context.contentResolver, Uri.fromFile(localPartialFile))
        }
        assertTrue(localFirstChunkWritten.await(5, TimeUnit.SECONDS))
        localJob.cancel()
        releaseLocalNextChunk.countDown()

        try {
            localJob.await()
            fail("Expected CancellationException during local file stream copy")
        } catch (_: CancellationException) {
            // Expected
        }
        assertFalse("Incomplete local destination file must be deleted on cancellation", localPartialFile.exists())
        assertTrue(listStagingCacheFiles().isEmpty())
    }

    @Test
    fun exportRecordsCoordinatorGenerationWithoutModifyingFormatV1JsonContract() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        assertEquals(0L, coordinator.dbGeneration.value)

        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val gen0File = File(tempDir, "gen0_export.json")
        val gen0Result = exporter.exportToUri(context.contentResolver, Uri.fromFile(gen0File))

        assertTrue(gen0Result is StudyExportResult.Success)
        val success0 = gen0Result as StudyExportResult.Success
        assertEquals(0L, success0.exportedGeneration)
        val gen0Keys = JSONObject(gen0File.readText()).keys().asSequence().toSet()
        assertEquals(StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS, gen0Keys)

        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        coordinator.activateImportAndRunTransaction(database, session) {
            // Committed no-op transaction advances dbGeneration to 1
        }
        assertEquals(1L, coordinator.dbGeneration.value)

        val gen1File = File(tempDir, "gen1_export.json")
        val gen1Result = exporter.exportToUri(context.contentResolver, Uri.fromFile(gen1File))
        assertTrue(gen1Result is StudyExportResult.Success)
        val success1 = gen1Result as StudyExportResult.Success
        assertEquals(1L, success1.exportedGeneration)
        assertEquals(1, success1.formatVersion)
        val gen1Json = JSONObject(gen1File.readText())
        assertEquals(StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS, gen1Json.keys().asSequence().toSet())
        assertFalse(gen1Json.has("exportedGeneration"))
    }

    @Test
    fun exportExactTwentyThousandRecordLimitSucceedsAndImportsCleanly() = runBlocking {
        seedBulkTasksSnapshot(totalRecords = StudyDataImporter.MAX_TOTAL_RECORDS)

        val outFile = File(tempDir, "exact_20k_records.json")
        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)
        val result = exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))

        assertTrue("Expected Success at exact 20,000 limit, got $result", result is StudyExportResult.Success)
        val success = result as StudyExportResult.Success
        assertEquals(StudyDataImporter.MAX_TOTAL_RECORDS, success.recordCounts.totalRecords)
        assertEquals(19_998, success.recordCounts.tasks)
        assertTrue(outFile.exists() && outFile.length() <= StudyDataImporter.MAX_BACKUP_BYTES)
        assertTrue(listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })

        // Verify v1 importer accepts the exact 20,000-record streamed export
        registerExportTestSafProvider()
        val safInputUri = ExportTestSafDocumentsProvider.putPopulatedDocument(
            docId = "import_20k_doc",
            displayName = "exact_20k_records.json",
            content = outFile.readBytes()
        )
        val importer = StudyDataImporter(tempDir)
        val stageResult = importer.stageAndValidate(context.contentResolver, safInputUri)
        assertTrue("Expected PreviewReady for 20k export, got $stageResult", stageResult is StudyImportStageResult.PreviewReady)
        val preview = (stageResult as StudyImportStageResult.PreviewReady).preview
        assertEquals(StudyDataImporter.MAX_TOTAL_RECORDS, preview.recordCounts.totalRecords)
        importer.cleanupStagedFile(preview.stagedFile)
    }

    @Test
    fun exportTwentyThousandOneRecordsRejectedFailFastWithCleanup() = runBlocking {
        seedBulkTasksSnapshot(totalRecords = StudyDataImporter.MAX_TOTAL_RECORDS + 1)

        val cursorEntered = AtomicBoolean(false)
        registerExportTestSafProvider()
        val docId = "reject_20001_saf"
        val docUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "over_limit.json")
        val localTarget = File(tempDir, "over_limit_local.json")

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            cursorRowHook = { _, _ -> cursorEntered.set(true) }
        )

        val safResult = exporter.exportToUri(context.contentResolver, docUri)
        assertTrue("Expected TOO_MANY_RECORDS failure for SAF, got $safResult", safResult is StudyExportResult.Failure)
        val safFailure = safResult as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.TOO_MANY_RECORDS, safFailure.reason)
        assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, safFailure.cleanupStatus)
        assertFalse("SAF placeholder must be deleted on 20,001 limit failure", ExportTestSafDocumentsProvider.hasDocument(docId))
        assertEquals(0, ExportTestSafDocumentsProvider.writeOpenCalls.get())
        assertFalse("Must reject 20,001 records from COUNT(*) before iterating cursors", cursorEntered.get())

        val fileResult = exporter.exportToUri(context.contentResolver, Uri.fromFile(localTarget))
        assertTrue("Expected TOO_MANY_RECORDS failure for file URI, got $fileResult", fileResult is StudyExportResult.Failure)
        assertEquals(StudyExportFailureReason.TOO_MANY_RECORDS, (fileResult as StudyExportResult.Failure).reason)
        assertFalse(localTarget.exists())
        assertTrue(listStagingCacheFiles().isEmpty())
    }

    @Test
    fun exportExactTwentyFiveMiBByteLimitSucceedsAndOneByteOverFails() = runBlocking {
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Byte Limit User", onboardingCompleted = true)
        )
        database.subjectDao().insertAll(
            listOf(SubjectEntity("physics", "Physics", "#3B82F6", "atom", 0, 0, 5))
        )

        // 899 large chat messages + 1 adjustable tail message stays well under 20,000 records
        val chunkPayload = "a".repeat(29_080)
        val messageCount = 900
        val writableDb = database.openHelper.writableDatabase
        writableDb.beginTransaction()
        try {
            val stmt = writableDb.compileStatement(
                "INSERT INTO chat_messages (id, role, content, timestamp) VALUES (?, ?, ?, ?)"
            )
            for (i in 1..messageCount) {
                stmt.bindLong(1, i.toLong())
                stmt.bindString(2, "user")
                stmt.bindString(3, if (i < messageCount) chunkPayload else "x")
                stmt.bindLong(4, 1773500000000L + i)
                stmt.executeInsert()
                stmt.clearBindings()
            }
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }

        val fixedMillis = 1773500000000L
        val baselineExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            clockMillis = { fixedMillis }
        )
        val measureFile = File(tempDir, "measure_25mib.json")
        val measureRes = baselineExporter.exportToUri(context.contentResolver, Uri.fromFile(measureFile))
        assertTrue("Expected baseline success, got $measureRes", measureRes is StudyExportResult.Success)
        val baseBytes = (measureRes as StudyExportResult.Success).byteCount
        val remainingBytes = StudyDataImporter.MAX_BACKUP_BYTES - baseBytes
        assertTrue("Expected positive remaining headroom ($remainingBytes)", remainingBytes in 100L..32_000L)

        // Expand final chat message so UTF-8 JSON hits exact MAX_BACKUP_BYTES (26,214,400)
        val exactContent = "x" + "b".repeat(remainingBytes.toInt())
        writableDb.execSQL("UPDATE chat_messages SET content = ? WHERE id = ?", arrayOf<Any>(exactContent, messageCount))

        val exactFile = File(tempDir, "exact_25mib.json")
        val exactRes = baselineExporter.exportToUri(context.contentResolver, Uri.fromFile(exactFile))
        assertTrue("Expected Success at exact 25 MiB, got $exactRes", exactRes is StudyExportResult.Success)
        val exactSuccess = exactRes as StudyExportResult.Success
        assertEquals(StudyDataImporter.MAX_BACKUP_BYTES, exactSuccess.byteCount)
        assertEquals(StudyDataImporter.MAX_BACKUP_BYTES, exactFile.length())
        assertTrue(listStagingCacheFiles().isEmpty())

        // Verify v1 importer accepts exact 25 MiB export
        registerExportTestSafProvider()
        val exactSafInputUri = ExportTestSafDocumentsProvider.putPopulatedDocument(
            docId = "import_exact_25mib",
            displayName = "exact_25mib.json",
            content = exactFile.readBytes()
        )
        val importer = StudyDataImporter(tempDir)
        val stageExact = importer.stageAndValidate(context.contentResolver, exactSafInputUri)
        assertTrue("Expected PreviewReady at exact 25 MiB, got $stageExact", stageExact is StudyImportStageResult.PreviewReady)
        importer.cleanupStagedFile((stageExact as StudyImportStageResult.PreviewReady).preview.stagedFile)

        // Push serialized size to exact 25 MiB + 1 byte -> must fail BACKUP_TOO_LARGE
        writableDb.execSQL("UPDATE chat_messages SET content = ? WHERE id = ?", arrayOf<Any>(exactContent + "c", messageCount))
        val overByteLocal = File(tempDir, "over_by_one_byte.json")
        val overSafDocId = "over_by_one_saf"
        val overSafUri = ExportTestSafDocumentsProvider.putEmptyDocument(overSafDocId, "over_by_one.json")

        val overSafExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            clockMillis = { fixedMillis }
        )
        val overLocalRes = overSafExporter.exportToUri(context.contentResolver, Uri.fromFile(overByteLocal))
        assertTrue("Expected Failure at 25 MiB + 1 byte, got $overLocalRes", overLocalRes is StudyExportResult.Failure)
        assertEquals(StudyExportFailureReason.BACKUP_TOO_LARGE, (overLocalRes as StudyExportResult.Failure).reason)
        assertFalse(overByteLocal.exists())

        val overSafRes = overSafExporter.exportToUri(context.contentResolver, overSafUri)
        assertTrue("Expected SAF Failure at 25 MiB + 1 byte, got $overSafRes", overSafRes is StudyExportResult.Failure)
        val overSafFailure = overSafRes as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.BACKUP_TOO_LARGE, overSafFailure.reason)
        assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, overSafFailure.cleanupStatus)
        assertFalse(ExportTestSafDocumentsProvider.hasDocument(overSafDocId))
        assertEquals(0, ExportTestSafDocumentsProvider.writeOpenCalls.get())
        assertTrue(listStagingCacheFiles().isEmpty())

        // Also confirm postSerializeHook bytes count toward 25 MiB limit (reset to exact 25 MiB + 1 hook byte)
        writableDb.execSQL("UPDATE chat_messages SET content = ? WHERE id = ?", arrayOf<Any>(exactContent, messageCount))
        val hookOverflowFile = File(tempDir, "hook_overflow.json")
        val hookOverflowExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            clockMillis = { fixedMillis },
            postSerializeHook = { sink -> sink.writeUtf8(" ") }
        )
        val hookRes = hookOverflowExporter.exportToUri(context.contentResolver, Uri.fromFile(hookOverflowFile))
        assertTrue("Expected BACKUP_TOO_LARGE when postSerializeHook pushes past 25 MiB, got $hookRes", hookRes is StudyExportResult.Failure)
        assertEquals(StudyExportFailureReason.BACKUP_TOO_LARGE, (hookRes as StudyExportResult.Failure).reason)
        assertFalse(hookOverflowFile.exists())
        assertTrue(listStagingCacheFiles().isEmpty())

        // Verify multibyte UTF-8 characters are counted by UTF-8 bytes (1 char 'अ' = 3 UTF-8 bytes)
        writableDb.execSQL(
            "UPDATE chat_messages SET content = ? WHERE id = ?",
            arrayOf<Any>(exactContent.dropLast(2) + "अ", messageCount)
        )
        val utf8OverFile = File(tempDir, "utf8_over_limit.json")
        val utf8OverRes = baselineExporter.exportToUri(context.contentResolver, Uri.fromFile(utf8OverFile))
        assertTrue("Expected BACKUP_TOO_LARGE when 3-byte UTF-8 char crosses 25 MiB, got $utf8OverRes", utf8OverRes is StudyExportResult.Failure)
        assertEquals(StudyExportFailureReason.BACKUP_TOO_LARGE, (utf8OverRes as StudyExportResult.Failure).reason)
        assertFalse(utf8OverFile.exists())
        assertTrue(listStagingCacheFiles().isEmpty())
    }

    @Test
    fun exportPreservesDeterministicOrderByIdAscAcrossAllTables() = runBlocking {
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Ordering User", onboardingCompleted = true)
        )
        // Insert String & Long PKs deliberately out of ascending id order
        database.subjectDao().insertAll(
            listOf(
                SubjectEntity("subj_c", "Chemistry", "#10B981", "flask", 1, 0, 5),
                SubjectEntity("subj_a", "Physics", "#3B82F6", "atom", 1, 0, 3),
                SubjectEntity("subj_b", "Maths", "#F59E0B", "sigma", 1, 0, 4)
            )
        )
        database.chapterDao().insertAll(
            listOf(
                ChapterEntity("ch_3", "subj_c", "Ch 3", "12", "HIGH", "MASTERED", 5, ""),
                ChapterEntity("ch_1", "subj_a", "Ch 1", "11", "MEDIUM", "NOT_STARTED", 2, ""),
                ChapterEntity("ch_2", "subj_b", "Ch 2", "12", "LOW", "REVISION_PENDING", 4, "")
            )
        )
        database.backlogDao().insertAll(
            listOf(
                BacklogEntity("bl_z", "subj_c", "Ch 3", "Topic Z", "MODERATE", "EASY", 1f, 0f, "UNRESOLVED", null, "MANUAL_ENTRY", 300L),
                BacklogEntity("bl_a", "subj_a", "Ch 1", "Topic A", "CRITICAL", "HARD", 2f, 0f, "UNRESOLVED", null, "MISSED_DEADLINE", 100L),
                BacklogEntity("bl_m", "subj_b", "Ch 2", "Topic M", "HIGH", "MODERATE", 1.5f, 0f, "SCHEDULED", "2026-03-18", "UNATTENDED_COACHING", 200L)
            )
        )
        database.taskDao().insertTasks(
            listOf(
                TaskEntity(id = 30L, subjectId = "subj_c", title = "Task 30", scheduledDate = "2026-03-10"),
                TaskEntity(id = 10L, subjectId = "subj_a", title = "Task 10", scheduledDate = "2026-03-15"),
                TaskEntity(id = 20L, subjectId = "subj_b", title = "Task 20", scheduledDate = "2026-03-12")
            )
        )
        listOf(500L, 100L, 300L).forEach { logId ->
            database.studyLogDao().insertLog(
                StudyLogEntity(id = logId, taskId = null, subjectId = "subj_a", sessionMinutes = 20, sessionDate = "2026-03-14", timestamp = 1773500000000L + logId)
            )
        }
        listOf(90L, 10L, 40L).forEach { msgId ->
            database.chatDao().insertMessage(
                ChatMessageEntity(id = msgId, role = "user", content = "Message $msgId", timestamp = 1773500000000L + msgId)
            )
        }

        val outFile = File(tempDir, "ordered_export.json")
        val result = StudyDataExporter(database, tempDir).exportToUri(context.contentResolver, Uri.fromFile(outFile))
        assertTrue(result is StudyExportResult.Success)

        val dataJson = JSONObject(outFile.readText(Charsets.UTF_8)).getJSONObject("data")
        fun extractStringIds(arr: JSONArray): List<String> = (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
        fun extractLongIds(arr: JSONArray): List<Long> = (0 until arr.length()).map { arr.getJSONObject(it).getLong("id") }

        assertEquals(listOf("subj_a", "subj_b", "subj_c"), extractStringIds(dataJson.getJSONArray("subjects")))
        assertEquals(listOf("ch_1", "ch_2", "ch_3"), extractStringIds(dataJson.getJSONArray("chapters")))
        assertEquals(listOf("bl_a", "bl_m", "bl_z"), extractStringIds(dataJson.getJSONArray("backlogs")))
        assertEquals(listOf(10L, 20L, 30L), extractLongIds(dataJson.getJSONArray("tasks")))
        assertEquals(listOf(100L, 300L, 500L), extractLongIds(dataJson.getJSONArray("studyLogs")))
        assertEquals(listOf(10L, 40L, 90L), extractLongIds(dataJson.getJSONArray("chatMessages")))
    }

    @Test
    fun exportRecordDigestCatchesChangedMissingReorderedAndCorruptedStagedRecords() = runBlocking {
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Digest Owner", onboardingCompleted = true)
        )
        database.subjectDao().insertAll(listOf(SubjectEntity("physics", "Physics", "#3B82F6", "atom", 1, 0, 5)))
        database.taskDao().insertTasks(
            listOf(
                TaskEntity(id = 1L, subjectId = "physics", title = "Task Alpha", scheduledDate = "2026-03-14"),
                TaskEntity(id = 2L, subjectId = "physics", title = "Task Beta", scheduledDate = "2026-03-15")
            )
        )

        registerExportTestSafProvider()

        suspend fun assertRejectedTampering(
            docId: String,
            mutator: (JSONObject) -> String
        ) {
            val safUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "$docId.json")
            val exporter = StudyDataExporter(
                database = database,
                cacheDir = tempDir,
                appContext = context,
                postStageWriteHook = { stagedFile ->
                    val json = JSONObject(stagedFile.readText(Charsets.UTF_8))
                    stagedFile.writeText(mutator(json), Charsets.UTF_8)
                }
            )
            val result = exporter.exportToUri(context.contentResolver, safUri)
            assertTrue("Expected SERIALIZATION_OR_VALIDATION_ERROR for $docId, got $result", result is StudyExportResult.Failure)
            val failure = result as StudyExportResult.Failure
            assertEquals(StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR, failure.reason)
            assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, failure.cleanupStatus)
            assertFalse(ExportTestSafDocumentsProvider.hasDocument(docId))
            assertTrue(listStagingCacheFiles().isEmpty())
        }

        // 1. Changed field value (counts intact, valid JSON -> caught by SHA-256 record digest)
        assertRejectedTampering("tamper_changed") { root ->
            val tasks = root.getJSONObject("data").getJSONArray("tasks")
            tasks.getJSONObject(0).put("title", "Task Tampered")
            root.toString()
        }

        // 2. Reordered records within tasks array (counts & items valid -> caught by SHA-256 record digest)
        assertRejectedTampering("tamper_reordered") { root ->
            val tasks = root.getJSONObject("data").getJSONArray("tasks")
            val first = tasks.getJSONObject(0)
            val second = tasks.getJSONObject(1)
            val reordered = JSONArray().put(second).put(first)
            root.getJSONObject("data").put("tasks", reordered)
            root.toString()
        }

        // 3. Missing record in staged JSON array
        assertRejectedTampering("tamper_missing") { root ->
            val tasks = root.getJSONObject("data").getJSONArray("tasks")
            val single = JSONArray().put(tasks.getJSONObject(0))
            root.getJSONObject("data").put("tasks", single)
            root.toString()
        }

        // 4. Corrupted record (unknown extra field rejected by strict failOnUnknown adapter)
        assertRejectedTampering("tamper_corrupted_field") { root ->
            root.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("unexpectedField", true)
            root.toString()
        }
    }

    @Test
    fun exportBlocksConcurrentMutationAndImportDuringCursorSnapshotThenReleasesLockBeforeHookAndSaf() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        val initialGen = coordinator.dbGeneration.value

        val enteredTasksCursor = CompletableDeferred<Unit>()
        val allowCursorContinue = CompletableDeferred<Unit>()
        val postHookRanWithUnlockedMutex = AtomicBoolean(false)

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            cursorRowHook = { tableName, rowIndex ->
                if (tableName == "tasks" && rowIndex == 0) {
                    enteredTasksCursor.complete(Unit)
                    runBlocking { allowCursorContinue.await() }
                }
            },
            postSerializeHook = { _ ->
                val importAcquire = runBlocking(Dispatchers.IO) {
                    withTimeout(2_000) {
                        coordinator.beginImport()
                    }
                }
                if (importAcquire is ImportBeginResult.Acquired) {
                    postHookRanWithUnlockedMutex.set(true)
                    runBlocking(Dispatchers.IO) {
                        coordinator.endImportAfterFailureOrCancellation(importAcquire.session)
                    }
                }
            }
        )

        val outFile = File(tempDir, "concurrent_snapshot_export.json")
        val initialTaskCount = database.taskDao().getAllTasksSync().size

        val exportJob = async(Dispatchers.IO) {
            exporter.exportToUri(context.contentResolver, Uri.fromFile(outFile))
        }
        enteredTasksCursor.await()

        // Launch concurrent mutation while cursor snapshot transaction holds coordinator lock
        val mutationCompletedWhileLocked = AtomicBoolean(false)
        val mutationJob = async(Dispatchers.IO) {
            val res = repository.addTask(
                TaskEntity(subjectId = "physics", title = "Concurrent Task", scheduledDate = "2026-03-14"),
                expectedGeneration = initialGen
            )
            mutationCompletedWhileLocked.set(res is MutationResult.Success)
            res
        }

        // Mutation cannot complete while cursor snapshot lock is held; release cursor streaming now
        assertFalse("Mutation must block while snapshot read lock is held", mutationCompletedWhileLocked.get())
        allowCursorContinue.complete(Unit)

        val exportResult = exportJob.await()
        val mutationResult = mutationJob.await()

        assertTrue("Expected export Success, got $exportResult", exportResult is StudyExportResult.Success)
        assertTrue("Expected concurrent mutation Success after lock release, got $mutationResult", mutationResult is MutationResult.Success)
        assertTrue("beginImport() must be able to acquire lock inside postSerializeHook once snapshot lock releases", postHookRanWithUnlockedMutex.get())
        val success = exportResult as StudyExportResult.Success
        assertEquals("Exported snapshot must reflect pre-mutation task count", initialTaskCount, success.recordCounts.tasks)
        assertEquals(initialTaskCount + 1, database.taskDao().getAllTasksSync().size)
        assertTrue(listStagingCacheFiles().isEmpty())
    }

    @Test
    fun exportCancellationDuringCursorIterationClosesCursorsReleasesMutexAndCleansArtifacts() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerExportTestSafProvider()
        val docId = "cancel_during_cursor_doc"
        val docUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "cancel_cursor.json")

        val enteredCursor = CountDownLatch(1)
        val releaseCursorWait = CountDownLatch(1)

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            cursorRowHook = { tableName, rowIndex ->
                if (tableName == "tasks" && rowIndex == 0) {
                    enteredCursor.countDown()
                    releaseCursorWait.await(5, TimeUnit.SECONDS)
                }
            }
        )

        val job = async(Dispatchers.IO) {
            exporter.exportToUri(context.contentResolver, docUri)
        }
        assertTrue(enteredCursor.await(5, TimeUnit.SECONDS))
        job.cancel()
        releaseCursorWait.countDown()

        try {
            job.await()
            fail("Expected CancellationException during cursor iteration")
        } catch (_: CancellationException) {
            // Expected
        }

        // Mutex & transaction must be released so subsequent mutations succeed immediately
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        val mutationAfterCancel = withTimeout(2_000) {
            repository.addTask(
                TaskEntity(subjectId = "physics", title = "Post-Cancel Task", scheduledDate = "2026-03-14"),
                expectedGeneration = coordinator.dbGeneration.value
            )
        }
        assertTrue("Coordinator mutex must be unlocked after cursor cancellation", mutationAfterCancel is MutationResult.Success)
        assertTrue("Staging cache files must be deleted after cursor cancellation", listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })
        assertFalse("SAF placeholder must be deleted after cursor cancellation", ExportTestSafDocumentsProvider.hasDocument(docId))
        assertEquals(1, ExportTestSafDocumentsProvider.deleteCalls.get())
        assertEquals(0, ExportTestSafDocumentsProvider.writeOpenCalls.get())
    }

    @Test
    fun exportRepeatedCallsToUriAndStreamLeaveZeroArtifactsAndTrackGenerations() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        val exporter = StudyDataExporter(database = database, cacheDir = tempDir, appContext = context)

        // 1. Export via exportToStream (streaming path!)
        val streamBuffer = java.io.ByteArrayOutputStream()
        val streamRes = exporter.exportToStream { streamBuffer }
        assertTrue("Expected stream export success, got $streamRes", streamRes is StudyExportResult.Success)
        assertTrue(streamBuffer.size() > 0)
        assertTrue(listStagingCacheFiles().isEmpty())

        // 2. Repeated exportToUri calls across evolving mutations
        repeat(3) { idx ->
            val gen = coordinator.dbGeneration.value
            val addOutcome = repository.addTask(
                TaskEntity(subjectId = "physics", title = "Repeated Task #$idx", scheduledDate = "2026-03-14"),
                expectedGeneration = gen
            )
            assertTrue(addOutcome is MutationResult.Success)

            val file = File(tempDir, "repeated_export_$idx.json")
            val res = exporter.exportToUri(context.contentResolver, Uri.fromFile(file))
            assertTrue("Expected repeated export #$idx success, got $res", res is StudyExportResult.Success)
            assertEquals(file.length(), (res as StudyExportResult.Success).byteCount)
            assertTrue(listStagingCacheFiles().isEmpty())
            assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })
        }
    }

    @Test
    fun exportSafPartialWriteFailureCleansUpPlaceholderAndPreservesDb() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerExportTestSafProvider()
        val docId = "saf_partial_cleanup_doc"
        val docUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "saf_partial.json", supportsDelete = true)

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            outputStreamWrapper = { delegate ->
                object : OutputStream() {
                    private var written = 0
                    override fun write(b: Int) {
                        if (written >= 32) throw IOException("Simulated SAF I/O failure")
                        delegate.write(b)
                        written++
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        val chunk = minOf(len, (32 - written).coerceAtLeast(0))
                        if (chunk > 0) {
                            delegate.write(b, off, chunk)
                            written += chunk
                        }
                        if (chunk < len) throw IOException("Simulated SAF I/O failure")
                    }

                    override fun flush() = delegate.flush()
                    override fun close() = delegate.close()
                }
            }
        )

        val result = exporter.exportToUri(context.contentResolver, docUri)
        assertTrue(result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.STORAGE_WRITE_ERROR, failure.reason)
        assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, failure.cleanupStatus)
        assertFalse(ExportTestSafDocumentsProvider.hasDocument(docId))
        assertTrue(listStagingCacheFiles().isEmpty())
    }

    @Test
    fun exportBuildExportDocumentCompatibilityApiEnforcesRecordLimit() = runBlocking {
        seedBulkTasksSnapshot(totalRecords = StudyDataImporter.MAX_TOTAL_RECORDS + 1)
        val exporter = StudyDataExporter(database = database, cacheDir = tempDir)

        try {
            exporter.buildExportDocument()
            fail("Expected TOO_MANY_RECORDS rejection from buildExportDocument() at 20,001 records")
        } catch (t: Throwable) {
            assertTrue(
                "Expected record limit message, got ${t.message}",
                t.message?.contains("20000") == true || t.message?.contains("20001") == true
            )
        }
    }

    @Test
    fun exportMultiTableCountsAboveTenThousandAndExactTwentyThousandAvoidDoubleCounting() = runBlocking {
        // Phase 2D.1 regression: previously streamedTotal was incremented inside onRowEmitted AND
        // reassigned via inline `+= streamTableCursor(...)`. Spanning multiple tables across
        // > 10,000 and exact 20,000 records verifies there is zero double counting.
        seedMultiTableRecords(taskCount = 6_000, studyLogCount = 4_500, chatCount = 2_000) // total = 12,502

        val exporter = StudyDataExporter(database = database, cacheDir = tempDir, appContext = context)
        val over10kFile = File(tempDir, "multi_table_12502.json")
        val over10kResult = exporter.exportToUri(context.contentResolver, Uri.fromFile(over10kFile))

        assertTrue("Expected Success for 12,502 multi-table records, got $over10kResult", over10kResult is StudyExportResult.Success)
        val over10kSuccess = over10kResult as StudyExportResult.Success
        assertEquals(12_502, over10kSuccess.recordCounts.totalRecords)
        assertEquals(6_000, over10kSuccess.recordCounts.tasks)
        assertEquals(4_500, over10kSuccess.recordCounts.studyLogs)
        assertEquals(2_000, over10kSuccess.recordCounts.chatMessages)

        val over10kData = JSONObject(over10kFile.readText(Charsets.UTF_8)).getJSONObject("data")
        assertEquals(6_000, over10kData.getJSONArray("tasks").length())
        assertEquals(4_500, over10kData.getJSONArray("studyLogs").length())
        assertEquals(2_000, over10kData.getJSONArray("chatMessages").length())
        assertEquals(1L, over10kData.getJSONArray("tasks").getJSONObject(0).getLong("id"))
        assertEquals(6_000L, over10kData.getJSONArray("tasks").getJSONObject(5_999).getLong("id"))
        assertTrue(listStagingCacheFiles().isEmpty())

        // Append additional tasks & logs so combined multi-table total hits exact 20,000
        val writableDb = database.openHelper.writableDatabase
        writableDb.beginTransaction()
        try {
            val taskStmt = writableDb.compileStatement(
                """
                INSERT INTO tasks (
                    id, subjectId, chapterId, title, description, taskType, priority,
                    status, scheduledDate, scheduledStartTime, estimatedMinutes,
                    actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
                ) VALUES (?, 'physics', NULL, ?, '', 'THEORY', 'MEDIUM', 'PENDING', '2026-03-14', NULL, 30, 0, 0, NULL, ?, NULL)
                """.trimIndent()
            )
            for (i in 6_001..10_000) {
                taskStmt.bindLong(1, i.toLong())
                taskStmt.bindString(2, "MT$i")
                taskStmt.bindLong(3, 1773500000000L + i)
                taskStmt.executeInsert()
                taskStmt.clearBindings()
            }
            val logStmt = writableDb.compileStatement(
                "INSERT INTO study_logs (id, taskId, subjectId, sessionMinutes, sessionDate, timestamp) VALUES (?, NULL, 'physics', 20, '2026-03-14', ?)"
            )
            for (i in 4_501..7_998) {
                logStmt.bindLong(1, i.toLong())
                logStmt.bindLong(2, 1773600000000L + i)
                logStmt.executeInsert()
                logStmt.clearBindings()
            }
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }

        val exact20kFile = File(tempDir, "multi_table_exact_20000.json")
        val exact20kResult = exporter.exportToUri(context.contentResolver, Uri.fromFile(exact20kFile))

        assertTrue("Expected Success for exact 20,000 multi-table records, got $exact20kResult", exact20kResult is StudyExportResult.Success)
        val exact20kSuccess = exact20kResult as StudyExportResult.Success
        assertEquals(StudyDataImporter.MAX_TOTAL_RECORDS, exact20kSuccess.recordCounts.totalRecords)
        assertEquals(10_000, exact20kSuccess.recordCounts.tasks)
        assertEquals(7_998, exact20kSuccess.recordCounts.studyLogs)
        assertEquals(2_000, exact20kSuccess.recordCounts.chatMessages)
        assertTrue(listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })
    }

    @Test
    fun exportCancellationDuringStagedJsonValidationClosesReaderCleansArtifactsAndPreservesDestinations() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerExportTestSafProvider()

        // 1. SAF destination cancelled mid-validation
        val docId = "cancel_during_validation_saf"
        val docUri = ExportTestSafDocumentsProvider.putEmptyDocument(docId, "cancel_validation.json")
        val safReaderClosed = AtomicBoolean(false)
        val enteredValidation = CountDownLatch(1)
        val releaseValidation = CountDownLatch(1)

        val safExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            validationRecordHook = { tableName, rowIndex ->
                if (tableName == "tasks" && rowIndex == 0) {
                    enteredValidation.countDown()
                    releaseValidation.await(5, TimeUnit.SECONDS)
                }
            },
            validationSourceWrapper = { delegate ->
                object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long = delegate.read(sink, byteCount)
                    override fun timeout(): Timeout = delegate.timeout()
                    override fun close() {
                        safReaderClosed.set(true)
                        delegate.close()
                    }
                }
            }
        )

        val completedResult = AtomicReference<StudyExportResult?>(null)
        val safJob = async(Dispatchers.IO) {
            val res = safExporter.exportToUri(context.contentResolver, docUri)
            completedResult.set(res)
            res
        }
        assertTrue(enteredValidation.await(5, TimeUnit.SECONDS))
        safJob.cancel()
        releaseValidation.countDown()

        try {
            safJob.await()
            fail("Expected CancellationException during staged JSON validation")
        } catch (_: CancellationException) {
            // Expected
        }

        assertNull("Cancelled validation export must not return a result", completedResult.get())
        assertTrue("Staged JSON reader/source must be closed on cancellation", safReaderClosed.get())
        assertTrue("Staging files must be deleted after validation cancellation", listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })
        assertFalse("SAF placeholder must be deleted on validation cancellation", ExportTestSafDocumentsProvider.hasDocument(docId))
        assertEquals(1, ExportTestSafDocumentsProvider.deleteCalls.get())
        assertEquals(0, ExportTestSafDocumentsProvider.writeOpenCalls.get())

        // 2. Local file:// destination cancelled mid-validation (destination file never created)
        val localDest = File(tempDir, "cancel_validation_local.json")
        val localReaderClosed = AtomicBoolean(false)
        val enteredLocalValidation = CountDownLatch(1)
        val releaseLocalValidation = CountDownLatch(1)
        val localExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            validationRecordHook = { tableName, rowIndex ->
                if (tableName == "tasks" && rowIndex == 0) {
                    enteredLocalValidation.countDown()
                    releaseLocalValidation.await(5, TimeUnit.SECONDS)
                }
            },
            validationSourceWrapper = { delegate ->
                object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long = delegate.read(sink, byteCount)
                    override fun timeout(): Timeout = delegate.timeout()
                    override fun close() {
                        localReaderClosed.set(true)
                        delegate.close()
                    }
                }
            }
        )

        val localJob = async(Dispatchers.IO) {
            localExporter.exportToUri(context.contentResolver, Uri.fromFile(localDest))
        }
        assertTrue(enteredLocalValidation.await(5, TimeUnit.SECONDS))
        localJob.cancel()
        releaseLocalValidation.countDown()

        try {
            localJob.await()
            fail("Expected CancellationException during local validation")
        } catch (_: CancellationException) {
            // Expected
        }

        assertTrue(localReaderClosed.get())
        assertFalse("Local destination file must not be created if validation is cancelled", localDest.exists())
        assertTrue(listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })

        // Verify coordinator lock/transaction remain usable
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        val postCancelMutation = withTimeout(2_000) {
            repository.addTask(
                TaskEntity(subjectId = "physics", title = "Post Validation Cancel", scheduledDate = "2026-03-14"),
                expectedGeneration = coordinator.dbGeneration.value
            )
        }
        assertTrue(postCancelMutation is MutationResult.Success)
    }

    @Test
    fun exportToStreamCancellationDuringCopyAndStagingClosesStreamCleansArtifactsAndPropagates() = runBlocking {
        // Seed multi-chunk dataset (> 8 KiB) so copy loop iterates across multiple chunks
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Stream Cancel User", onboardingCompleted = true)
        )
        database.subjectDao().insertAll(listOf(SubjectEntity("physics", "Physics", "#3B82F6", "atom", 10, 2, 5)))
        val manyTasks = (1..250).map { i ->
            TaskEntity(
                id = i.toLong(),
                subjectId = "physics",
                title = "Stream cancel task #$i",
                description = "Stream copy chunk padding payload #${i}_".repeat(4),
                scheduledDate = "2026-03-14"
            )
        }
        database.taskDao().insertTasks(manyTasks)

        // 1. Cancellation mid-copy inside exportToStream()
        val firstChunkWritten = CountDownLatch(1)
        val releaseNextChunk = CountDownLatch(1)
        val streamClosed = AtomicBoolean(false)
        val partialOutput = java.io.ByteArrayOutputStream()
        val writeCount = AtomicInteger(0)
        val completedCopyResult = AtomicReference<StudyExportResult?>(null)

        val streamExporter = StudyDataExporter(database = database, cacheDir = tempDir, appContext = context)
        val copyJob = async(Dispatchers.IO) {
            val res = streamExporter.exportToStream {
                object : OutputStream() {
                    override fun write(b: Int) {
                        partialOutput.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        partialOutput.write(b, off, len)
                        if (writeCount.incrementAndGet() == 1) {
                            firstChunkWritten.countDown()
                            releaseNextChunk.await(5, TimeUnit.SECONDS)
                        }
                    }

                    override fun flush() = partialOutput.flush()

                    override fun close() {
                        streamClosed.set(true)
                        partialOutput.close()
                    }
                }
            }
            completedCopyResult.set(res)
            res
        }

        assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))
        copyJob.cancel()
        releaseNextChunk.countDown()

        try {
            copyJob.await()
            fail("Expected CancellationException during exportToStream copy")
        } catch (_: CancellationException) {
            // Expected
        }

        assertNull("Cancelled exportToStream must not report a result", completedCopyResult.get())
        assertTrue("OutputStream must be closed when exportToStream is cancelled", streamClosed.get())
        assertEquals("Only partial first chunk must have been written", 1, writeCount.get())
        assertTrue("Staging files must be deleted after exportToStream cancellation", listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })

        // 2. Cancellation during staging/cursor phase of exportToStream() before opening destination stream
        val enteredCursor = CountDownLatch(1)
        val releaseCursor = CountDownLatch(1)
        val providerCalled = AtomicBoolean(false)
        val cursorExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            cursorRowHook = { tableName, rowIndex ->
                if (tableName == "tasks" && rowIndex == 0) {
                    enteredCursor.countDown()
                    releaseCursor.await(5, TimeUnit.SECONDS)
                }
            }
        )

        val stageJob = async(Dispatchers.IO) {
            cursorExporter.exportToStream {
                providerCalled.set(true)
                java.io.ByteArrayOutputStream()
            }
        }
        assertTrue(enteredCursor.await(5, TimeUnit.SECONDS))
        stageJob.cancel()
        releaseCursor.countDown()

        try {
            stageJob.await()
            fail("Expected CancellationException during exportToStream cursor staging")
        } catch (_: CancellationException) {
            // Expected
        }

        assertFalse("Destination stream provider must not be called if cancelled during staging", providerCalled.get())
        assertTrue(listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })
    }

    @Test
    fun exportBuildExportDocumentCompatibilityApiReturnsDocumentForSmallDbAndRejectsOver25MiB() = runBlocking {
        // 1. Valid small DB compatibility return
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val fixedMillis = 1773500000000L
        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            clockMillis = { fixedMillis }
        )

        val initialTempFiles = tempDir.listFiles()?.toList().orEmpty()
        val smallDoc = exporter.buildExportDocument()
        assertEquals(StudyDataExportDocument.CURRENT_FORMAT_VERSION, smallDoc.formatVersion)
        assertEquals(StudyDataExportDocument.FORMAT_ID, smallDoc.formatId)
        assertEquals(fixedMillis, smallDoc.exportedAtEpochMillis)
        assertEquals(2, smallDoc.roomSchemaVersion)
        assertTrue(smallDoc.recordCounts.totalRecords > 0)
        assertEquals(smallDoc.data.tasks.size, smallDoc.recordCounts.tasks)
        assertEquals(
            "buildExportDocument() must not leave staging or destination files",
            initialTempFiles,
            tempDir.listFiles()?.toList().orEmpty()
        )
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })

        // 2. Exceed 25 MiB serialized output while remaining well under 20,000 records
        val chunkPayload = "z".repeat(29_250)
        val writableDb = database.openHelper.writableDatabase
        writableDb.beginTransaction()
        try {
            val stmt = writableDb.compileStatement(
                "INSERT INTO chat_messages (id, role, content, timestamp) VALUES (?, ?, ?, ?)"
            )
            for (i in 1..910) {
                stmt.bindLong(1, 10_000L + i)
                stmt.bindString(2, "user")
                stmt.bindString(3, chunkPayload)
                stmt.bindLong(4, fixedMillis + i)
                stmt.executeInsert()
                stmt.clearBindings()
            }
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }

        try {
            exporter.buildExportDocument()
            fail("Expected BACKUP_TOO_LARGE rejection from buildExportDocument() when serialized output exceeds 25 MiB")
        } catch (t: Throwable) {
            assertTrue(
                "Expected 25 MiB byte limit failure message, got ${t.message}",
                t.message?.contains("25 MiB") == true ||
                    t.message?.contains(StudyDataImporter.MAX_BACKUP_BYTES.toString()) == true
            )
        }

        assertEquals(
            "buildExportDocument() byte-limit rejection must not create staging or destination files",
            initialTempFiles,
            tempDir.listFiles()?.toList().orEmpty()
        )
        assertTrue(listStagingCacheFiles().isEmpty())
        assertTrue(BackupCacheTempRegistry.snapshotForTests().none { it.startsWith(tempDir.canonicalPath) })
    }

    private fun seedMultiTableRecords(taskCount: Int, studyLogCount: Int, chatCount: Int) {
        runBlocking {
            database.userProfileDao().insertOrUpdate(
                UserProfileEntity(id = 1L, displayName = "Multi Table User", onboardingCompleted = true)
            )
            database.subjectDao().insertAll(
                listOf(SubjectEntity("physics", "Physics", "#3B82F6", "atom", 0, 0, 5))
            )
        }
        val db = database.openHelper.writableDatabase
        db.beginTransaction()
        try {
            val taskStmt = db.compileStatement(
                """
                INSERT INTO tasks (
                    id, subjectId, chapterId, title, description, taskType, priority,
                    status, scheduledDate, scheduledStartTime, estimatedMinutes,
                    actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
                ) VALUES (?, 'physics', NULL, ?, '', 'THEORY', 'MEDIUM', 'PENDING', '2026-03-14', NULL, 30, 0, 0, NULL, ?, NULL)
                """.trimIndent()
            )
            for (i in 1..taskCount) {
                taskStmt.bindLong(1, i.toLong())
                taskStmt.bindString(2, "MT$i")
                taskStmt.bindLong(3, 1773500000000L + i)
                taskStmt.executeInsert()
                taskStmt.clearBindings()
            }
            val logStmt = db.compileStatement(
                "INSERT INTO study_logs (id, taskId, subjectId, sessionMinutes, sessionDate, timestamp) VALUES (?, NULL, 'physics', 20, '2026-03-14', ?)"
            )
            for (i in 1..studyLogCount) {
                logStmt.bindLong(1, i.toLong())
                logStmt.bindLong(2, 1773600000000L + i)
                logStmt.executeInsert()
                logStmt.clearBindings()
            }
            val chatStmt = db.compileStatement(
                "INSERT INTO chat_messages (id, role, content, timestamp) VALUES (?, 'user', ?, ?)"
            )
            for (i in 1..chatCount) {
                chatStmt.bindLong(1, i.toLong())
                chatStmt.bindString(2, "MC$i")
                chatStmt.bindLong(3, 1773700000000L + i)
                chatStmt.executeInsert()
                chatStmt.clearBindings()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun seedBulkTasksSnapshot(totalRecords: Int) {
        val taskCount = totalRecords - 2
        require(taskCount >= 0)
        database.userProfileDao().let {
            runBlocking {
                it.insertOrUpdate(
                    UserProfileEntity(id = 1L, displayName = "Bulk Limit User", onboardingCompleted = true)
                )
            }
        }
        runBlocking {
            database.subjectDao().insertAll(
                listOf(SubjectEntity("physics", "Physics", "#3B82F6", "atom", 0, 0, 5))
            )
        }
        val db = database.openHelper.writableDatabase
        db.beginTransaction()
        try {
            val stmt = db.compileStatement(
                """
                INSERT INTO tasks (
                    id, subjectId, chapterId, title, description, taskType, priority,
                    status, scheduledDate, scheduledStartTime, estimatedMinutes,
                    actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
                ) VALUES (?, 'physics', NULL, ?, '', 'THEORY', 'MEDIUM', 'PENDING', '2026-03-14', NULL, 30, 0, 0, NULL, ?, NULL)
                """.trimIndent()
            )
            for (i in 1..taskCount) {
                stmt.bindLong(1, i.toLong())
                stmt.bindString(2, "T$i")
                stmt.bindLong(3, 1773500000000L + i)
                stmt.executeInsert()
                stmt.clearBindings()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun listStagingCacheFiles(): List<File> =
        tempDir.listFiles { _, name ->
            name.startsWith("smartstudy_export_") && name.endsWith(".json")
        }?.toList().orEmpty()

    private fun registerExportTestSafProvider(
        authority: String = EXPORT_TEST_SAF_AUTHORITY
    ): ExportTestSafDocumentsProvider {
        val providerInfo = ProviderInfo().apply {
            this.authority = authority
            this.packageName = context.packageName
            this.name = ExportTestSafDocumentsProvider::class.java.name
            this.exported = true
            this.grantUriPermissions = true
            this.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            this.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        val controller = Robolectric.buildContentProvider(ExportTestSafDocumentsProvider::class.java)
            .create(providerInfo)
        val provider = controller.get()

        val resolveInfo = ResolveInfo().apply {
            this.providerInfo = providerInfo
        }
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            resolveInfo
        )
        return provider
    }

    private fun UserProfileEntity.toTestDto() = ExportUserProfile(
        id = id,
        displayName = displayName,
        grade = grade,
        stream = stream,
        targetExams = targetExams,
        targetYear = targetYear,
        schoolOrCoaching = schoolOrCoaching,
        dailyTargetHours = dailyTargetHours,
        productiveTimeSlots = productiveTimeSlots,
        breakPreferenceMinutes = breakPreferenceMinutes,
        streakCurrent = streakCurrent,
        streakLongest = streakLongest,
        lastActiveDate = lastActiveDate,
        onboardingCompleted = onboardingCompleted
    )

    private fun SubjectEntity.toTestDto() = ExportSubject(
        id = id,
        name = name,
        colorHex = colorHex,
        iconName = iconName,
        totalChapters = totalChapters,
        completedChapters = completedChapters,
        priorityScore = priorityScore
    )

    private fun ChapterEntity.toTestDto() = ExportChapter(
        id = id,
        subjectId = subjectId,
        name = name,
        classLevel = classLevel,
        weightageInTargetExam = weightageInTargetExam,
        status = status,
        confidenceLevel = confidenceLevel,
        keyFormulaSummary = keyFormulaSummary
    )

    private fun TaskEntity.toTestDto() = ExportTask(
        id = id,
        subjectId = subjectId,
        chapterId = chapterId,
        title = title,
        description = description,
        taskType = taskType,
        priority = priority,
        status = status,
        scheduledDate = scheduledDate,
        scheduledStartTime = scheduledStartTime,
        estimatedMinutes = estimatedMinutes,
        actualMinutesSpent = actualMinutesSpent,
        isBacklog = isBacklog,
        backlogReferenceId = backlogReferenceId,
        createdAt = createdAt,
        completedAt = completedAt
    )

    private fun BacklogEntity.toTestDto() = ExportBacklog(
        id = id,
        subjectId = subjectId,
        chapterName = chapterName,
        topicTitle = topicTitle,
        urgency = urgency,
        difficulty = difficulty,
        estimatedHoursToClear = estimatedHoursToClear,
        recoveredHours = recoveredHours,
        status = status,
        scheduledRecoveryDate = scheduledRecoveryDate,
        createdReason = createdReason,
        createdAt = createdAt
    )

    private fun StudyLogEntity.toTestDto() = ExportStudyLog(
        id = id,
        taskId = taskId,
        subjectId = subjectId,
        sessionMinutes = sessionMinutes,
        sessionDate = sessionDate,
        timestamp = timestamp
    )

    private fun ChatMessageEntity.toTestDto() = ExportChatMessage(
        id = id,
        role = role,
        content = content,
        timestamp = timestamp
    )

    companion object {
        const val EXPORT_TEST_SAF_AUTHORITY = "com.example.test.export.coordinator.documents"
    }

    class ExportTestSafDocumentsProvider : DocumentsProvider() {

        data class DocEntry(
            val docId: String,
            val displayName: String,
            val file: File,
            val supportsDelete: Boolean = true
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
                writeOpenCalls.incrementAndGet()
                return ParcelFileDescriptor.open(
                    entry.file,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun deleteDocument(documentId: String) {
            deleteCalls.incrementAndGet()
            deleteCallsByDocId.computeIfAbsent(documentId) { AtomicInteger(0) }.incrementAndGet()
            val entry = entries.remove(documentId) ?: throw FileNotFoundException("Missing doc $documentId")
            entry.file.delete()
        }

        companion object {
            private val entries = ConcurrentHashMap<String, DocEntry>()
            private val deleteCallsByDocId = ConcurrentHashMap<String, AtomicInteger>()
            val deleteCalls = AtomicInteger(0)
            val writeOpenCalls = AtomicInteger(0)
            private val rootDir: File by lazy {
                File(
                    ApplicationProvider.getApplicationContext<Context>().cacheDir,
                    "export_coordinator_saf_files"
                ).apply { mkdirs() }
            }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
                deleteCallsByDocId.clear()
                deleteCalls.set(0)
                writeOpenCalls.set(0)
            }

            fun putEmptyDocument(docId: String, displayName: String, supportsDelete: Boolean = true): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(0))
                }
                entries[docId] = DocEntry(docId, displayName, file, supportsDelete)
                return DocumentsContract.buildDocumentUri(EXPORT_TEST_SAF_AUTHORITY, docId)
            }

            fun putPopulatedDocument(docId: String, displayName: String, content: ByteArray): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = DocEntry(docId, displayName, file, supportsDelete = true)
                return DocumentsContract.buildDocumentUri(EXPORT_TEST_SAF_AUTHORITY, docId)
            }

            fun hasDocument(docId: String): Boolean = entries.containsKey(docId)

            fun deleteCallsFor(docId: String): Int = deleteCallsByDocId[docId]?.get() ?: 0

            fun getBackingFile(docId: String): File? = entries[docId]?.file
        }
    }
}

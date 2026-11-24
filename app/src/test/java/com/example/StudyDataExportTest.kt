package com.example

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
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
import com.example.data.db.MutationResult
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
import com.example.data.export.StudyExportFailureReason
import com.example.data.export.StudyExportResult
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.BufferedSink
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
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
}

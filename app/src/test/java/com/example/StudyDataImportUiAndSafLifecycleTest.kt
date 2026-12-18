package com.example

import android.app.Activity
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
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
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
import com.example.data.export.StudyDataExportDocument
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportSessionPreview
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.ui.components.ImportErrorFormatter
import com.example.ui.components.ImportPreviewDialog
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.StudyImportUiState
import com.example.viewmodel.StudyViewModel
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class StudyDataImportUiAndSafLifecycleTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var importsDir: File
    private val moshi = Moshi.Builder().build()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME)
        importsDir.deleteRecursively()
        UiTestSafDocumentsProvider.reset()
        registerSafProvider()
    }

    @After
    fun tearDown() {
        importsDir.deleteRecursively()
        UiTestSafDocumentsProvider.reset()
    }

    private fun registerSafProvider() {
        val providerInfo = ProviderInfo().apply {
            authority = TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = UiTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(UiTestSafDocumentsProvider::class.java).create(providerInfo)
        val resolveInfo = ResolveInfo().apply { this.providerInfo = providerInfo }
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            resolveInfo
        )
    }

    private fun buildValidBackupJson(
        profileName: String = "Kabir Sharma",
        exportedAt: String = "2026-11-30T11:15:00Z",
        taskTitle: String = "Rotational Mechanics PYQs"
    ): String {
        val today = LocalDate.now().toString()
        val doc = StudyDataExportDocument(
            formatVersion = 1,
            formatId = StudyDataExportDocument.FORMAT_ID,
            exportedAt = exportedAt,
            exportedAtEpochMillis = 1_796_037_300_000L,
            roomSchemaVersion = 2,
            recordCounts = ExportRecordCounts(
                userProfiles = 1,
                subjects = 1,
                chapters = 1,
                tasks = 1,
                backlogs = 1,
                studyLogs = 1,
                chatMessages = 1
            ),
            data = ExportTablesData(
                userProfiles = listOf(
                    ExportUserProfile(
                        id = 1L,
                        displayName = profileName,
                        grade = "12",
                        stream = "PCM",
                        targetExams = "JEE_MAIN,JEE_ADVANCED",
                        targetYear = 2027,
                        schoolOrCoaching = "Resonance",
                        dailyTargetHours = 8.5f,
                        productiveTimeSlots = "MORNING",
                        breakPreferenceMinutes = 15,
                        streakCurrent = 9,
                        streakLongest = 14,
                        lastActiveDate = "2026-11-30",
                        onboardingCompleted = true
                    )
                ),
                subjects = listOf(
                    ExportSubject("physics", "Physics", "#3B82F6", "bolt", 1, 0, 5)
                ),
                chapters = listOf(
                    ExportChapter("phy_rot", "physics", "Rotational Motion", "11", "HIGH", "THEORY_IN_PROGRESS", 4, "tau = I alpha")
                ),
                tasks = listOf(
                    ExportTask(
                        id = 42L,
                        subjectId = "physics",
                        chapterId = "phy_rot",
                        title = taskTitle,
                        description = "Solve 30 problems",
                        taskType = "PROBLEM_SOLVING",
                        priority = "CRITICAL",
                        status = "PENDING",
                        scheduledDate = today,
                        scheduledStartTime = "16:00",
                        estimatedMinutes = 90,
                        actualMinutesSpent = 0,
                        isBacklog = false,
                        backlogReferenceId = null,
                        createdAt = 60_000L,
                        completedAt = null
                    )
                ),
                backlogs = listOf(
                    ExportBacklog("bl_42", "physics", "Fluids", "Bernoulli Theorem", "HIGH", "HARD", 2.5f, 0f, "UNRESOLVED", null, "MISSED_DEADLINE", 61_000L)
                ),
                studyLogs = listOf(
                    ExportStudyLog(77L, 42L, "physics", 40, today, 62_000L)
                ),
                chatMessages = listOf(
                    ExportChatMessage(88L, "user", "Explain parallel axis theorem", 63_000L)
                )
            )
        )
        return moshi.adapter(StudyDataExportDocument::class.java).serializeNulls().toJson(doc)
    }

    @Test
    fun importPreviewDialog_displaysMetadataProfileCountsDestructiveWarningAndActions() {
        var confirmed = 0
        var cancelled = 0
        val dummyStage = File(context.cacheDir, "dummy_stage.json")
        val preview = StudyImportSessionPreview(
            preview = StagedBackupPreview(
                stagedFile = dummyStage,
                sourceFileName = "smartstudy_nov30.json",
                byteCount = 43_520L,
                sha256Hex = "a".repeat(64),
                formatVersion = 1,
                formatId = StudyDataExportDocument.FORMAT_ID,
                exportedAt = "2026-11-30T11:15:00Z",
                exportedAtEpochMillis = 1_796_037_300_000L,
                roomSchemaVersion = 2,
                recordCounts = ExportRecordCounts(1, 3, 12, 8, 2, 15, 6),
                profileSummary = ImportProfileSummary(
                    displayName = "Kabir Sharma",
                    grade = "12",
                    stream = "PCM",
                    targetYear = 2027,
                    onboardingCompleted = true
                )
            ),
            baselineGeneration = 0L
        )

        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity { activity ->
            activity.setContentView(
                ComposeView(activity).apply {
                    setContent {
                        MyApplicationTheme {
                            ImportPreviewDialog(
                                sessionPreview = preview,
                                isPomodoroActive = true,
                                onConfirm = { confirmed++ },
                                onCancel = { cancelled++ }
                            )
                        }
                    }
                }
            )
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("import_preview_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("import_preview_destructive_warning").assertIsDisplayed()
        composeRule.onNodeWithTag("import_preview_filename").assertTextContains("smartstudy_nov30.json")

        // Verify independent headings are NOT swallowed by container mergeDescendants
        composeRule.onNodeWithTag("import_preview_title").assert(isHeading())
        composeRule.onNodeWithText("Backup File Details").assert(isHeading())
        composeRule.onNodeWithText("Profile in Backup").performScrollTo().assert(isHeading())
        composeRule.onNodeWithText("Kabir Sharma").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Records to Restore").performScrollTo().assert(isHeading())
        composeRule.onNodeWithTag("import_preview_total_records")
            .performScrollTo()
            .assertTextContains("47 total")

        // Verify each record count chip is independently discoverable with merged label + value
        composeRule.onNodeWithTag("import_preview_count_profiles").performScrollTo()
            .assertTextContains("Profiles", substring = true)
            .assertTextContains("1", substring = true)
        composeRule.onNodeWithTag("import_preview_count_subjects").performScrollTo()
            .assertTextContains("Subjects", substring = true)
            .assertTextContains("3", substring = true)
        composeRule.onNodeWithTag("import_preview_count_chapters").performScrollTo()
            .assertTextContains("Chapters", substring = true)
            .assertTextContains("12", substring = true)
        composeRule.onNodeWithTag("import_preview_count_tasks").performScrollTo()
            .assertTextContains("Tasks", substring = true)
            .assertTextContains("8", substring = true)
        composeRule.onNodeWithTag("import_preview_count_backlogs").performScrollTo()
            .assertTextContains("Backlogs", substring = true)
            .assertTextContains("2", substring = true)
        composeRule.onNodeWithTag("import_preview_count_logs").performScrollTo()
            .assertTextContains("Study Logs", substring = true)
            .assertTextContains("15", substring = true)
        composeRule.onNodeWithTag("import_preview_count_chats").performScrollTo()
            .assertTextContains("AI Chats", substring = true)
            .assertTextContains("6", substring = true)

        composeRule.onNodeWithTag("import_preview_pomodoro_warning")
            .performScrollTo()
            .assertIsDisplayed()

        // Verify >= 48dp interactive touch targets and click actions
        composeRule.onNodeWithTag("import_preview_close_button")
            .performScrollTo()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("import_preview_cancel_button")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.onNodeWithTag("import_preview_confirm_button")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(1, cancelled)
        assertEquals(1, confirmed)
        scenario.close()
    }

    @Test
    fun settingsScreenImportCard_displaysProgressCancelErrorActionsSuccessAndMutualExclusion() {
        val profile = UserProfileEntity(id = 1L, displayName = "Riya", onboardingCompleted = true)
        var importUiState by mutableStateOf<StudyImportUiState>(StudyImportUiState.StagingAndValidating(0L))
        var isExporting by mutableStateOf(false)
        var cancelClicks = 0
        var retryClicks = 0
        var selectAnotherClicks = 0
        var dismissClicks = 0

        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity { activity ->
            activity.setContentView(
                ComposeView(activity).apply {
                    setContent {
                        MyApplicationTheme {
                            SettingsScreen(
                                profile = profile,
                                onUpdateProfile = {},
                                onResetOnboarding = {},
                                isExportingData = isExporting,
                                importUiState = importUiState,
                                onRequestImport = { selectAnotherClicks++ },
                                onCancelActiveImport = { cancelClicks++ },
                                onRetryImport = { retryClicks++ },
                                onDismissImportFeedback = { dismissClicks++ }
                            )
                        }
                    }
                }
            )
        }

        // Staging state shows progress, cancel button, and disables conflicting export/profile/onboarding actions
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
        composeRule.onNodeWithTag("import_json_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("import_cancel_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, cancelClicks)

        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_json_button"))
        composeRule.onNodeWithTag("export_json_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("save_profile_button"))
        composeRule.onNodeWithTag("save_profile_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("reset_onboarding_button"))
        composeRule.onNodeWithTag("reset_onboarding_button").assertIsNotEnabled()

        // Retryable Error state renders ImportErrorCard with Retry, Choose Another File, Dismiss
        val dummyStage = File(context.cacheDir, "dummy_retry.json")
        val preserved = StudyImportSessionPreview(
            preview = StagedBackupPreview(
                stagedFile = dummyStage,
                sourceFileName = "preserved.json",
                byteCount = 2048L,
                sha256Hex = "b".repeat(64),
                formatVersion = 1,
                formatId = StudyDataExportDocument.FORMAT_ID,
                exportedAt = "2026-11-30T11:15:00Z",
                exportedAtEpochMillis = 1_796_037_300_000L,
                roomSchemaVersion = 2,
                recordCounts = ExportRecordCounts(1, 1, 1, 1, 1, 1, 1),
                profileSummary = ImportProfileSummary("Riya", "12", "PCM", 2027, true)
            ),
            baselineGeneration = 0L
        )
        scenario.onActivity {
            importUiState = StudyImportUiState.Error(
                errorState = ImportErrorFormatter.fromReason(
                    reason = StudyImportFailureReason.ACTIVE_POMODORO_SESSION,
                    sourceFileName = "preserved.json",
                    isRetryable = true,
                    stagedFilePreserved = true
                ),
                preservedPreview = preserved
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_error_card"))
        composeRule.onNodeWithTag("import_error_retry_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithTag("import_error_reselect_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithTag("import_error_dismiss_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, retryClicks)
        assertEquals(1, selectAnotherClicks)
        assertEquals(1, dismissClicks)

        // When Export is busy, Import button is disabled cleanly
        scenario.onActivity {
            importUiState = StudyImportUiState.Idle
            isExporting = true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
        composeRule.onNodeWithTag("import_json_button").assertIsNotEnabled()

        // Success state renders summary banner + dismiss button
        scenario.onActivity {
            isExporting = false
            importUiState = StudyImportUiState.Succeeded(
                resultingGeneration = 1L,
                importedCounts = ExportRecordCounts(1, 2, 3, 4, 1, 2, 1),
                sourceFileName = "restored.json",
                exportedAt = "2026-11-30T11:15:00Z"
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_success_banner"))
        composeRule.onNodeWithTag("import_success_banner").performScrollTo()
        composeRule.onNodeWithText("Backup Restored (14 records)").assertIsDisplayed()
        composeRule.onNodeWithTag("dismiss_import_success_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(2, dismissClicks)

        scenario.close()
    }

    // 16. Activity recreation does not duplicate execution (with real MainActivity + SAF OpenDocument + Room).
    @Test
    fun mainActivitySafOpenDocumentAndRecreationDoesNotDuplicateImportExecution() {
        val safDocId = "saf_import_restore"
        val safUri = UiTestSafDocumentsProvider.putDocument(
            docId = safDocId,
            displayName = "kabir_backup.json",
            content = buildValidBackupJson(profileName = "Kabir Recreated").toByteArray()
        )

        val appDb = AppDatabase.getDatabase(context)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(appDb)
        val startingGeneration = coordinator.dbGeneration.value
        runBlocking(Dispatchers.IO) {
            appDb.clearAllTables()
            appDb.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Original Before Import",
                    onboardingCompleted = true
                )
            )
            appDb.subjectDao().insertAll(
                listOf(SubjectEntity("chem", "Chemistry", "#06B6D4", "flask", 1, 0, 5))
            )
            appDb.taskDao().insertTasks(
                listOf(
                    TaskEntity(
                        id = 1L,
                        subjectId = "chem",
                        title = "Original Chemistry Task",
                        scheduledDate = LocalDate.now().toString()
                    )
                )
            )
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            runCatching {
                composeRule.onNodeWithTag("topbar_settings_button").assertExists()
                true
            }.getOrDefault(false)
        }

        // Navigate to Settings and launch SAF OpenDocument picker
        composeRule.onNodeWithTag("topbar_settings_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
        composeRule.onNodeWithTag("import_json_button").performClick()
        composeRule.waitForIdle()

        var launchedForResult: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
        scenario.onActivity { activity ->
            launchedForResult = Shadows.shadowOf(activity).peekNextStartedActivityForResult()
        }
        assertNotNull("Expected OpenDocument intent to be launched", launchedForResult)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, launchedForResult!!.intent.action)

        // Recreate MainActivity while SAF picker is pending -> stays on Settings, button stays pending/disabled
        scenario.recreate()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
        composeRule.onNodeWithTag("import_json_button").assertIsNotEnabled()

        // Deliver SAF URI result to the recreated Activity
        scenario.onActivity { recreated ->
            Shadows.shadowOf(recreated).receiveResult(
                launchedForResult!!.intent,
                Activity.RESULT_OK,
                Intent().setData(safUri)
            )
        }

        // Wait for ImportPreviewDialog to appear after streaming staging completes
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeRule.onAllNodesWithTag("import_preview_dialog")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Kabir Recreated")
            .performScrollTo()
            .assertIsDisplayed()

        // Recreate MainActivity while PreviewReady is open -> PreviewDialog survives without re-staging SAF
        scenario.recreate()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("import_preview_dialog").assertIsDisplayed()
        assertEquals(1, UiTestSafDocumentsProvider.readOpenCallsFor(safDocId))

        // Confirm import -> recreate again -> executes ONCE (generation increments by exactly +1) and shows Succeeded
        composeRule.onNodeWithTag("import_preview_confirm_button")
            .performScrollTo()
            .performClick()
        scenario.recreate()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeRule.onAllNodesWithTag("import_success_banner")
                .fetchSemanticsNodes().isNotEmpty()
        }

        assertEquals(startingGeneration + 1L, coordinator.dbGeneration.value)
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_success_banner"))
        composeRule.onNodeWithTag("import_success_banner").performScrollTo()
        composeRule.onNodeWithText("Backup Restored (7 records)").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("settings_name_input"))
        composeRule.onNodeWithTag("settings_name_input").assertTextContains("Kabir Recreated")

        scenario.close()
        runBlocking(Dispatchers.IO) { appDb.clearAllTables() }
    }

    @Test
    fun mainActivitySafOpenDocumentCancellation_returnsToIdleAndReenablesImportButton() {
        val appDb = AppDatabase.getDatabase(context)
        runBlocking(Dispatchers.IO) {
            appDb.clearAllTables()
            appDb.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Cancel Picker User",
                    onboardingCompleted = true
                )
            )
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            runCatching {
                composeRule.onNodeWithTag("topbar_settings_button").assertExists()
                true
            }.getOrDefault(false)
        }

        composeRule.onNodeWithTag("topbar_settings_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
        composeRule.onNodeWithTag("import_json_button").performClick()
        composeRule.waitForIdle()

        var launchedForResult: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
        scenario.onActivity { activity ->
            launchedForResult = Shadows.shadowOf(activity).peekNextStartedActivityForResult()
        }
        assertNotNull(launchedForResult)

        // User cancels SAF picker (RESULT_CANCELED / null URI)
        scenario.onActivity { activity ->
            Shadows.shadowOf(activity).receiveResult(
                launchedForResult!!.intent,
                Activity.RESULT_CANCELED,
                null
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
        composeRule.onNodeWithText("Select Backup File (JSON)").assertIsDisplayed()
        composeRule.onAllNodesWithTag("import_error_card").fetchSemanticsNodes().let { nodes ->
            assertTrue("Picker cancel should not display an error card", nodes.isEmpty())
        }

        scenario.close()
        runBlocking(Dispatchers.IO) { appDb.clearAllTables() }
    }

    @Test
    fun mainActivitySafOpenDocument_previewCancelCleansStagedFileAndMalformedJsonShowsErrorLeavingDbUnchanged() {
        val validUri = UiTestSafDocumentsProvider.putDocument(
            docId = "preview_cancel_valid",
            displayName = "valid_backup.json",
            content = buildValidBackupJson(profileName = "Should Not Apply").toByteArray(Charsets.UTF_8)
        )
        val malformedUri = UiTestSafDocumentsProvider.putDocument(
            docId = "malformed_saf_doc",
            displayName = "corrupt_backup.json",
            content = """{"broken": true, "unclosed": """.toByteArray(Charsets.UTF_8)
        )

        val appDb = AppDatabase.getDatabase(context)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(appDb)
        val startingGeneration = coordinator.dbGeneration.value
        runBlocking(Dispatchers.IO) {
            appDb.clearAllTables()
            appDb.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Untouched Baseline User",
                    onboardingCompleted = true
                )
            )
            appDb.subjectDao().insertAll(
                listOf(SubjectEntity("chem", "Chemistry", "#06B6D4", "flask", 1, 0, 5))
            )
            appDb.taskDao().insertTasks(
                listOf(
                    TaskEntity(
                        id = 1L,
                        subjectId = "chem",
                        title = "Keep Chem Task",
                        scheduledDate = LocalDate.now().toString()
                    )
                )
            )
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                runCatching {
                    composeRule.onNodeWithTag("topbar_settings_button").assertExists()
                    true
                }.getOrDefault(false)
            }

            composeRule.onNodeWithTag("topbar_settings_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
            composeRule.onNodeWithTag("import_json_button").performClick()
            composeRule.waitForIdle()

            lateinit var launchIntent: Intent
            scenario.onActivity { activity ->
                launchIntent = Shadows.shadowOf(activity).peekNextStartedActivityForResult()!!.intent
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, launchIntent.action)
                Shadows.shadowOf(activity).receiveResult(launchIntent, Activity.RESULT_OK, Intent().setData(validUri))
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithTag("import_preview_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            lateinit var vmImportsDir: File
            var vmStagedFile: File? = null
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[StudyViewModel::class.java]
                val preview = (vm.importUiState.value as? StudyImportUiState.PreviewReady)?.sessionPreview?.preview
                vmStagedFile = preview?.stagedFile
                vmImportsDir = File(
                    vm.getApplication<Application>().cacheDir,
                    StudyDataImporter.IMPORTS_CACHE_DIR_NAME
                )
            }
            val stagedBeforeCancel = vmStagedFile
            assertNotNull("Expected PreviewReady stagedFile on StudyViewModel", stagedBeforeCancel)
            assertTrue(
                "Staged preview file (${stagedBeforeCancel!!.absolutePath}) should exist inside ${vmImportsDir.absolutePath} before cancel",
                stagedBeforeCancel.exists() &&
                    vmImportsDir.listFiles().orEmpty().any { it.name == stagedBeforeCancel.name }
            )

            // Cancel preview -> deletes staged file cleanly and leaves DB untouched
            composeRule.onNodeWithTag("import_preview_cancel_button")
                .performScrollTo()
                .performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithTag("import_preview_dialog").fetchSemanticsNodes().isEmpty() &&
                    !stagedBeforeCancel.exists() &&
                    vmImportsDir.listFiles().orEmpty().none { it.name.startsWith("staged_") }
            }
            assertEquals(startingGeneration, coordinator.dbGeneration.value)

            // Select malformed JSON via SAF -> displays import_error_card and cleans staged temp file
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
            composeRule.onNodeWithTag("import_json_button").performClick()
            composeRule.waitForIdle()
            scenario.onActivity { activity ->
                val secondLaunch = Shadows.shadowOf(activity).peekNextStartedActivityForResult()!!.intent
                Shadows.shadowOf(activity).receiveResult(secondLaunch, Activity.RESULT_OK, Intent().setData(malformedUri))
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithTag("import_error_card").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_error_card"))
            composeRule.onNodeWithTag("import_error_card").assertIsDisplayed()
            composeRule.onNodeWithTag("import_error_dismiss_button")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("import_error_card").assertCountEquals(0)
            assertTrue(vmImportsDir.listFiles().orEmpty().none { it.name.startsWith("staged_") })
            assertEquals(startingGeneration, coordinator.dbGeneration.value)
            val preservedProfile = runBlocking(Dispatchers.IO) { appDb.userProfileDao().getProfile() }
            assertEquals("Untouched Baseline User", preservedProfile?.displayName)
        } finally {
            scenario.close()
            runBlocking(Dispatchers.IO) { appDb.clearAllTables() }
        }
    }

    @Test
    fun mainActivitySafOpenDocument_midStagingCancelCleansImportsCacheAndLeavesDbUnchanged() {
        val enteredStagingRead = CompletableDeferred<Unit>()
        val releaseStagingRead = CompletableDeferred<Unit>()
        val latchedUri = UiTestSafDocumentsProvider.putLatchedDocument(
            docId = "latched_mid_cancel",
            displayName = "slow_backup.json",
            content = buildValidBackupJson(profileName = "Cancelled Staging Profile").toByteArray(Charsets.UTF_8),
            onBeforeCompleteRead = {
                enteredStagingRead.complete(Unit)
                runBlocking { releaseStagingRead.await() }
            }
        )

        val appDb = AppDatabase.getDatabase(context)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(appDb)
        val startingGeneration = coordinator.dbGeneration.value
        runBlocking(Dispatchers.IO) {
            appDb.clearAllTables()
            appDb.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Baseline Before Staging Cancel",
                    onboardingCompleted = true
                )
            )
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                runCatching {
                    composeRule.onNodeWithTag("topbar_settings_button").assertExists()
                    true
                }.getOrDefault(false)
            }

            composeRule.onNodeWithTag("topbar_settings_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
            composeRule.onNodeWithTag("import_json_button").performClick()
            composeRule.waitForIdle()

            scenario.onActivity { activity ->
                val launch = Shadows.shadowOf(activity).peekNextStartedActivityForResult()!!.intent
                Shadows.shadowOf(activity).receiveResult(launch, Activity.RESULT_OK, Intent().setData(latchedUri))
            }

            lateinit var vmImportsDir: File
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[StudyViewModel::class.java]
                vmImportsDir = File(
                    vm.getApplication<Application>().cacheDir,
                    StudyDataImporter.IMPORTS_CACHE_DIR_NAME
                )
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                enteredStagingRead.isCompleted &&
                    vmImportsDir.listFiles().orEmpty().any { it.name.startsWith("staged_") }
            }
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_cancel_button"))
            composeRule.onNodeWithTag("import_cancel_button").performScrollTo().performClick()
            releaseStagingRead.complete(Unit)

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithTag("import_cancel_button").fetchSemanticsNodes().isEmpty() &&
                    vmImportsDir.listFiles().orEmpty().none { it.name.startsWith("staged_") }
            }

            composeRule.onAllNodesWithTag("import_preview_dialog").assertCountEquals(0)
            assertEquals(startingGeneration, coordinator.dbGeneration.value)
            val profile = runBlocking(Dispatchers.IO) { appDb.userProfileDao().getProfile() }
            assertEquals("Baseline Before Staging Cancel", profile?.displayName)
        } finally {
            releaseStagingRead.complete(Unit)
            scenario.close()
            runBlocking(Dispatchers.IO) { appDb.clearAllTables() }
        }
    }

    @Test
    fun mainActivitySafOpenDocument_activePomodoroBlocksThenDismissAndRetrySucceedsAtomically() {
        val safUri = UiTestSafDocumentsProvider.putDocument(
            docId = "pomo_retry_backup",
            displayName = "pomo_retry.json",
            content = buildValidBackupJson(profileName = "Kabir Atomic Recovery").toByteArray(Charsets.UTF_8)
        )

        val appDb = AppDatabase.getDatabase(context)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(appDb)
        val startingGeneration = coordinator.dbGeneration.value
        runBlocking(Dispatchers.IO) {
            appDb.clearAllTables()
            appDb.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Original Before Pomo Import",
                    onboardingCompleted = true
                )
            )
            appDb.subjectDao().insertAll(
                listOf(SubjectEntity("chem", "Chemistry", "#06B6D4", "flask", 1, 0, 5))
            )
            appDb.taskDao().insertTasks(
                listOf(
                    TaskEntity(
                        id = 1L,
                        subjectId = "chem",
                        title = "Active Pomo Task",
                        scheduledDate = LocalDate.now().toString()
                    )
                )
            )
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("dashboard_screen")
            }

            // Start Pomodoro on Dashboard, pause & minimize so pill remains active
            composeRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("pomodoro_dialog")
            }
            composeRule.onNodeWithTag("pomodoro_play_pause_button").performClick()
            composeRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeRule.waitForIdle()

            // Navigate to Settings -> launch SAF OpenDocument -> deliver backup -> PreviewReady
            composeRule.onNodeWithTag("topbar_settings_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_json_button"))
            composeRule.onNodeWithTag("import_json_button").performClick()
            composeRule.waitForIdle()

            scenario.onActivity { activity ->
                val launch = Shadows.shadowOf(activity).peekNextStartedActivityForResult()!!.intent
                Shadows.shadowOf(activity).receiveResult(launch, Activity.RESULT_OK, Intent().setData(safUri))
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("import_preview_dialog")
            }
            composeRule.onNodeWithTag("import_preview_pomodoro_warning")
                .performScrollTo()
                .assertIsDisplayed()
            composeRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsNotEnabled()

            // Confirm -> blocked with retryable ACTIVE_POMODORO_SESSION Error card; DB unchanged
            composeRule.onNodeWithTag("import_preview_confirm_button")
                .performScrollTo()
                .performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("import_error_card")
            }
            assertEquals(startingGeneration, coordinator.dbGeneration.value)
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_error_card"))
            composeRule.onNodeWithTag("import_error_card").assertIsDisplayed()
            composeRule.onNodeWithTag("import_error_status_code").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("POMO", substring = true).performScrollTo().assertIsDisplayed()

            // Dismiss Pomodoro via TopAppBar pill -> tap Retry Import -> succeeds atomically (+1 generation)
            composeRule.onNodeWithTag("pomodoro_active_pill").assertIsEnabled().performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("pomodoro_dialog")
            }
            composeRule.onNodeWithTag("pomodoro_dismiss_session_button")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_error_retry_button"))
            composeRule.onNodeWithTag("import_error_retry_button")
                .performScrollTo()
                .performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("import_success_banner")
            }

            assertEquals(startingGeneration + 1L, coordinator.dbGeneration.value)
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("settings_name_input"))
            composeRule.onNodeWithTag("settings_name_input").assertTextContains("Kabir Atomic Recovery")
            lateinit var vmImportsDir: File
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[StudyViewModel::class.java]
                vmImportsDir = File(
                    vm.getApplication<Application>().cacheDir,
                    StudyDataImporter.IMPORTS_CACHE_DIR_NAME
                )
            }
            assertTrue(vmImportsDir.listFiles().orEmpty().none { it.name.startsWith("staged_") })
        } finally {
            scenario.close()
            runBlocking(Dispatchers.IO) { appDb.clearAllTables() }
        }
    }

    @Test
    fun mainActivitySafCreateDocument_pickerCancelAndWriteFailureCleanUpPlaceholder() {
        val failExportDocId = "create_doc_write_fail"
        val failExportUri = UiTestSafDocumentsProvider.putEmptyWritableDocument(
            docId = failExportDocId,
            displayName = "failed_export.json",
            supportsDelete = true,
            failOnWrite = true
        )

        val appDb = AppDatabase.getDatabase(context)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(appDb)
        val startingGeneration = coordinator.dbGeneration.value
        runBlocking(Dispatchers.IO) {
            appDb.clearAllTables()
            appDb.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Export SAF Lifecycle User",
                    onboardingCompleted = true
                )
            )
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("topbar_settings_button")
            }

            composeRule.onNodeWithTag("topbar_settings_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_json_button"))
            composeRule.onNodeWithTag("export_json_button").performClick()
            composeRule.waitForIdle()

            // Part 1: SAF CreateDocument picker cancelled -> displays Export Cancelled banner & dismisses cleanly
            scenario.onActivity { activity ->
                val launch = Shadows.shadowOf(activity).peekNextStartedActivityForResult()!!
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
                Shadows.shadowOf(activity).receiveResult(launch.intent, Activity.RESULT_CANCELED, null)
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("Export Cancelled").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Export Cancelled").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("dismiss_export_feedback_button")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText("Export Cancelled").assertCountEquals(0)

            // Part 2: SAF CreateDocument delivers writable placeholder that fails mid-write -> banner + deletes placeholder
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_json_button"))
            composeRule.onNodeWithTag("export_json_button").performClick()
            composeRule.waitForIdle()
            scenario.onActivity { activity ->
                val secondLaunch = Shadows.shadowOf(activity).peekNextStartedActivityForResult()!!.intent
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, secondLaunch.action)
                Shadows.shadowOf(activity).receiveResult(
                    secondLaunch,
                    Activity.RESULT_OK,
                    Intent().setData(failExportUri)
                )
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRuleHasTag("export_feedback_banner")
            }
            composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_feedback_banner"))
            composeRule.onNodeWithTag("export_feedback_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("export_error_message").performScrollTo().assertIsDisplayed()
            assertEquals(1, UiTestSafDocumentsProvider.deleteCalls.get())
            assertFalse("Incomplete SAF placeholder must be deleted on write failure", UiTestSafDocumentsProvider.hasDocument(failExportDocId))
            assertEquals(startingGeneration, coordinator.dbGeneration.value)
        } finally {
            scenario.close()
            runBlocking(Dispatchers.IO) { appDb.clearAllTables() }
        }
    }

    private fun composeTestRuleHasTag(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    companion object {
        const val TEST_SAF_AUTHORITY = "com.example.test.phase2c.ui.saf.documents"
    }

    class UiTestSafDocumentsProvider : DocumentsProvider() {
        data class DocEntry(
            val docId: String,
            val displayName: String,
            val file: File,
            val supportsDelete: Boolean = false,
            val failOnWrite: Boolean = false,
            val onBeforeCompleteRead: (() -> Unit)? = null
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
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_FLAGS
            )
            val cursor = MatrixCursor(cols)
            val row = cols.map<String, Any?> { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry.docId
                    OpenableColumns.DISPLAY_NAME -> entry.displayName
                    OpenableColumns.SIZE -> entry.file.length()
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/json"
                    DocumentsContract.Document.COLUMN_FLAGS -> if (entry.supportsDelete) {
                        DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                    } else {
                        0
                    }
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
                if (entry.failOnWrite) {
                    return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
                }
                return ParcelFileDescriptor.open(
                    entry.file,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }
            readCounts.computeIfAbsent(documentId) { AtomicInteger(0) }.incrementAndGet()
            entry.onBeforeCompleteRead?.invoke()
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun deleteDocument(documentId: String) {
            deleteCalls.incrementAndGet()
            val entry = entries.remove(documentId) ?: throw FileNotFoundException("Missing doc $documentId")
            entry.file.delete()
        }

        companion object {
            private val entries = ConcurrentHashMap<String, DocEntry>()
            private val readCounts = ConcurrentHashMap<String, AtomicInteger>()
            val deleteCalls = AtomicInteger(0)
            private fun rootDir(): File = File(
                ApplicationProvider.getApplicationContext<Context>().cacheDir,
                "phase2c_ui_saf_provider"
            ).apply { mkdirs() }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
                readCounts.clear()
                deleteCalls.set(0)
            }

            fun putDocument(docId: String, displayName: String, content: ByteArray): Uri {
                val file = File(rootDir(), "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = DocEntry(docId, displayName, file)
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun putLatchedDocument(
                docId: String,
                displayName: String,
                content: ByteArray,
                onBeforeCompleteRead: () -> Unit
            ): Uri {
                val file = File(rootDir(), "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = DocEntry(docId, displayName, file, onBeforeCompleteRead = onBeforeCompleteRead)
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun putEmptyWritableDocument(
                docId: String,
                displayName: String,
                supportsDelete: Boolean = true,
                failOnWrite: Boolean = false
            ): Uri {
                val file = File(rootDir(), "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(0))
                }
                entries[docId] = DocEntry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    supportsDelete = supportsDelete,
                    failOnWrite = failOnWrite
                )
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun hasDocument(docId: String): Boolean = entries.containsKey(docId)

            fun readOpenCallsFor(docId: String): Int = readCounts[docId]?.get() ?: 0
        }
    }
}

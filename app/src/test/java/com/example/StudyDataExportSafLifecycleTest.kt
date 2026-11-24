package com.example

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.MutationResult
import com.example.data.export.CleanupStatus
import com.example.data.export.ExportRecordCounts
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyExportFailureReason
import com.example.data.export.StudyExportResult
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.StudyRepository
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.StudyViewModel
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class StudyDataExportSafLifecycleTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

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
        tempDir = File(context.cacheDir, "saf_lifecycle_tests_${System.nanoTime()}").apply { mkdirs() }
        TestSafDocumentsProvider.reset()
    }

    @After
    fun tearDown() {
        database.close()
        tempDir.deleteRecursively()
        TestSafDocumentsProvider.reset()
    }

    private fun registerTestDocumentsProvider(authority: String = TEST_SAF_AUTHORITY): TestSafDocumentsProvider {
        val providerInfo = ProviderInfo().apply {
            this.authority = authority
            this.packageName = context.packageName
            this.name = TestSafDocumentsProvider::class.java.name
            this.exported = true
            this.grantUriPermissions = true
            this.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            this.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        val controller = Robolectric.buildContentProvider(TestSafDocumentsProvider::class.java)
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

    @Test
    fun safExportSucceedsOnEmptyPlaceholderDocumentAndReadsBackValidJson() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerTestDocumentsProvider()
        val docId = "doc_success"
        val docUri = TestSafDocumentsProvider.putEmptyDocument(docId, "smartstudy-backup.json", supportsDelete = true)
        assertTrue(DocumentsContract.isDocumentUri(context, docUri))

        val exporter = StudyDataExporter(database = database, context = context)
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue("Expected SAF export success, got $result", result is StudyExportResult.Success)
        val success = result as StudyExportResult.Success
        assertEquals("smartstudy-backup.json", success.fileName)
        assertEquals(1, success.formatVersion)
        assertEquals(2, success.roomSchemaVersion)

        val storedFile = TestSafDocumentsProvider.getBackingFile(docId)!!
        assertTrue(storedFile.exists() && storedFile.length() == success.byteCount)
        val rootJson = JSONObject(storedFile.readText(Charsets.UTF_8))
        assertEquals(1, rootJson.getInt("formatVersion"))
        assertEquals(2, rootJson.getInt("roomSchemaVersion"))
    }

    @Test
    fun safExportDeletesZeroBytePlaceholderWhenPreWriteValidationFails() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val beforeSubjects = database.subjectDao().getAllSubjectsSync()
        registerTestDocumentsProvider()
        val docId = "doc_prewrite_fail"
        val docUri = TestSafDocumentsProvider.putEmptyDocument(docId, "corrupted.json", supportsDelete = true)

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            postSerializeHook = { sink: BufferedSink -> sink.writeUtf8("TRAILING_INVALID_JSON") }
        )

        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue("Expected validation failure, got $result", result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR, failure.reason)
        assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, failure.cleanupStatus)
        assertEquals(1, TestSafDocumentsProvider.deleteCalls.get())
        assertFalse("0-byte SAF placeholder must be deleted on pre-write failure", TestSafDocumentsProvider.hasDocument(docId))
        assertEquals(beforeSubjects, database.subjectDao().getAllSubjectsSync())
    }

    @Test
    fun safExportDeletesPartialDocumentAfterMidWriteIOException() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val beforeTasks = database.taskDao().getAllTasks().first()
        registerTestDocumentsProvider()
        val docId = "doc_midwrite_fail"
        val docUri = TestSafDocumentsProvider.putEmptyDocument(
            docId = docId,
            displayName = "partial.json",
            supportsDelete = true
        )

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            outputStreamWrapper = { delegate -> failingAfter64BytesStream(delegate) }
        )
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue("Expected storage write failure, got $result", result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.STORAGE_WRITE_ERROR, failure.reason)
        assertEquals(CleanupStatus.DELETED_INCOMPLETE_DESTINATION, failure.cleanupStatus)
        assertEquals(1, TestSafDocumentsProvider.deleteCalls.get())
        assertFalse("Partial SAF document must be deleted after mid-write IOException", TestSafDocumentsProvider.hasDocument(docId))
        assertEquals(beforeTasks, database.taskDao().getAllTasks().first())
    }

    @Test
    fun safExportReportsUnsupportedCleanupWhenProviderLacksDeleteFlag() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val beforeSubjects = database.subjectDao().getAllSubjectsSync()
        val beforeTasks = database.taskDao().getAllTasks().first()
        registerTestDocumentsProvider()
        val docId = "doc_no_delete_flag"
        val docUri = TestSafDocumentsProvider.putEmptyDocument(
            docId = docId,
            displayName = "nodelete.json",
            supportsDelete = false
        )

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            outputStreamWrapper = { delegate -> failingAfter64BytesStream(delegate) }
        )
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue(result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.STORAGE_WRITE_ERROR, failure.reason)
        assertEquals(CleanupStatus.UNSUPPORTED_BY_PROVIDER, failure.cleanupStatus)
        assertNotNull(failure.cleanupNote)
        assertTrue(failure.message.contains("FLAG_SUPPORTS_DELETE"))
        assertEquals(0, TestSafDocumentsProvider.deleteCalls.get())
        assertTrue("Document without delete support must not be deleted", TestSafDocumentsProvider.hasDocument(docId))
        assertEquals(beforeSubjects, database.subjectDao().getAllSubjectsSync())
        assertEquals(beforeTasks, database.taskDao().getAllTasks().first())
    }

    @Test
    fun safExportSkipsDeletionWhenColumnFlagsIsNullAndPreservesOriginalFailureReason() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val beforeSubjects = database.subjectDao().getAllSubjectsSync()
        val beforeTasks = database.taskDao().getAllTasks().first()
        registerTestDocumentsProvider()
        val docId = "doc_null_flags"
        val docUri = TestSafDocumentsProvider.putEmptyDocument(
            docId = docId,
            displayName = "nullflags.json",
            supportsDelete = true,
            omitFlagsColumn = true
        )

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            postSerializeHook = { sink: BufferedSink -> sink.writeUtf8("INVALID_TRAILING_JSON") }
        )
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue(result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR, failure.reason)
        assertEquals(CleanupStatus.UNSUPPORTED_BY_PROVIDER, failure.cleanupStatus)
        assertNotNull(failure.cleanupNote)
        assertEquals(0, TestSafDocumentsProvider.deleteCalls.get())
        assertTrue("Document with null COLUMN_FLAGS must not be deleted", TestSafDocumentsProvider.hasDocument(docId))
        assertEquals(beforeSubjects, database.subjectDao().getAllSubjectsSync())
        assertEquals(beforeTasks, database.taskDao().getAllTasks().first())
    }

    @Test
    fun safExportRejectsZeroSizeWithUnreadableInputStreamWithoutOpeningWriteOrDeleting() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        val beforeSubjects = database.subjectDao().getAllSubjectsSync()
        val beforeTasks = database.taskDao().getAllTasks().first()
        registerTestDocumentsProvider()
        val docId = "doc_zero_size_unreadable"
        val docUri = TestSafDocumentsProvider.putZeroSizeUnreadableDocument(
            docId = docId,
            displayName = "zero_unreadable.json"
        )

        val exporter = StudyDataExporter(database = database, context = context)
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue("Expected DESTINATION_UNVERIFIED, got $result", result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.DESTINATION_UNVERIFIED, failure.reason)
        assertEquals(CleanupStatus.NOT_NEEDED, failure.cleanupStatus)
        assertEquals(0, TestSafDocumentsProvider.writeOpenCalls.get())
        assertEquals(0, TestSafDocumentsProvider.deleteCalls.get())
        assertTrue("Unverified 0-byte document must not be deleted", TestSafDocumentsProvider.hasDocument(docId))
        assertEquals(beforeSubjects, database.subjectDao().getAllSubjectsSync())
        assertEquals(beforeTasks, database.taskDao().getAllTasks().first())
    }

    @Test
    fun safExportReportsCleanupFailedWhenDeleteDocumentReturnsFalse() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerTestDocumentsProvider()
        val docId = "doc_delete_fails"
        val docUri = TestSafDocumentsProvider.putEmptyDocument(
            docId = docId,
            displayName = "deletefails.json",
            supportsDelete = true,
            failOnDelete = true
        )

        val exporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            outputStreamWrapper = { delegate -> failingAfter64BytesStream(delegate) }
        )
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue(result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.STORAGE_WRITE_ERROR, failure.reason)
        assertEquals(CleanupStatus.CLEANUP_FAILED, failure.cleanupStatus)
        assertNotNull(failure.cleanupNote)
        assertEquals(1, TestSafDocumentsProvider.deleteCalls.get())
    }

    private fun failingAfter64BytesStream(delegate: OutputStream): OutputStream = object : OutputStream() {
        private var written = 0
        override fun write(b: Int) {
            if (written >= 64) {
                throw IOException("Simulated mid-write provider failure")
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
                throw IOException("Simulated mid-write provider failure")
            }
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    @Test
    fun safExportAbortsWithDestinationUnverifiedWhenProviderSizeIsNullAndReadIsBlocked() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerTestDocumentsProvider()
        val docId = "doc_unreadable"
        val docUri = TestSafDocumentsProvider.putUnreadableDocument(
            docId = docId,
            displayName = "write_only.json",
            initialBytes = """{"secret":"existing"}""".toByteArray()
        )

        val exporter = StudyDataExporter(database = database, context = context)
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue("Expected DESTINATION_UNVERIFIED, got $result", result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.DESTINATION_UNVERIFIED, failure.reason)
        assertEquals(0, TestSafDocumentsProvider.writeOpenCalls.get())
        assertEquals(
            """{"secret":"existing"}""",
            TestSafDocumentsProvider.getBackingFile(docId)!!.readText()
        )
    }

    @Test
    fun safExportRefusesNonEmptyExistingSafDocumentWithoutDeletingIt() = runBlocking {
        assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success)
        registerTestDocumentsProvider()
        val docId = "doc_nonempty"
        val existingJson = """{"formatVersion":1,"preserved":true}"""
        val docUri = TestSafDocumentsProvider.putPopulatedDocument(
            docId = docId,
            displayName = "existing.json",
            content = existingJson.toByteArray()
        )

        val exporter = StudyDataExporter(database = database, context = context)
        val result = exporter.exportToUri(context.contentResolver, docUri)

        assertTrue(result is StudyExportResult.Failure)
        val failure = result as StudyExportResult.Failure
        assertEquals(StudyExportFailureReason.DESTINATION_NOT_EMPTY, failure.reason)
        assertEquals(0, TestSafDocumentsProvider.deleteCalls.get())
        assertEquals(0, TestSafDocumentsProvider.writeOpenCalls.get())
        assertEquals(existingJson, TestSafDocumentsProvider.getBackingFile(docId)!!.readText())
    }

    @Test
    fun viewModelPreventsDuplicatePickerLaunchesAndConcurrentExports() {
        runBlocking { assertTrue(repository.initializeDatabaseIfEmpty() is MutationResult.Success) }
        val app = context as Application
        val blockWriteGate = CompletableDeferred<Unit>()
        val gatedDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.IO.dispatch(context, Runnable {
                    runBlocking { blockWriteGate.await() }
                    block.run()
                })
            }
        }
        val gatedExporter = StudyDataExporter(
            database = database,
            cacheDir = tempDir,
            appContext = context,
            ioDispatcher = gatedDispatcher
        )
        val viewModel = StudyViewModel(
            application = app,
            repository = repository,
            autoInitialize = false,
            dataExporter = gatedExporter
        )

        // 1. Rapid taps while SAF picker is pending: only first succeeds
        val firstFileName = viewModel.requestExportLaunch()
        assertNotNull(firstFileName)
        assertTrue(viewModel.isExportPickerPending.value)
        assertNull(viewModel.requestExportLaunch())

        // 2. Cancellation clears pending lock and allows re-request
        viewModel.onExportDestinationCancelled()
        assertFalse(viewModel.isExportPickerPending.value)
        assertEquals(StudyExportResult.Cancelled, viewModel.exportResult.value)

        // 3. Picker launch failure clears pending lock and surfaces Failure
        assertNotNull(viewModel.requestExportLaunch())
        viewModel.onExportPickerLaunchFailed("No document provider found.")
        assertFalse(viewModel.isExportPickerPending.value)
        assertTrue(viewModel.exportResult.value is StudyExportResult.Failure)

        // 4. Launch again -> start export -> verify duplicate export & launch are blocked while exporting
        val chosenName = viewModel.requestExportLaunch()!!
        val outFile = File(tempDir, chosenName)
        val secondOutFile = File(tempDir, "should_not_run.json")
        viewModel.exportStudyDataToUri(Uri.fromFile(outFile))
        assertTrue(viewModel.isExportingData.value)
        assertFalse(viewModel.isExportPickerPending.value)
        assertNull(viewModel.requestExportLaunch())
        viewModel.exportStudyDataToUri(Uri.fromFile(secondOutFile))

        // Release IO gate and drain Robolectric main looper
        blockWriteGate.complete(Unit)
        repeat(250) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (!viewModel.isExportingData.value && viewModel.exportResult.value != null) return@repeat
            Thread.sleep(20)
        }

        assertFalse(viewModel.isExportingData.value)
        assertFalse(viewModel.isExportPickerPending.value)
        assertTrue(viewModel.exportResult.value is StudyExportResult.Success)
        assertTrue(outFile.exists() && outFile.length() > 0L)
        assertFalse(secondOutFile.exists())
    }

    @Test
    fun settingsScreenRendersPendingBusySuccessAndCancelledStates() {
        val profile = UserProfileEntity(id = 1L, displayName = "Ananya", onboardingCompleted = true)
        var isPending by androidx.compose.runtime.mutableStateOf(true)
        var isExporting by androidx.compose.runtime.mutableStateOf(false)
        var result by androidx.compose.runtime.mutableStateOf<StudyExportResult?>(null)

        val scenario = ActivityScenario.launch(androidx.activity.ComponentActivity::class.java)
        scenario.onActivity { activity ->
            activity.setContentView(
                androidx.compose.ui.platform.ComposeView(activity).apply {
                    setContent {
                        MyApplicationTheme {
                            SettingsScreen(
                                profile = profile,
                                onUpdateProfile = {},
                                onResetOnboarding = {},
                                isExportingData = isExporting,
                                isExportPickerPending = isPending,
                                exportResult = result
                            )
                        }
                    }
                }
            )
        }

        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_json_button"))
        composeRule.onNodeWithTag("export_json_button").assertIsNotEnabled()
        composeRule.onNodeWithText("Choosing Destination…").assertIsDisplayed()

        scenario.onActivity {
            isPending = false
            isExporting = true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("export_json_button").assertIsNotEnabled()
        composeRule.onNodeWithText("Preparing & Validating Export…").assertIsDisplayed()

        scenario.onActivity {
            isExporting = false
            result = StudyExportResult.Success(
                fileName = "smartstudy-backup.json",
                formatVersion = 1,
                roomSchemaVersion = 2,
                exportedAt = "2026-03-14T10:00:00Z",
                byteCount = 4096L,
                recordCounts = ExportRecordCounts(1, 3, 5, 4, 2, 6, 8)
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_feedback_banner"))
        composeRule.onNodeWithText("Backup Exported (29 records)").assertIsDisplayed()

        scenario.onActivity {
            result = StudyExportResult.Cancelled
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_feedback_banner"))
        composeRule.onNodeWithText("Export Cancelled").assertIsDisplayed()

        scenario.onActivity {
            result = StudyExportResult.Failure(
                reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                message = "Failed to write export file to storage.",
                cleanupStatus = CleanupStatus.DELETED_INCOMPLETE_DESTINATION,
                cleanupNote = "Incomplete destination document was removed."
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("export_error_message")
            .assertTextContains("Incomplete destination document was removed.", substring = true)

        scenario.close()
    }

    @Test
    fun mainActivityPreservesSettingsTabAndCompletesSafExportAcrossRecreation() {
        registerTestDocumentsProvider()
        val safDocId = "doc_after_rotation"
        val safUri = TestSafDocumentsProvider.putEmptyDocument(safDocId, "rotated-backup.json", supportsDelete = true)

        // Seed the singleton AppDatabase on Dispatchers.IO so MainActivity opens directly into the main scaffold
        val appDb = AppDatabase.getDatabase(context)
        runBlocking(Dispatchers.IO) {
            appDb.clearAllTables()
            appDb.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Rotation Test Aspirant",
                    onboardingCompleted = true
                )
            )
            appDb.subjectDao().insertAll(
                listOf(SubjectEntity("phy", "Physics", "#3B82F6", "atom", 5, 1, 5))
            )
            appDb.taskDao().insertTasks(
                listOf(
                    TaskEntity(
                        id = 10L,
                        subjectId = "phy",
                        title = "Rotation Safe Export Task",
                        scheduledDate = "2026-03-14"
                    )
                )
            )
        }

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitUntil(timeoutMillis = 5000) {
            runCatching {
                composeRule.onNodeWithTag("topbar_settings_button").assertExists()
                true
            }.getOrDefault(false)
        }

        // Navigate to Settings tab and initiate SAF CreateDocument launch
        composeRule.onNodeWithTag("topbar_settings_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_json_button"))
        composeRule.onNodeWithTag("export_json_button").performClick()
        composeRule.waitForIdle()

        var launchedForResult: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
        scenario.onActivity { activity ->
            launchedForResult = Shadows.shadowOf(activity).peekNextStartedActivityForResult()
        }
        assertNotNull("Expected CreateDocument intent to be launched", launchedForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launchedForResult!!.intent.action)

        // Simulate Activity recreation (e.g. orientation rotation while SAF picker is open)
        scenario.recreate()
        composeRule.waitForIdle()

        // Settings tab MUST stay visible via rememberSaveable and button stays pending
        composeRule.onNodeWithTag("settings_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_json_button"))
        composeRule.onNodeWithTag("export_json_button").assertIsNotEnabled()
        composeRule.onNodeWithText("Choosing Destination…").assertIsDisplayed()

        // Deliver SAF ActivityResult to the recreated Activity
        scenario.onActivity { recreated ->
            Shadows.shadowOf(recreated).receiveResult(
                launchedForResult!!.intent,
                Activity.RESULT_OK,
                Intent().setData(safUri)
            )
        }

        // Drain async export coroutine and verify UI feedback & SAF JSON file written
        composeRule.waitUntil(timeoutMillis = 5000) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            runCatching {
                composeRule.onNodeWithTag("export_feedback_banner").assertExists()
                true
            }.getOrDefault(false)
        }
        composeRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("export_feedback_banner"))
        composeRule.onNodeWithText("Backup Exported", substring = true).assertIsDisplayed()

        val exportedFile = TestSafDocumentsProvider.getBackingFile(safDocId)!!
        assertTrue(exportedFile.exists() && exportedFile.length() > 0L)
        val json = JSONObject(exportedFile.readText(Charsets.UTF_8))
        assertEquals(1, json.getInt("formatVersion"))
        assertEquals(
            "Rotation Safe Export Task",
            json.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).getString("title")
        )

        scenario.close()
        runBlocking(Dispatchers.IO) { appDb.clearAllTables() }
    }

    companion object {
        const val TEST_SAF_AUTHORITY = "com.example.test.saf.documents"
    }

    class TestSafDocumentsProvider : DocumentsProvider() {

        data class DocEntry(
            val docId: String,
            val displayName: String,
            val file: File,
            val exposeSize: Boolean = true,
            val allowRead: Boolean = true,
            val supportsDelete: Boolean = true,
            val omitFlagsColumn: Boolean = false,
            val failOnWrite: Boolean = false,
            val failOnDelete: Boolean = false
        )

        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor {
            return MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))
        }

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
                    OpenableColumns.SIZE -> if (entry.exposeSize) entry.file.length() else null
                    DocumentsContract.Document.COLUMN_FLAGS -> {
                        if (entry.omitFlagsColumn) null
                        else if (entry.supportsDelete) DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                        else 0
                    }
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
        ): Cursor {
            return MatrixCursor(projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
        }

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            if (mode.contains("w")) {
                writeOpenCalls.incrementAndGet()
                if (entry.failOnWrite) {
                    val pipe = ParcelFileDescriptor.createPipe()
                    pipe[0].close()
                    return pipe[1]
                }
                return ParcelFileDescriptor.open(
                    entry.file,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }
            if (!entry.allowRead) {
                throw SecurityException("Read access denied for write-only provider document")
            }
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun deleteDocument(documentId: String) {
            deleteCalls.incrementAndGet()
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            if (entry.failOnDelete) {
                throw SecurityException("Simulated deleteDocument failure")
            }
            entries.remove(documentId)
            entry.file.delete()
        }

        companion object {
            private val entries = ConcurrentHashMap<String, DocEntry>()
            val deleteCalls = AtomicInteger(0)
            val writeOpenCalls = AtomicInteger(0)
            private val rootDir: File by lazy {
                File(
                    ApplicationProvider.getApplicationContext<Context>().cacheDir,
                    "test_saf_provider_files"
                ).apply { mkdirs() }
            }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
                deleteCalls.set(0)
                writeOpenCalls.set(0)
            }

            fun putEmptyDocument(
                docId: String,
                displayName: String,
                supportsDelete: Boolean = true,
                omitFlagsColumn: Boolean = false,
                failOnWrite: Boolean = false,
                failOnDelete: Boolean = false
            ): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(0))
                }
                entries[docId] = DocEntry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    exposeSize = true,
                    allowRead = true,
                    supportsDelete = supportsDelete,
                    omitFlagsColumn = omitFlagsColumn,
                    failOnWrite = failOnWrite,
                    failOnDelete = failOnDelete
                )
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun putZeroSizeUnreadableDocument(docId: String, displayName: String): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(0))
                }
                entries[docId] = DocEntry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    exposeSize = true,
                    allowRead = false,
                    supportsDelete = true
                )
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun putPopulatedDocument(docId: String, displayName: String, content: ByteArray): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = DocEntry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    exposeSize = true,
                    allowRead = true,
                    supportsDelete = true
                )
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun putUnreadableDocument(docId: String, displayName: String, initialBytes: ByteArray): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(initialBytes)
                }
                entries[docId] = DocEntry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    exposeSize = false,
                    allowRead = false,
                    supportsDelete = true
                )
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun hasDocument(docId: String): Boolean = entries.containsKey(docId)

            fun getBackingFile(docId: String): File? = entries[docId]?.file
        }
    }
}

package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.export.StudyImportExecuteResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportPrepareResult
import com.example.ui.components.ImportErrorCard
import com.example.ui.components.ImportErrorFormatter
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [26], application = Application::class)
class ImportErrorCardUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun allStatusCodesResolveNonEmptyDescriptiveStringsInResources() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        StudyImportFailureReason.entries.forEach { reason ->
            val descriptor = ImportErrorFormatter.describe(reason)
            assertTrue("Category label blank for $reason", context.getString(descriptor.categoryLabelRes).isNotBlank())
            assertTrue("Title blank for $reason", context.getString(descriptor.titleRes).isNotBlank())
            assertTrue("Description blank for $reason", context.getString(descriptor.descriptionRes).isNotBlank())
            assertTrue("Guidance blank for $reason", context.getString(descriptor.guidanceRes).isNotBlank())
        }
    }

    @Test
    fun validationFailureDisplaysDescriptiveMessageDetailsToggleAndChooseFileAction() {
        var chooseFileClicks = 0
        var dismissClicks = 0

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = true) {
                ImportErrorCard(
                    failure = StudyImportPrepareResult.Failure(
                        reason = StudyImportFailureReason.INVALID_FOREIGN_KEY,
                        message = "Task #18 references missing chapterId=999.",
                        sourceFileName = "smartstudy_backup_nov.json"
                    ),
                    onSelectAnotherFile = { chooseFileClicks++ },
                    onDismiss = { dismissClicks++ }
                )
            }
        }

        composeTestRule.onNodeWithTag("import_error_card").assertIsDisplayed()
        composeTestRule.onNodeWithTag("import_error_category_badge")
            .assertTextContains("VALIDATION ERROR", ignoreCase = true)
        composeTestRule.onNodeWithTag("import_error_title")
            .assertTextContains("Broken Record Reference")
        composeTestRule.onNodeWithTag("import_error_status_code")
            .assertTextContains("INVALID_FOREIGN_KEY", substring = true)
        composeTestRule.onNodeWithTag("import_error_source_file")
            .assertTextContains("smartstudy_backup_nov.json", substring = true)
        composeTestRule.onNodeWithTag("import_error_safety_note")
            .assertTextContains("untouched", substring = true)

        // Technical details start collapsed, expand on tap
        composeTestRule.onNodeWithTag("import_error_technical_message").assertDoesNotExist()
        composeTestRule.onNodeWithTag("import_error_details_toggle").performClick()
        composeTestRule.onNodeWithTag("import_error_technical_message")
            .assertIsDisplayed()
            .assertTextContains("chapterId=999", substring = true)

        // Retry button is hidden for non-retryable validation failure
        composeTestRule.onNodeWithTag("import_error_retry_button").assertDoesNotExist()

        composeTestRule.onNodeWithTag("import_error_reselect_button").performClick()
        composeTestRule.onNodeWithTag("import_error_dismiss_button").performClick()

        assertEquals(1, chooseFileClicks)
        assertEquals(1, dismissClicks)
    }

    @Test
    fun diskFullFailureDisplaysPreservedPreviewNoteAndRetryAction() {
        var retryClicks = 0
        var chooseFileClicks = 0
        var closeClicks = 0

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = false) {
                ImportErrorCard(
                    failure = StudyImportExecuteResult.Failure(
                        reason = StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL,
                        message = "Database is busy or storage is full: database or disk is full (code 13 SQLITE_FULL)",
                        isRetryable = true,
                        stagedFilePreserved = true
                    ),
                    sourceFileName = "jee_prep_backup.json",
                    onRetry = { retryClicks++ },
                    onSelectAnotherFile = { chooseFileClicks++ },
                    onDismiss = { closeClicks++ }
                )
            }
        }

        composeTestRule.onNodeWithTag("import_error_title")
            .assertTextContains("Device Storage Full or Database Busy")
        composeTestRule.onNodeWithTag("import_error_guidance_text")
            .assertTextContains("Free up storage space", substring = true)
        composeTestRule.onNodeWithTag("import_error_safety_note")
            .assertTextContains("preview is preserved", substring = true)

        composeTestRule.onNodeWithTag("import_error_retry_button")
            .assertIsDisplayed()
            .performClick()
        composeTestRule.onNodeWithTag("import_error_reselect_button")
            .assertIsDisplayed()
            .performClick()
        composeTestRule.onNodeWithTag("import_error_close_button")
            .assertIsDisplayed()
            .performClick()

        assertEquals(1, retryClicks)
        assertEquals(1, chooseFileClicks)
        assertEquals(1, closeClicks)
    }

    @Test
    fun blankTechnicalMessageHidesDetailsToggle() {
        composeTestRule.setContent {
            MyApplicationTheme {
                ImportErrorCard(
                    reason = StudyImportFailureReason.EMPTY_FILE,
                    technicalMessage = "   "
                )
            }
        }

        composeTestRule.onNodeWithTag("import_error_title")
            .assertTextContains("Backup File Is Empty")
        composeTestRule.onNodeWithTag("import_error_details_toggle").assertDoesNotExist()
        composeTestRule.onNodeWithTag("import_error_technical_message").assertDoesNotExist()
    }
}

package com.example

import android.app.Application
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.model.UserProfileEntity
import com.example.data.preferences.ThemeMode
import com.example.data.preferences.ThemePreferencesRepository
import com.example.data.repository.StudyRepository
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.SlateDarkBackground
import com.example.ui.theme.SlateLightBackground
import com.example.viewmodel.StudyViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ThemePreferenceTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var database: AppDatabase
    private lateinit var repository: StudyRepository
    private val dataStoreScopes = mutableListOf<CoroutineScope>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = StudyRepository(database)
    }

    @After
    fun tearDown() {
        dataStoreScopes.forEach { it.cancel() }
        dataStoreScopes.clear()
        database.close()
    }

    private fun createIsolatedPrefsRepository(file: File): ThemePreferencesRepository {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStoreScopes += scope
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file }
        )
        return ThemePreferencesRepository(dataStore)
    }

    @Test
    fun `theme mode resolves dark flag correctly across system states`() {
        assertFalse(ThemeMode.LIGHT.resolveDarkTheme(systemInDarkTheme = true))
        assertFalse(ThemeMode.LIGHT.resolveDarkTheme(systemInDarkTheme = false))
        assertTrue(ThemeMode.DARK.resolveDarkTheme(systemInDarkTheme = false))
        assertTrue(ThemeMode.DARK.resolveDarkTheme(systemInDarkTheme = true))
        assertTrue(ThemeMode.SYSTEM.resolveDarkTheme(systemInDarkTheme = true))
        assertFalse(ThemeMode.SYSTEM.resolveDarkTheme(systemInDarkTheme = false))
    }

    @Test
    fun `storage parsing defaults safely to system on blank or unknown values`() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageValue(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageValue("  "))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageValue("HIGH_CONTRAST"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromStorageValue("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromStorageValue("DARK"))
    }

    @Test
    fun `theme preference persists across repository and DataStore instances`() = runBlocking {
        val prefsFile = File(tempFolder.root, "persist_repo.preferences_pb")

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds1 = PreferenceDataStoreFactory.create(scope = scope1, produceFile = { prefsFile })
        val repo1 = ThemePreferencesRepository(ds1)

        assertEquals(ThemeMode.SYSTEM, repo1.themeModeFlow.first())
        repo1.setThemeMode(ThemeMode.LIGHT)
        assertEquals(ThemeMode.LIGHT, repo1.themeModeFlow.first())
        repo1.setThemeMode(ThemeMode.DARK)
        assertEquals(ThemeMode.DARK, repo1.themeModeFlow.first())
        scope1.cancel()

        val repo2 = createIsolatedPrefsRepository(prefsFile)
        assertEquals(ThemeMode.DARK, repo2.themeModeFlow.first())
    }

    @Test
    fun `corrupt or unknown persisted preference falls back cleanly to system`() = runBlocking {
        val prefsFile = File(tempFolder.root, "unknown_pref.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStoreScopes += scope
        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { prefsFile })
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("app_theme_mode")] = "UNKNOWN_VALUE"
        }
        val repo = ThemePreferencesRepository(dataStore)
        assertEquals(ThemeMode.SYSTEM, repo.themeModeFlow.first())
    }

    @Test
    fun `settings UI switches between light and dark theme and persists across recreated ViewModel`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefsFile = File(tempFolder.root, "viewmodel_ui_theme.preferences_pb")

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore1 = PreferenceDataStoreFactory.create(scope = scope1, produceFile = { prefsFile })
        val prefsRepo1 = ThemePreferencesRepository(dataStore1)
        val viewModel1 = StudyViewModel(
            application = app,
            repository = repository,
            autoInitialize = false,
            themePreferencesRepository = prefsRepo1
        )

        var renderedBackground: Color? = null
        val sampleProfile = UserProfileEntity(id = 1L, displayName = "Aarav", onboardingCompleted = true)

        composeTestRule.setContent {
            val activeMode by viewModel1.themeMode.collectAsStateWithLifecycle()
            MyApplicationTheme(darkTheme = activeMode.resolveDarkTheme(systemInDarkTheme = true)) {
                renderedBackground = MaterialTheme.colorScheme.background
                SettingsScreen(
                    profile = sampleProfile,
                    onUpdateProfile = {},
                    onResetOnboarding = {},
                    themeMode = activeMode,
                    onSelectThemeMode = { viewModel1.setThemeMode(it) }
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("settings_appearance_card").assertIsDisplayed()
        assertEquals(SlateDarkBackground, renderedBackground)

        // Switch to Light theme via Settings UI
        composeTestRule.onNodeWithTag("theme_option_light").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            viewModel1.themeMode.value == ThemeMode.LIGHT &&
                renderedBackground == SlateLightBackground
        }
        composeTestRule.onNodeWithTag("settings_theme_status")
            .assertTextContains("Bright daylight palette", substring = true)

        // Switch to Dark theme via Settings UI
        composeTestRule.onNodeWithTag("theme_option_dark").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            viewModel1.themeMode.value == ThemeMode.DARK &&
                renderedBackground == SlateDarkBackground
        }
        composeTestRule.onNodeWithTag("settings_theme_status")
            .assertTextContains("Deep obsidian slate", substring = true)

        // Switch back to Light so recreated ViewModel observes LIGHT on next launch
        composeTestRule.onNodeWithTag("theme_option_light").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            viewModel1.themeMode.value == ThemeMode.LIGHT &&
                renderedBackground == SlateLightBackground
        }
        assertEquals(ThemeMode.LIGHT, runBlocking { prefsRepo1.themeModeFlow.first() })
        scope1.cancel()

        // Recreate repository & ViewModel from the same persisted DataStore file
        val prefsRepo2 = createIsolatedPrefsRepository(prefsFile)
        val viewModel2 = StudyViewModel(
            application = app,
            repository = repository,
            autoInitialize = false,
            themePreferencesRepository = prefsRepo2
        )
        assertEquals(ThemeMode.LIGHT, runBlocking { prefsRepo2.themeModeFlow.first() })

        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            viewModel2.themeMode.value == ThemeMode.LIGHT
        }
        assertEquals(ThemeMode.LIGHT, viewModel2.themeMode.value)
    }
}

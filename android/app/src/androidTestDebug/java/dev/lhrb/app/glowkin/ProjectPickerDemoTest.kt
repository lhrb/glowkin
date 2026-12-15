package dev.lhrb.app.glowkin

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import org.junit.Rule
import org.junit.Test

class ProjectPickerDemoTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun openProjectIsAgentsOnlyAndOpeningANestedFolderRefreshesTheList() {
        ActivityScenario.launch(ProjectPickerDemoActivity::class.java).use {
            compose.onNodeWithText("Terminals").performClick()
            compose.onNodeWithText("Open project").assertDoesNotExist()
            compose.onNodeWithText("Agents").performClick()
            compose.onNodeWithText("Open project").performClick()
            compose.onNodeWithText("~/workspace").assertIsDisplayed()
            compose.onNodeWithText("sample-app").performClick()
            compose.onNodeWithContentDescription("Parent folder").performClick()
            compose.onNodeWithText("~/workspace").assertIsDisplayed()
            compose.onNodeWithText("sample-app").performClick()
            compose.onNodeWithText("tools").performClick()
            compose.onNodeWithText("~/workspace/sample-app/tools").assertIsDisplayed()
            compose.onNodeWithText("Open").performClick()
            compose.onNodeWithText("Pi · tools", substring = true).assertIsDisplayed()
        }
    }

    @Test fun uncertainLaunchAndSelectedFolderSurviveActivityRecreation() {
        ActivityScenario.launch(ProjectPickerDemoActivity::class.java).use { scenario ->
            compose.onNodeWithText("Open project").performClick()
            compose.onNodeWithText("uncertain-launch").performClick()
            scenario.recreate()
            compose.onNodeWithText("~/workspace/uncertain-launch").assertIsDisplayed()
            compose.onNodeWithText("Open").performClick()
            scenario.recreate()
            compose.onNodeWithText("Couldn't confirm", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Open").assertIsNotEnabled()
        }
    }
}

package com.alondra1.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.TestApp
import com.alondra1.app.auth.Entitlements
import com.alondra1.app.auth.HostedUsageSection
import com.alondra1.app.auth.usageFraction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Settings → Account & Cloud shows the Free plan's hosted tasks and storage (PLAN-LIM-01) as accessible meters; paid plans show none. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class, qualifiers = "w411dp-h891dp")
class HostedUsageUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun plan(limitTasks: Long?, limitBytes: Long?, usedTasks: Long, usedBytes: Long) = Entitlements(
        plan = "free", planName = "Free", state = "inactive", sync = true, syncWrite = true, archive = false, effectiveUntil = null,
        manageBilling = true, limitTasks = limitTasks, limitBytes = limitBytes, usedTasks = usedTasks, usedBytes = usedBytes)

    @Test fun freeShowsTasksAndStorageUsedOfTheLimit() {
        rule.setContent { MaterialTheme { HostedUsageSection(plan(10_000, 50_000_000, 1_234, 12_000_000)) } }
        rule.onNodeWithTag("usageTasks", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1,234 of 10,000 tasks"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(0.1234f, 0f..1f)))
        rule.onNodeWithTag("usageStorage", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Cloud storage")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "12 MB of 50 MB used"))
    }

    @Test fun aFullLimitSaysWhatHappensAndHowToFreeRoom() {
        rule.setContent { MaterialTheme { HostedUsageSection(plan(10_000, 50_000_000, 10_000, 100)) } }
        rule.onNodeWithTag("usageTasks", useUnmergedTree = true).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            "10,000 of 10,000 tasks Full. New items stay on this device; deleting tasks, notes or pictures frees room."))
    }

    @Test fun paidPlansShowNoUsage() {
        rule.setContent { MaterialTheme { HostedUsageSection(plan(null, null, 20_000, 2_000_000_000)) } }
        rule.onNodeWithTag("hostedUsage").assertDoesNotExist()
    }

    @Test fun overTheLimitIsShownFull() {
        assertEquals(1f, usageFraction(12_000, 10_000))
        assertEquals(0f, usageFraction(5, 0))
    }
}

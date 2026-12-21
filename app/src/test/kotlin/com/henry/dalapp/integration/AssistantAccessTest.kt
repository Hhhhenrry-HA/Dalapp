package com.henry.dalapp.integration

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantAccessTest {
    @Test fun assistantStartsDisabledAndRetainsOnlyTheExplicitSystemChoice() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertFalse(AssistantPreferences.systemEnabled(context))
        assertTrue(FloatingAssistantService.state.value == FloatingAssistantState.Off)

        AssistantPreferences.setSystemEnabled(context, true)
        assertTrue(AssistantPreferences.systemEnabled(context))
        assertTrue(FloatingAssistantService.state.value == FloatingAssistantState.Off)

        AssistantPreferences.setSystemEnabled(context, false)
        assertFalse(AssistantPreferences.systemEnabled(context))
    }
}

package com.openlumen.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.google.common.truth.Truth.assertThat
import com.openlumen.R
import com.openlumen.ui.ComposeSemantics
import com.openlumen.ui.theme.OpenLumenTheme
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** The Home card for the notification's pause, on its own. */
@RunWith(RobolectricTestRunner::class)
class PausedCardTest {

    private var resumes = 0

    @Test fun `says the filter is paused and resume ends it once per tap`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            OpenLumenTheme(darkTheme = true) {
                PausedCard(pausedUntilMs = System.currentTimeMillis() + 15 * 60_000L, onResume = { resumes++ })
            }
        }
        ComposeSemantics.settle()

        assertThat(ComposeSemantics.texts(activity)).contains(activity.getString(R.string.home_paused_title))
        ComposeSemantics.click(activity, activity.getString(R.string.notif_action_resume))
        assertThat(resumes).isEqualTo(1)
    }
}

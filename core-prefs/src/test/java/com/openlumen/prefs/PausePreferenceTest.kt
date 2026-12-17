package com.openlumen.prefs

import android.net.Uri
import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * The notification's pause is minutes long and belongs to this phone: an
 * export leaves it out, an import keeps the one already here, and switching
 * the filter on ends it.
 */
@RunWith(RobolectricTestRunner::class)
class PausePreferenceTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val store by lazy { PreferencesStore(context, setOf("night", "amber")) }

    @Test fun `paused only before the end`() {
        val p = Preferences(pausedUntilMs = 1_000L)
        assertThat(p.isPausedAt(999L)).isTrue()
        assertThat(p.isPausedAt(1_000L)).isFalse()
        assertThat(Preferences().isPausedAt(0L)).isFalse()
    }

    @Test fun `switching the filter on ends a pause`() {
        val paused = Preferences(enabled = false, pausedUntilMs = Long.MAX_VALUE)
        assertThat(paused.withFilterEnabled(true).pausedUntilMs).isEqualTo(0L)
    }

    @Test fun `an export leaves the pause out and an import keeps the one already here`() {
        runBlocking { store.update { it.copy(dim = 0.3f, pausedUntilMs = 123_456L) } }
        val out = ByteArrayOutputStream()
        val exportUri = Uri.parse("content://test/pause-export.json")
        shadowOf(context.contentResolver).registerOutputStream(exportUri, out)
        runBlocking { store.exportTo(exportUri) }
        val exported = out.toString(Charsets.UTF_8.name())
        assertThat(exported).contains("\"pausedUntilMs\": 0")
        assertThat(exported).contains("\"dim\": 0.3")

        val foreign = exported.replace("\"pausedUntilMs\": 0", "\"pausedUntilMs\": 999")
        assertThat(foreign).isNotEqualTo(exported)
        val importUri = Uri.parse("content://test/pause-import.json")
        shadowOf(context.contentResolver).registerInputStream(importUri, foreign.byteInputStream(Charsets.UTF_8))
        assertThat(runBlocking { store.importFrom(importUri) }.isSuccess).isTrue()
        assertThat(runBlocking { store.flow.first() }.pausedUntilMs).isEqualTo(123_456L)
    }
}

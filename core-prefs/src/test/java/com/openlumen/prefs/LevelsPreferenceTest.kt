package com.openlumen.prefs

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.common.truth.Truth.assertThat
import com.openlumen.engine.LumenMatrix
import com.openlumen.engine.Presets
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * #34. The black and white points are two floats in the stored blob, so they
 * get what every other stored float gets: a read that turns a hand edit, a
 * corrupt file or a newer build's value into a safe pair, defaults for a blob
 * written before they existed, and a place in profiles, packs and the
 * direct-boot mirror.
 */
@RunWith(RobolectricTestRunner::class)
class LevelsPreferenceTest {

    private val eps = 1e-4f
    private val context get() = RuntimeEnvironment.getApplication()
    private val store by lazy { PreferencesStore(context, setOf("night", "amber")) }

    /** The store's own settings, so NaN can be written the way a bad blob holds it. */
    private val json = Json {
        ignoreUnknownKeys = true
        allowSpecialFloatingPointValues = true
    }

    private fun seed(raw: String) = runBlocking {
        context.dataStore.edit { it[stringPreferencesKey("prefs-v1")] = raw }
    }

    private fun load(raw: String): Preferences {
        seed(raw)
        return runBlocking { store.flow.first() }
    }

    @Test fun `a stored pair that is not a number reads as the defaults`() {
        val loaded = load("""{"schemaVersion":3,"activePresetKey":"amber","blackPoint":NaN,"whitePoint":NaN}""")

        // The blob decoded rather than being thrown away as corrupt, which
        // would also have given the defaults.
        assertThat(loaded.activePresetKey).isEqualTo("amber")
        assertThat(loaded.blackPoint).isEqualTo(0f)
        assertThat(loaded.whitePoint).isEqualTo(1f)
    }

    @Test fun `a negative black point and a white point past 1 are pulled back in`() {
        val loaded = load("""{"schemaVersion":3,"activePresetKey":"amber","blackPoint":-0.3,"whitePoint":7.0}""")

        assertThat(loaded.activePresetKey).isEqualTo("amber")
        assertThat(loaded.blackPoint).isEqualTo(0f)
        assertThat(loaded.whitePoint).isEqualTo(1f)
    }

    @Test fun `a black point past half is capped at half`() {
        val loaded = load("""{"schemaVersion":3,"blackPoint":0.9,"whitePoint":1.0}""")

        assertThat(loaded.blackPoint).isEqualTo(0.5f)
        assertThat(loaded.whitePoint).isEqualTo(1f)
    }

    @Test fun `an inverted pair keeps the black point and lifts the white point clear of it`() {
        val loaded = load("""{"schemaVersion":3,"blackPoint":0.3,"whitePoint":0.1}""")

        assertThat(loaded.blackPoint).isEqualTo(0.3f)
        assertThat(loaded.whitePoint).isWithin(eps).of(0.31f)
        assertThat(loaded.whitePoint - loaded.blackPoint).isAtLeast(0.01f - eps)
    }

    @Test fun `a blob from before levels reads as the defaults and renders as before`() {
        val loaded = load("""{"schemaVersion":3,"activePresetKey":"amber","contrast":1.3}""")

        assertThat(loaded.blackPoint).isEqualTo(0f)
        assertThat(loaded.whitePoint).isEqualTo(1f)
        val matrix = loaded.effectiveMatrix()
        assertThat(matrix.hasLevels).isFalse()
        assertThat(matrix).isEqualTo(Preferences(activePresetKey = "amber", contrast = 1.3f).effectiveMatrix())
        // And plain decoding of an empty object, the shape kotlinx fills in.
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(Preferences.serializer(), "{}")
        assertThat(decoded.blackPoint).isEqualTo(0f)
        assertThat(decoded.whitePoint).isEqualTo(1f)
        assertThat(json.decodeFromString(MatrixDto.serializer(), "{}").whitePoint).isEqualTo(1f)
    }

    @Test fun `saved profiles and the custom matrix are read through the same rule`() {
        val bad = Profiles.snapshot(Preferences()).copy(blackPoint = 0.9f, whitePoint = Float.NaN)
        // Every field written, the schema version included, so the read is
        // the current-version path rather than a migration.
        val raw = Json(json) { encodeDefaults = true }.encodeToString(
            Preferences.serializer(),
            Preferences(
                savedProfiles = listOf(NamedProfile(name = "Reading", snapshot = bad)),
                customMatrix = MatrixDto(blackPoint = -1f, whitePoint = 0f)
            )
        )

        val loaded = load(raw)

        assertThat(loaded.savedProfiles).hasSize(1)
        val snapshot = loaded.savedProfiles.single().snapshot
        assertThat(snapshot.blackPoint).isEqualTo(0.5f)
        assertThat(snapshot.whitePoint).isEqualTo(1f)
        assertThat(loaded.customMatrix.blackPoint).isEqualTo(0f)
        assertThat(loaded.customMatrix.whitePoint).isWithin(eps).of(0.01f)
    }

    @Test fun `a write is held to the same rule`() {
        runBlocking { store.update { it.copy(blackPoint = 0.7f, whitePoint = 0.2f) } }
        val stored = runBlocking { store.flow.first() }

        assertThat(stored.blackPoint).isEqualTo(0.5f)
        assertThat(stored.whitePoint).isWithin(eps).of(0.51f)
    }

    @Test fun `the setters clamp and ignore a value that is not a number`() {
        val start = Preferences(blackPoint = 0.1f, whitePoint = 0.6f)

        assertThat(start.withBlackPoint(Float.NaN)).isSameInstanceAs(start)
        assertThat(start.withWhitePoint(Float.NaN)).isSameInstanceAs(start)
        assertThat(start.withLevels(0.2f, Float.NaN)).isSameInstanceAs(start)

        assertThat(start.withBlackPoint(-1f).blackPoint).isEqualTo(0f)
        assertThat(start.withBlackPoint(0.8f).blackPoint).isEqualTo(0.5f)
        assertThat(start.withWhitePoint(2f).whitePoint).isEqualTo(1f)
        assertThat(start.withWhitePoint(0f).whitePoint).isWithin(eps).of(0.11f)
        // Raising the black point past the white point carries the white point up.
        val pushed = start.withBlackPoint(0.7f)
        assertThat(pushed.blackPoint).isEqualTo(0.5f)
        assertThat(pushed.whitePoint).isEqualTo(0.6f)
        val carried = Preferences(blackPoint = 0f, whitePoint = 0.02f).withBlackPoint(0.3f)
        assertThat(carried.whitePoint).isWithin(eps).of(0.31f)
        assertThat(start.withLevels(0.05f, 0.02f).whitePoint).isWithin(eps).of(0.06f)
    }

    @Test fun `profiles keep both points`() {
        val saved = Profiles.snapshot(Preferences(activePresetKey = "night", blackPoint = 0.1f, whitePoint = 0.4f))
        val restored = Profiles.apply(Preferences(), saved)

        assertThat(saved.blackPoint).isEqualTo(0.1f)
        assertThat(saved.whitePoint).isEqualTo(0.4f)
        assertThat(restored.blackPoint).isEqualTo(0.1f)
        assertThat(restored.whitePoint).isEqualTo(0.4f)

        // Through the file a backup or a preset pack writes.
        val pack = PresetPack(profiles = listOf(NamedProfile(name = "Night reading", snapshot = saved)))
        val reread = json.decodeFromString(PresetPack.serializer(), json.encodeToString(PresetPack.serializer(), pack))
        assertThat(reread.profiles.single().snapshot.blackPoint).isEqualTo(0.1f)
        assertThat(reread.profiles.single().snapshot.whitePoint).isEqualTo(0.4f)
    }

    @Test fun `a profile saved before levels restores the defaults`() {
        val old = json.encodeToString(ProfileSnapshot.serializer(), Profiles.snapshot(Preferences()))
            .replace(""","blackPoint":0.0""", "")
            .replace(""","whitePoint":1.0""", "")
            .replace(""""blackPoint":0.0,""", "")
            .replace(""""whitePoint":1.0,""", "")
        assertThat(old).doesNotContain("Point")

        val restored = Profiles.apply(
            Preferences(blackPoint = 0.2f, whitePoint = 0.5f),
            json.decodeFromString(ProfileSnapshot.serializer(), old)
        )

        assertThat(restored.blackPoint).isEqualTo(0f)
        assertThat(restored.whitePoint).isEqualTo(1f)
    }

    @Test fun `the effective matrix carries the points to the driver`() {
        val m = Preferences(activePresetKey = "night", blackPoint = 0.1f, whitePoint = 0.6f).effectiveMatrix()

        assertThat(m.blackPoint).isEqualTo(0.1f)
        assertThat(m.whitePoint).isEqualTo(0.6f)
        assertThat(m.hasLevels).isTrue()
        // The tint itself is untouched; the stretch is a stage of its own.
        assertThat(m.r).isWithin(eps).of(Presets.NIGHT.r)
        assertThat(m.g).isWithin(eps).of(Presets.NIGHT.g)
        assertThat(m.b).isWithin(eps).of(Presets.NIGHT.b)

        // The stored form keeps them, and a stored pair out of range comes
        // back as the safe one.
        assertThat(m.toDto().toMatrix().blackPoint).isEqualTo(0.1f)
        assertThat(m.toDto().toMatrix().whitePoint).isEqualTo(0.6f)
        val bad = m.toDto().copy(blackPoint = Float.NaN, whitePoint = 0.001f).toMatrix()
        assertThat(bad.blackPoint).isEqualTo(0f)
        assertThat(bad.whitePoint).isWithin(eps).of(0.01f)
    }

    @Test fun `the defaults add nothing to the effective matrix`() {
        for (key in listOf("night", "amber", "gray", "protan", "custom")) {
            val m = Preferences(activePresetKey = key, contrast = 1.2f, grayscale = key == "amber").effectiveMatrix()
            assertThat(m.hasLevels).isFalse()
            assertThat(m.blackPoint).isEqualTo(0f)
            assertThat(m.whitePoint).isEqualTo(1f)
        }
    }

    @Test fun `the Off preset stays off with levels set`() {
        val m = Preferences(activePresetKey = Preferences.OFF_PRESET_KEY, blackPoint = 0.2f, whitePoint = 0.5f)
            .effectiveMatrix()

        assertThat(m).isEqualTo(LumenMatrix.IDENTITY)
    }

    @Test fun `the direct boot mirror keeps a safe pair`() = runBlocking {
        val state = DirectBootState(
            enabled = true,
            active = true,
            matrix = MatrixDto(blackPoint = 0.9f, whitePoint = Float.NaN)
        )
        val out = ByteArrayOutputStream()
        DirectBootStateSerializer.writeTo(state, out)
        val decoded = DirectBootStateSerializer.readFrom(ByteArrayInputStream(out.toByteArray()))

        assertThat(decoded.matrix.blackPoint).isEqualTo(0.5f)
        assertThat(decoded.matrix.whitePoint).isEqualTo(1f)

        val kept = DirectBootState(enabled = true, active = true, matrix = MatrixDto(blackPoint = 0.1f, whitePoint = 0.4f))
        val out2 = ByteArrayOutputStream()
        DirectBootStateSerializer.writeTo(kept, out2)
        val decoded2 = DirectBootStateSerializer.readFrom(ByteArrayInputStream(out2.toByteArray()))
        assertThat(decoded2.matrix.blackPoint).isEqualTo(0.1f)
        assertThat(decoded2.matrix.whitePoint).isEqualTo(0.4f)
    }
}

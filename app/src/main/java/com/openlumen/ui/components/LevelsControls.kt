package com.openlumen.ui.components

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openlumen.R
import com.openlumen.engine.BLACK_POINT_MAX
import com.openlumen.engine.LEVELS_MIN_GAP
import com.openlumen.engine.safeLevels
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One step of the fine-adjust buttons, and the grid both sliders snap to. */
internal const val LEVELS_STEP: Float = 0.01f

/**
 * A level snapped to the 1 percent grid the sliders and buttons share.
 * Dividing by 100 rather than multiplying by the step lands on the same float
 * as the written literal, so 2 percent is exactly `0.02f`.
 */
internal fun snapLevel(value: Float): Float = (value * 100f).roundToInt() / 100f

/**
 * The white point a slider position stands for. The scale is squared, so the
 * bottom of the range, where a white point of 0.02 lives, gets about a tenth
 * of the track instead of the one percent a straight scale would give it.
 */
internal fun whitePointAt(position: Float): Float {
    val p = position.coerceIn(0f, 1f)
    return snapLevel(LEVELS_MIN_GAP + (1f - LEVELS_MIN_GAP) * p * p).coerceIn(LEVELS_MIN_GAP, 1f)
}

/** The inverse of [whitePointAt], for drawing the thumb at a stored value. */
internal fun whitePointPosition(whitePoint: Float): Float =
    sqrt(((whitePoint - LEVELS_MIN_GAP) / (1f - LEVELS_MIN_GAP)).coerceIn(0f, 1f))

/**
 * Black and white points (#34), under Contrast on Home.
 *
 * Both sliders snap to whole percents and each has a 1 percent step pair, so
 * a white point of 2 percent is two taps from the bottom. Every change goes
 * through [safeLevels], the same rule the stored preferences and the
 * automation commands use, so the black point carries the white point up with
 * it rather than inverting the pair. [offsetSupported] is false when the
 * driver that will run cannot show levels at all, and null while that is not
 * known yet, so the note only appears when it is true.
 */
@Composable
internal fun LevelsControls(
    blackPoint: Float,
    whitePoint: Float,
    offsetSupported: Boolean?,
    onLevelsChange: (blackPoint: Float, whitePoint: Float) -> Unit
) {
    val context = LocalContext.current
    var blackDraft by rememberSaveable { mutableFloatStateOf(blackPoint) }
    var whiteDraft by rememberSaveable { mutableFloatStateOf(whitePoint) }
    LaunchedEffect(blackPoint) { blackDraft = blackPoint }
    LaunchedEffect(whitePoint) { whiteDraft = whitePoint }

    fun draft(black: Float, white: Float) {
        val (b, w) = safeLevels(black, white)
        blackDraft = b
        whiteDraft = w
    }

    fun commit(black: Float, white: Float) {
        draft(black, white)
        onLevelsChange(blackDraft, whiteDraft)
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.home_levels_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
            LumenTextButton(
                onClick = {
                    commit(0f, 1f)
                    Toast.makeText(
                        context,
                        context.getString(R.string.home_levels_reset_done),
                        Toast.LENGTH_SHORT
                    ).show()
                },
                enabled = blackDraft != 0f || whiteDraft != 1f
            ) {
                Text(stringResource(R.string.home_levels_reset))
            }
        }
        Text(
            stringResource(R.string.home_levels_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (offsetSupported == false) {
            Text(
                stringResource(R.string.home_levels_unsupported),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        LevelRow(
            name = stringResource(R.string.home_black_point),
            value = blackDraft,
            position = blackDraft / BLACK_POINT_MAX,
            onPositionChange = { draft(snapLevel(it * BLACK_POINT_MAX), whiteDraft) },
            onFinished = { onLevelsChange(blackDraft, whiteDraft) },
            decreaseLabel = stringResource(R.string.home_black_point_decrease),
            increaseLabel = stringResource(R.string.home_black_point_increase),
            canDecrease = blackDraft > 0f,
            canIncrease = blackDraft < BLACK_POINT_MAX,
            onStep = { step -> commit(snapLevel(blackDraft + step), whiteDraft) }
        )
        LevelRow(
            name = stringResource(R.string.home_white_point),
            value = whiteDraft,
            position = whitePointPosition(whiteDraft),
            onPositionChange = { draft(blackDraft, whitePointAt(it)) },
            onFinished = { onLevelsChange(blackDraft, whiteDraft) },
            decreaseLabel = stringResource(R.string.home_white_point_decrease),
            increaseLabel = stringResource(R.string.home_white_point_increase),
            canDecrease = whiteDraft > blackDraft + LEVELS_MIN_GAP + LEVELS_STEP / 2f,
            canIncrease = whiteDraft < 1f,
            onStep = { step -> commit(blackDraft, snapLevel(whiteDraft + step)) }
        )
    }
}

@Composable
private fun LevelRow(
    name: String,
    value: Float,
    position: Float,
    onPositionChange: (Float) -> Unit,
    onFinished: () -> Unit,
    decreaseLabel: String,
    increaseLabel: String,
    canDecrease: Boolean,
    canIncrease: Boolean,
    onStep: (Float) -> Unit
) {
    val percent = (value * 100f).roundToInt()
    val state = stringResource(R.string.home_percent_state, percent)
    // Name and value are the slider's own semantics, so the visible labels
    // stay out of the TalkBack order, as on the sliders above.
    Text(
        name,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.clearAndSetSemantics {}
    )
    Text(
        stringResource(R.string.home_percent_value, percent),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clearAndSetSemantics {}
    )
    Slider(
        value = position.coerceIn(0f, 1f),
        onValueChange = onPositionChange,
        onValueChangeFinished = onFinished,
        valueRange = 0f..1f,
        modifier = Modifier.labeledSliderSemantics(name = name, valueDescription = state),
        colors = lumenSliderColors()
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        LumenOutlinedButton(
            onClick = { onStep(-LEVELS_STEP) },
            enabled = canDecrease,
            modifier = Modifier
                .widthIn(min = 56.dp)
                .semantics { contentDescription = decreaseLabel }
        ) {
            Text("−", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.clearAndSetSemantics {})
        }
        Text(
            stringResource(R.string.home_levels_fine_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        LumenOutlinedButton(
            onClick = { onStep(LEVELS_STEP) },
            enabled = canIncrease,
            modifier = Modifier
                .widthIn(min = 56.dp)
                .semantics { contentDescription = increaseLabel }
        ) {
            Text("+", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.clearAndSetSemantics {})
        }
    }
}

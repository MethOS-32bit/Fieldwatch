package app.fieldwatch.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.fieldwatch.domain.AppSettings
import app.fieldwatch.domain.DistanceGuess
import app.fieldwatch.domain.LanguageText
import app.fieldwatch.domain.Sighting
import app.fieldwatch.domain.Surroundings
import app.fieldwatch.ui.FieldwatchViewModel

/** The surroundings to guess distance with. Null while the switch is off. */
val LocalSurroundings = staticCompositionLocalOf<Surroundings?> { null }

@Composable
fun distanceGuess(device: Sighting): DistanceGuess? =
    LocalSurroundings.current?.let { DistanceGuess.of(device, it) }

/** Settings, Scanning. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistanceCard(settings: AppSettings, vm: FieldwatchViewModel) {
    SectionCard(LanguageText.text("distance.title")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(LanguageText.text("distance.show"), Modifier.weight(1f))
            FieldwatchSwitch(
                settings.showDistance,
                { on -> vm.updateSettings { it.copy(showDistance = on) } },
            )
        }
        Text(LanguageText.text("distance.surroundings"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surroundings.entries.forEach { choice ->
                FieldwatchFilterChip(
                    selected = settings.surroundings == choice,
                    onClick = { vm.updateSettings { it.copy(surroundings = choice) } },
                    enabled = settings.showDistance,
                    label = { Text(choice.label()) },
                )
            }
        }
        Text(
            LanguageText.text("distance.note"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

package app.fieldwatch.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.fieldwatch.FieldwatchApp
import app.fieldwatch.domain.AppSettings
import app.fieldwatch.domain.BiscuitListen
import app.fieldwatch.domain.LanguageText
import app.fieldwatch.domain.biscuitSource
import app.fieldwatch.ui.FieldwatchViewModel
import app.fieldwatch.ui.component.FieldwatchActionButton
import app.fieldwatch.ui.component.FieldwatchFilterChip
import app.fieldwatch.ui.component.FieldwatchSwitch
import app.fieldwatch.ui.component.SectionCard

/** Settings, Scanning: choose a Biscuit and hear through it instead of this phone. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BiscuitCard(settings: AppSettings, vm: FieldwatchViewModel) {
    val radio = (LocalContext.current.applicationContext as FieldwatchApp).biscuit
    val state by radio.state.collectAsStateWithLifecycle()
    val chosen = settings.biscuitAddress
    SectionCard(LanguageText.text("biscuit.title")) {
        if (chosen.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(LanguageText.text("biscuit.use"), Modifier.weight(1f))
                FieldwatchSwitch(
                    settings.biscuitOn,
                    { on -> vm.updateSettings { it.copy(biscuitOn = on) } },
                )
            }
            Text(chosen, fontFamily = FontFamily.Monospace)
            if (settings.biscuitSource() != null) {
                Text(state.line())
                if (state.records > 0L) {
                    Text(LanguageText.text("biscuit.records") + "  ·  " + state.records)
                    Text(state.rateLine())
                }
                if (state.refusal.isNotBlank()) {
                    Text(LanguageText.text("biscuit.refused") + " " + state.refusal)
                }
                Text(LanguageText.text("biscuit.listen"))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BiscuitListen.entries.forEach { choice ->
                        FieldwatchFilterChip(
                            selected = settings.biscuitListen == choice,
                            onClick = { vm.updateSettings { it.copy(biscuitListen = choice) } },
                            label = { Text(choice.label()) },
                        )
                    }
                }
                Text(
                    LanguageText.text(
                        if (settings.biscuitListen == BiscuitListen.CLIENTS) "biscuit.listen.clients.note"
                        else "biscuit.listen.note",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(LanguageText.text("biscuit.fill"), Modifier.weight(1f))
                    FieldwatchSwitch(
                        settings.biscuitFill,
                        { on -> vm.updateSettings { it.copy(biscuitFill = on) } },
                        enabled = settings.biscuitListen.bluetooth,
                    )
                }
                if (settings.biscuitFill && settings.biscuitListen.bluetooth) Text(state.filledLine())
                Text(
                    LanguageText.text("biscuit.fill.note"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = {
                vm.updateSettings { it.copy(biscuitOn = false, biscuitAddress = "") }
            }) { Text(LanguageText.text("biscuit.forget")) }
        } else {
            Text(LanguageText.text("biscuit.none"))
            FieldwatchActionButton(
                onClick = { radio.find() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.finding,
            ) {
                Text(LanguageText.text(if (state.finding) "biscuit.finding" else "biscuit.find"))
            }
            // Every Biscuit has the same name, so the address and the signal tell them apart.
            state.found.forEach { found ->
                TextButton(
                    onClick = {
                        vm.updateSettings { it.copy(biscuitOn = true, biscuitAddress = found.address) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("${found.address}  ·  ${found.rssi} dBm", fontFamily = FontFamily.Monospace)
                }
            }
        }
        listOf("biscuit.note", "biscuit.note.link", "biscuit.limits").forEach { key ->
            Text(
                LanguageText.text(key),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

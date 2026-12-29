package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.panes.Loaded
import eu.wohlben.qits.landing.panes.PaneError
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.FormatStyle

/**
 * One read as a pane: its value through [content], with a thin bar while it is read again and the
 * error above it when that failed; a spinner before the first answer, the error alone without one.
 */
@Composable
fun <T : Any> LoadedPane(loaded: Loaded<T>, onRetry: () -> Unit, content: @Composable (T) -> Unit) {
    Column(modifier = Modifier.fillMaxSize()) {
        if (loaded.loading && loaded.value != null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        loaded.error?.let { error ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ErrorText(errorText(error), modifier = Modifier.weight(1f))
                TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
            }
        }
        when {
            loaded.value != null -> content(loaded.value)
            loaded.loading -> Box(modifier = Modifier.fillMaxSize()) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}

@Composable
fun ErrorText(text: String, modifier: Modifier = Modifier) {
    Text(text = text, modifier = modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

@Composable
fun EmptyNote(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(24.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
fun SectionTitle(text: String) {
    Text(text = text, modifier = Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
}

@Composable
fun Quiet(text: String, modifier: Modifier = Modifier) {
    Text(text = text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A detail's head: Back, the item's id, an optional "Open in the web app" action, and its title. */
@Composable
fun DetailHead(id: String, title: String?, onBack: () -> Unit, onOpenInWeb: (() -> Unit)? = null) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
            Quiet(id, modifier = Modifier.weight(1f))
            onOpenInWeb?.let { open ->
                TextButton(onClick = open) { Text(stringResource(R.string.open_in_web)) }
            }
        }
        title?.let { Text(text = it, style = MaterialTheme.typography.titleLarge) }
    }
}

@Composable
fun errorText(error: PaneError): String = when (error) {
    is PaneError.Refused -> error.message?.let { stringResource(R.string.error_refused_why, error.code, it) }
        ?: stringResource(R.string.error_refused, error.code)
    is PaneError.Failed -> stringResource(R.string.error_failed, error.reason)
}

/** `READY_FOR_DEV` as a person reads it: `Ready for dev`. */
fun words(constant: String): String = constant.lowercase().replace('_', ' ').replaceFirstChar(Char::uppercase)

private val TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

/** An ISO instant in the phone's zone and language; the text itself when it is none. */
fun localTime(instant: String, zone: ZoneId = ZoneId.systemDefault()): String = try {
    TIME.format(Instant.parse(instant).atZone(zone))
} catch (e: DateTimeParseException) {
    instant
}

package net.af0.where

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.af0.where.shared.MR

/** Full-screen list of [libraries]; tapping one shows its license text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LicensesDialog(onDismiss: () -> Unit) {
    var selected by remember { mutableStateOf<Library?>(null) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(enabled = selected != null) { selected = null }
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            selected?.name ?: stringResource(MR.strings.open_source_licenses),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = {
                        if (selected == null) {
                            IconButton(onClick = onDismiss) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(MR.strings.close))
                            }
                        } else {
                            IconButton(onClick = { selected = null }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(MR.strings.back))
                            }
                        }
                    },
                )
            },
        ) { padding ->
            when (val library = selected) {
                null -> LibraryList(padding) { selected = it }
                else -> LicenseText(library, padding)
            }
        }
    }
}

@Composable
private fun LibraryList(
    padding: PaddingValues,
    onSelect: (Library) -> Unit,
) {
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = padding) {
        items(libraries, key = { it.name }) { library ->
            ListItem(
                modifier = Modifier.clickable { onSelect(library) },
                headlineContent = { Text(library.name) },
                supportingContent = { Text("${library.copyright}\n${library.license}") },
            )
        }
    }
}

@Composable
private fun LicenseText(
    library: Library,
    padding: PaddingValues,
) {
    val context = LocalContext.current
    // By paragraph, so that the longest (hundreds of KB) is laid out lazily.
    val paragraphs by produceState(emptyList<String>(), library) {
        value =
            withContext(Dispatchers.IO) {
                val text = context.assets.open("licenses/${library.asset}").bufferedReader().use { it.readText() }
                listOfNotNull(library.name, library.copyright, library.notice) + text.trim('\n').split(Regex("\n\\s*\n"))
            }
    }
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = padding) {
        items(paragraphs) {
            Text(
                it,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

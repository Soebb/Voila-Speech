package app.voilaspeech.translation

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.soebb.tinytranslate.ModelManager
import java.util.Locale

internal object TranslationModels {
    fun prefs(context: Context) = context.getSharedPreferences("translation_models", Context.MODE_PRIVATE)
    val languages: List<String> by lazy {
        ModelManager.supportedLanguages().filter { it.length == 2 && it !in setOf("iw", "in", "nb", "nn") }.sorted()
    }
    fun name(code: String): String = Locale.forLanguageTag(code).getDisplayName(Locale.getDefault())
}

@Composable
internal fun TranslationSettings(onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val prefs = remember { TranslationModels.prefs(context) }
    val models = remember { ModelManager(context) }
    val scope = rememberCoroutineScope()
    var source by rememberSaveable { mutableStateOf(prefs.getString("source", "en") ?: "en") }
    var target by rememberSaveable { mutableStateOf(prefs.getString("target", "fa") ?: "fa") }
    var enabled by rememberSaveable { mutableStateOf(prefs.getBoolean("enabled", false)) }
    var threads by rememberSaveable { mutableIntStateOf(prefs.getInt("threads", 2).coerceIn(1, 8)) }
    var beam by rememberSaveable { mutableIntStateOf(prefs.getInt("beam", 1).coerceIn(1, 4)) }
    var previousFirst by rememberSaveable { mutableStateOf(prefs.getBoolean("previous_first", false)) }
    var picker by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(-1) }
    var error by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    val installed = remember(source, target, revision) { source != target && models.isInstalled(source, target) }
    fun save() {
        prefs.edit().putString("source", source).putString("target", target).putBoolean("enabled", enabled && installed).putInt("threads", threads).putInt("beam", beam).putBoolean("previous_first", previousFirst).apply()
    }
    fun change() {
        enabled = false
        prefs.edit().putBoolean("enabled", false).putString("source", source).putString("target", target).apply()
        error = ""
    }
    AlertDialog(
        onDismissRequest = { if (!busy) { save(); onClose() } },
        title = { Text("Translation models") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("TinyTranslate", style = MaterialTheme.typography.titleMedium)
                Text("Offline translation for floating subtitles.")
                Text("Source: ${TranslationModels.name(source)}", Modifier.fillMaxWidth().clickable(enabled = !busy) { picker = "source" }.padding(8.dp))
                Text("Target: ${TranslationModels.name(target)}", Modifier.fillMaxWidth().clickable(enabled = !busy) { picker = "target" }.padding(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Enable translation")
                    Switch(checked = enabled && installed, enabled = installed && !busy, onCheckedChange = { enabled = it; save() })
                }
                Text("Translation performance", style = MaterialTheme.typography.titleMedium)
                Text("Threads: $threads", Modifier.fillMaxWidth().clickable(enabled = !busy) { picker = "threads" }.padding(8.dp))
                Text("Beam size: $beam", Modifier.fillMaxWidth().clickable(enabled = !busy) { picker = "beam" }.padding(8.dp))
                Text("Sentence translation priority", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (previousFirst) "Previous sentence first" else "Current sentence first",
                    Modifier.fillMaxWidth().clickable(enabled = !busy) { picker = "priority" }.padding(8.dp)
                )
                Text("Restart floating captions to apply changes.")
                when {
                    source == target -> Text("Choose two different languages.")
                    busy -> {
                        if (progress < 0) LinearProgressIndicator() else LinearProgressIndicator(progress = { progress / 100f })
                        Text(if (progress < 0) "Downloading…" else "Downloading: $progress%")
                    }
                    installed -> {
                        Text("Installed")
                        TextButton(onClick = {
                            scope.launch {
                                busy = true; enabled = false
                                prefs.edit().putBoolean("enabled", false).apply()
                                try {
                                    withContext(Dispatchers.IO) { models.deleteLanguage(source); models.deleteLanguage(target) }
                                    revision++
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { error = e.message ?: "Delete failed" }
                                finally { busy = false }
                            }
                        }) { Text("Delete language packs") }
                    }
                    else -> Button(onClick = {
                        busy = true; progress = -1; error = ""
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    models.download(source, target, { _, p -> scope.launch { progress = p } })
                                }
                                revision++
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { error = e.message ?: "Download failed" }
                            finally { busy = false }
                        }
                    }) { Text("Download model") }
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { save(); onClose() }) { Text("Close") } },
    )
    if (picker == "threads" || picker == "beam") {
        val isThreads = picker == "threads"
        AlertDialog(
            onDismissRequest = { picker = "" },
            title = { Text(if (isThreads) "Threads" else "Beam size") },
            text = {
                Column {
                    (1..if (isThreads) 8 else 4).forEach { value ->
                        Text("$value", Modifier.fillMaxWidth().clickable {
                            if (isThreads) threads = value else beam = value
                            picker = ""; save()
                        }.padding(12.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picker = "" }) { Text("Cancel") } },
        )
    }
    if (picker == "priority") {
        AlertDialog(
            onDismissRequest = { picker = "" },
            title = { Text("Sentence translation priority") },
            text = {
                Column {
                    listOf(false, true).forEach { value ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                previousFirst = value
                                picker = ""; save()
                            }.padding(8.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                        ) {
                            RadioButton(selected = previousFirst == value, onClick = null)
                            Text(if (value) "Previous sentence first" else "Current sentence first",
                                Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picker = "" }) { Text("Cancel") } }
        )
    }
    if (picker == "source" || picker == "target") {
        AlertDialog(
            onDismissRequest = { picker = "" },
            title = { Text(if (picker == "source") "Source language" else "Target language") },
            text = {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    items(TranslationModels.languages.sortedBy { TranslationModels.name(it) }) { code ->
                        Text(TranslationModels.name(code), Modifier.fillMaxWidth().clickable {
                            if (picker == "source") source = code else target = code
                            picker = ""; change()
                        }.padding(12.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picker = "" }) { Text("Cancel") } },
        )
    }
}

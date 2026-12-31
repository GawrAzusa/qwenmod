package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRProviderSetting.TinyAsr
import me.rerere.asr.providers.TinyAsrModelManager
import me.rerere.asr.providers.TinyAsrModelState
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.ui.components.SelectTextField
import kotlin.math.roundToInt

private val tinySources = mapOf(
    "auto" to R.string.setting_asr_sense_auto,
    "hf_mirror" to R.string.setting_asr_sense_mirror,
    "huggingface" to R.string.setting_asr_sense_hf,
    "github" to R.string.setting_asr_tiny_github,
)

private val tinyLanguages = mapOf(
    "zh" to R.string.setting_asr_sense_zh,
    "en" to R.string.setting_asr_sense_en,
    "yue" to R.string.setting_asr_sense_yue,
    "ja" to R.string.setting_asr_sense_ja,
    "ko" to R.string.setting_asr_sense_ko,
)

@Composable
private fun TinyChoice(value: String, options: Map<String, Int>, label: Int, select: (String) -> Unit) {
    SelectTextField(
        value = options[value]?.let { stringResource(it) } ?: value,
        label = { Text(stringResource(label)) },
        options = options.keys.toList(),
        onOptionSelected = select,
        optionToString = { stringResource(options.getValue(it)) },
        readOnly = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun TinyAsrModelCard(setting: TinyAsr, update: (ASRProviderSetting) -> Unit) {
    CardGroup {
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_asr_tiny_card)) },
            supportingContent = { Text(stringResource(R.string.setting_asr_tiny_info)) },
        ) { TinyAsrModelControls(setting, update) }
    }
}

private fun Long.mb() = this / 1048576.0

@Composable
private fun TinyAsrModelControls(setting: TinyAsr, update: (ASRProviderSetting) -> Unit) {
    val context = LocalContext.current.applicationContext
    val manager = TinyAsrModelManager
    val states by manager.states.collectAsStateWithLifecycle()
    val state = states[setting.language] ?: TinyAsrModelState.NotDownloaded
    val busy = states.values.any { it is TinyAsrModelState.Downloading }
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context, setting.language) { manager.refresh(context, setting.language) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state !is TinyAsrModelState.Downloading) {
            TinyChoice(setting.downloadSource, tinySources, R.string.setting_asr_sense_source) {
                update(setting.copy(downloadSource = it))
            }
        }
        when (val model = state) {
            is TinyAsrModelState.Downloading -> {
                val fraction = if (model.totalBytes > 0) {
                    (model.downloadedBytes.toDouble() / model.totalBytes).coerceIn(0.0, 1.0)
                } else 0.0
                Text(model.currentFile, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                Text(stringResource(
                    R.string.setting_asr_sense_progress,
                    model.downloadedBytes.mb(),
                    model.totalBytes.mb(),
                    (fraction * 100).toInt(),
                ))
                if (model.downloadedBytes >= model.totalBytes) {
                    Text(stringResource(R.string.setting_asr_sense_installing))
                }
                TextButton(onClick = manager::cancelDownload) {
                    Text(stringResource(R.string.setting_asr_sense_cancel))
                }
            }
            is TinyAsrModelState.Ready -> {
                Text(
                    stringResource(R.string.setting_asr_sense_ready, model.totalBytesOnDisk.mb()),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                )
                if (model.prewarmed && !checking) Text(stringResource(R.string.setting_asr_sense_warmed))
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                FilledTonalButton(enabled = !checking, onClick = {
                    checking = true
                    failure = null
                    scope.launch {
                        try {
                            manager.prewarm(context, setting, verify = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failure = e.message ?: e.toString()
                        } finally {
                            checking = false
                        }
                    }
                }) {
                    Text(stringResource(
                        if (checking) R.string.setting_asr_sense_warming
                        else R.string.setting_asr_sense_warm
                    ))
                }
            }
            TinyAsrModelState.NotDownloaded, is TinyAsrModelState.Error -> {
                if (model is TinyAsrModelState.Error) {
                    Text(
                        stringResource(R.string.setting_asr_sense_error, model.message),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Button(
                    enabled = !busy,
                    onClick = {
                        failure = null
                        manager.downloadModel(context, setting.language, setting.downloadSource)
                    },
                ) {
                    Text(if (model is TinyAsrModelState.Error) {
                        stringResource(R.string.setting_asr_sense_retry)
                    } else {
                        stringResource(R.string.setting_asr_tiny_download, manager.downloadBytes(setting.language).mb())
                    })
                }
            }
        }
        if (state !is TinyAsrModelState.Downloading) {
            TextButton(onClick = { confirm = true }, enabled = !checking) {
                Text(
                    stringResource(
                        if (state is TinyAsrModelState.NotDownloaded) R.string.setting_asr_sense_clear
                        else R.string.setting_asr_sense_delete
                    ),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.setting_asr_sense_delete)) },
        text = { Text(stringResource(R.string.setting_asr_tiny_remove)) },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                manager.deleteModel(context)
            }) { Text(stringResource(R.string.delete)) }
        },
    )
}

internal fun CardGroupScope.tinyAsrItems(setting: TinyAsr, update: (ASRProviderSetting) -> Unit) {
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_asr_sense_language)) },
        supportingContent = { Text(stringResource(R.string.setting_asr_tiny_language_desc)) },
    ) {
        TinyChoice(setting.language, tinyLanguages, R.string.setting_asr_sense_language) {
            update(setting.copy(language = it))
        }
    }
    formItem(headlineContent = { Text(stringResource(R.string.setting_asr_sense_silence, setting.silenceDurationMs)) }) {
        Slider(
            value = setting.silenceDurationMs.toFloat(),
            valueRange = 400f..5000f,
            steps = 45,
            onValueChange = { update(setting.copy(silenceDurationMs = it.roundToInt())) },
        )
    }
    formItem(
        headlineContent = { Text(stringResource(R.string.setting_asr_sense_threshold, setting.vadThreshold)) },
        supportingContent = { Text(stringResource(R.string.setting_asr_sense_sensitivity)) },
    ) {
        Slider(
            value = setting.vadThreshold,
            valueRange = 0.15f..0.85f,
            steps = 69,
            onValueChange = { update(setting.copy(vadThreshold = it)) },
        )
    }
    formItem(headlineContent = { Text(stringResource(R.string.setting_asr_sense_threads, setting.numThreads)) }) {
        Slider(
            value = setting.numThreads.toFloat(),
            valueRange = 1f..4f,
            steps = 2,
            onValueChange = { update(setting.copy(numThreads = it.roundToInt())) },
        )
    }
}

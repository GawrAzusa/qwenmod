package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ServiceTierPreference
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantServiceTier
import me.rerere.rikkahub.ui.components.ai.ModelField
import me.rerere.rikkahub.ui.components.ai.ModelListSheet
import me.rerere.rikkahub.ui.components.ai.rememberModelListState
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantRequestPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val providers by vm.providers.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.assistant_page_tab_request))
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        AssistantRequestContent(
            innerPadding = innerPadding,
            assistant = assistant,
            providers = providers,
            onUpdate = { vm.update(it) }
        )
    }
}

@Composable
internal fun AssistantRequestContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    providers: List<ProviderSetting>,
    onUpdate: (Assistant) -> Unit
) {
    val secondary = rememberModelListState(assistant.voiceFastModelId, providers, ModelType.CHAT)
    ModelListSheet(
        state = secondary,
        onSelect = { onUpdate(assistant.copy(voiceFastModelId = it.id)) },
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .consumeWindowInsets(innerPadding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ServiceTierSelector(
            selected = assistant.serviceTierOverride.preference,
            onFollowModel = { onUpdate(assistant.copy(serviceTierOverride = AssistantServiceTier.FOLLOW_MODEL)) },
            onSelect = { tier ->
                val override = AssistantServiceTier.entries.first { it.preference == tier }
                onUpdate(assistant.copy(serviceTierOverride = override))
            },
        )
        CardGroup {
            formItem(
                headlineContent = { Text(stringResource(R.string.assistant_page_voice_fast_model)) },
                supportingContent = { Text(stringResource(R.string.assistant_page_voice_fast_model_desc)) },
            ) {
                ModelField(
                    model = secondary.currentModel,
                    placeholder = stringResource(R.string.assistant_page_voice_fast_model_disabled),
                    onClick = { secondary.open() },
                    onClear = { onUpdate(assistant.copy(voiceFastModelId = null)) },
                )
            }
            switchItem(
                checked = assistant.shortVoiceLowReasoning,
                onCheckedChange = { onUpdate(assistant.copy(shortVoiceLowReasoning = it)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_short_voice_low)) },
                supportingContent = { Text(stringResource(R.string.assistant_page_short_voice_low_desc)) },
            )
        }

        CustomHeaders(
            headers = assistant.customHeaders,
            onUpdate = {
                onUpdate(
                    assistant.copy(
                        customHeaders = it
                    )
                )
            }
        )

        CustomBodies(
            customBodies = assistant.customBodies,
            onUpdate = {
                onUpdate(
                    assistant.copy(
                        customBodies = it
                    )
                )
            }
        )
    }
}

@Composable
internal fun ServiceTierSelector(
    selected: ServiceTierPreference?,
    supported: List<String> = emptyList(),
    onFollowModel: (() -> Unit)? = null,
    onSelect: (ServiceTierPreference) -> Unit,
) {
    Text(stringResource(R.string.setting_page_speed_tier), style = MaterialTheme.typography.titleSmallEmphasized)
    CardGroup {
        if (onFollowModel != null) {
            item(
                onClick = onFollowModel,
                headlineContent = { Text(stringResource(R.string.assistant_page_speed_follow)) },
                supportingContent = { Text(stringResource(R.string.assistant_page_speed_fallback)) },
                trailingContent = { RadioButton(selected = selected == null, onClick = null) },
            )
        }
        ServiceTierPreference.entries.forEach { tier ->
            val label = when (tier) {
                ServiceTierPreference.DEFAULT -> R.string.setting_page_speed_default
                ServiceTierPreference.PRIORITY -> R.string.setting_page_speed_fast
                ServiceTierPreference.ULTRAFAST -> R.string.setting_page_speed_ultrafast
            }
            val hint = when {
                supported.isEmpty() -> null
                tier == ServiceTierPreference.ULTRAFAST && "ultrafast" !in supported ->
                    if ("priority" in supported) R.string.setting_page_speed_use_fast else R.string.setting_page_speed_use_default
                tier == ServiceTierPreference.PRIORITY && "priority" !in supported -> R.string.setting_page_speed_use_default
                else -> null
            }
            item(
                onClick = { onSelect(tier) },
                headlineContent = { Text(stringResource(label)) },
                supportingContent = if (hint == null) null else ({ Text(stringResource(hint)) }),
                trailingContent = { RadioButton(selected = selected == tier, onClick = null) },
            )
        }
    }
}

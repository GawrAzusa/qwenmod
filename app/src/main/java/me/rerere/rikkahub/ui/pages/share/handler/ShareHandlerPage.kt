package me.rerere.rikkahub.ui.pages.share.handler

import android.content.ActivityNotFoundException
import android.content.Context
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.CalendarAdd01
import me.rerere.hugeicons.stroke.Clock01
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.StorageMountKind
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.utils.isAllowedSharedFileUri
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import java.util.Locale

/** MOD r20: 系统分享带进来的单个/多个文件预览信息。 */
private data class SharedFileInfo(
    val uri: String,
    val name: String,
    val mime: String,
    val sizeBytes: Long?,
)

private fun resolveSharedFile(context: Context, uriString: String): SharedFileInfo {
    val uri = runCatching { uriString.toUri() }.getOrNull()
    var name: String? = null
    var size: Long? = null
    if (uri != null) {
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        if (name == null && uri.scheme == "file") {
            runCatching {
                val file = java.io.File(uri.path ?: return@runCatching)
                name = file.name
                size = file.length()
            }
        }
    }
    val mime = runCatching { uri?.let { context.contentResolver.getType(it) } }.getOrNull()
        ?: mimeFromName(name ?: uriString)
    val fallbackName = uri?.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
    return SharedFileInfo(
        uri = uriString,
        name = name?.takeIf { it.isNotBlank() } ?: fallbackName,
        mime = mime,
        sizeBytes = size?.takeIf { it > 0 },
    )
}

private fun mimeFromName(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "pdf" -> "application/pdf"
        "txt", "md" -> "text/plain"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}

private fun formatFileSize(bytes: Long?): String {
    if (bytes == null || bytes <= 0) return ""
    return when {
        bytes >= 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

@Composable
private fun SharedFilePreview(file: SharedFileInfo) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 2.dp,
        modifier = Modifier.width(104.dp),
    ) {
        Column(modifier = Modifier.padding(6.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(92.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    file.mime.startsWith("image/") -> {
                        AsyncImage(
                            model = file.uri,
                            contentDescription = file.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    else -> {
                        val icon = when {
                            file.mime.startsWith("video/") -> HugeIcons.Video01
                            file.mime.startsWith("audio/") -> HugeIcons.MusicNote03
                            else -> HugeIcons.Files02
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                text = file.name,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
            formatFileSize(file.sizeBytes).takeIf { it.isNotEmpty() }?.let { size ->
                Text(
                    text = size,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShareHandlerPage(text: String, files: List<String> = emptyList()) {
    val vm: ShareHandlerVM = koinViewModel(parameters = { parametersOf(text) })
    val settings by vm.settings.collectAsStateWithLifecycle()
    val vaultTargets by vm.vaultTargets.collectAsStateWithLifecycle()
    val archiveState by vm.archiveState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val context = LocalContext.current

    // MOD r27 (F-CXG2-2): 页面侧再做一次防御过滤，不把 file:// 或本应用自身 provider 当附件传给会话
    val allowedFileUris = remember(files, context.packageName) {
        files.mapNotNull { raw ->
            runCatching { raw.toUri() }.getOrNull()?.takeIf { uri -> context.isAllowedSharedFileUri(uri) }
        }
    }
    val sharedFiles = remember(allowedFileUris) {
        allowedFileUris.map { resolveSharedFile(context, it.toString()) }
    }
    val sharedFileNames = remember(sharedFiles) { sharedFiles.map { it.name } }

    val defaultMode = remember(vm.initialCalendarDraft.hasExplicitDateTime, sharedFiles.isEmpty()) {
        if (vm.initialCalendarDraft.hasExplicitDateTime && sharedFiles.isEmpty()) {
            ShareActionMode.CALENDAR
        } else {
            ShareActionMode.CHAT
        }
    }
    var actionMode by rememberSaveable { mutableStateOf(defaultMode) }
    var navigating by remember { mutableStateOf(false) }

    // ① 提炼建日程草稿状态
    var calendarTitle by rememberSaveable(vm.shareText) {
        mutableStateOf(vm.initialCalendarDraft.title)
    }
    var calendarLocation by rememberSaveable(vm.shareText) {
        mutableStateOf(vm.initialCalendarDraft.location.orEmpty())
    }
    val currentCalendarDraft = remember(vm.initialCalendarDraft, calendarTitle, calendarLocation) {
        vm.initialCalendarDraft.copy(
            title = calendarTitle.trim().ifEmpty { vm.initialCalendarDraft.title },
            location = calendarLocation.trim().ifEmpty { null },
        )
    }

    // ② 笔记库归档目标与参数状态
    var selectedTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(vaultTargets) {
        if (selectedTargetId == null || vaultTargets.none { it.id == selectedTargetId }) {
            selectedTargetId = selectDefaultVaultTarget(vaultTargets)?.id
        }
    }
    val selectedVaultTarget = remember(vaultTargets, selectedTargetId) {
        vaultTargets.firstOrNull { it.id == selectedTargetId } ?: selectDefaultVaultTarget(vaultTargets)
    }
    var archiveFolder by rememberSaveable { mutableStateOf("Inbox") }
    var archiveTitle by rememberSaveable(vm.shareText) { mutableStateOf("") }

    val assistants = settings.assistants
    var selectedAssistantIdStr by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(assistants, settings.assistantId, selectedVaultTarget?.workspaceId, actionMode) {
        if (actionMode == ShareActionMode.VAULT && selectedVaultTarget != null) {
            val boundAssistant = assistants.firstOrNull {
                it.workspaceId?.toString() == selectedVaultTarget.workspaceId
            }
            if (boundAssistant != null) {
                selectedAssistantIdStr = boundAssistant.id.toString()
                return@LaunchedEffect
            }
        }
        val currentValid = assistants.any { it.id.toString() == selectedAssistantIdStr }
        if (!currentValid) {
            val preferred = assistants.firstOrNull { it.id == settings.assistantId } ?: assistants.firstOrNull()
            selectedAssistantIdStr = preferred?.id?.toString()
        }
    }
    val selectedAssistant: Assistant? = remember(assistants, selectedAssistantIdStr, settings.assistantId) {
        assistants.firstOrNull { it.id.toString() == selectedAssistantIdStr }
            ?: assistants.firstOrNull { it.id == settings.assistantId }
            ?: assistants.firstOrNull()
    }
    val assistantAlreadyBoundToVault = remember(selectedAssistant, selectedVaultTarget) {
        selectedAssistant != null &&
            selectedVaultTarget != null &&
            selectedAssistant.workspaceId?.toString() == selectedVaultTarget.workspaceId
    }
    var bindAssistantToVaultWorkspace by rememberSaveable(selectedVaultTarget?.workspaceId, selectedAssistant?.id) {
        mutableStateOf(!assistantAlreadyBoundToVault)
    }

    val defaultAssistantName = stringResource(R.string.assistant_page_default_assistant)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.share_handler_page_title))
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (vm.shareText.isNotBlank() || sharedFiles.isEmpty()) {
                item {
                    Card {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = vm.shareText.ifBlank { "（无文本内容）" },
                                maxLines = 8,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            if (sharedFiles.isNotEmpty()) {
                item {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowItems(sharedFiles, key = { it.uri }) { file ->
                            SharedFilePreview(file)
                        }
                    }
                }
            }

            // 三大一键分享动作切换栏
            item {
                ConnectedChoiceButtons(
                    options = ShareActionMode.entries,
                    selected = actionMode,
                    onSelect = { mode ->
                        actionMode = mode
                        vm.resetArchiveState()
                    },
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) { mode, isSelected ->
                    val (label, icon) = when (mode) {
                        ShareActionMode.CALENDAR -> "提炼建日程" to HugeIcons.CalendarAdd01
                        ShareActionMode.VAULT -> "归档笔记库" to HugeIcons.Book02
                        ShareActionMode.CHAT -> "带入对话" to HugeIcons.BubbleChatQuestion
                    }
                    ConnectedChoiceLabel(
                        text = label,
                        selected = isSelected,
                        icon = if (isSelected) HugeIcons.Tick01 else icon,
                    )
                }
            }

            when (actionMode) {
                ShareActionMode.CALENDAR -> {
                    item {
                        ShareToCalendarCard(
                            draft = currentCalendarDraft,
                            titleInput = calendarTitle,
                            onTitleChange = { calendarTitle = it },
                            locationInput = calendarLocation,
                            onLocationChange = { calendarLocation = it },
                            assistants = assistants,
                            selectedAssistant = selectedAssistant,
                            defaultAssistantName = defaultAssistantName,
                            onSelectAssistant = { selectedAssistantIdStr = it.id.toString() },
                            navigating = navigating,
                            onInsertSystemCalendar = {
                                val intent = buildCalendarInsertIntent(currentCalendarDraft)
                                try {
                                    context.startActivity(intent)
                                } catch (_: ActivityNotFoundException) {
                                    Toast.makeText(
                                        context,
                                        "未找到可用的系统日历应用，可点击下方按钮交由千问创建日程",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            },
                            onAskAiCreateSchedule = {
                                val assistant = selectedAssistant ?: return@ShareToCalendarCard
                                if (!navigating) {
                                    navigating = true
                                    val prompt = buildAiCalendarPrompt(currentCalendarDraft, vm.shareText)
                                    scope.launch {
                                        vm.updateAssistant(assistant.id)
                                        navigateToChatPage(
                                            navigator = navController,
                                            initText = prompt.base64Encode(),
                                            initFiles = allowedFileUris,
                                            assistantId = assistant.id,
                                        )
                                    }
                                }
                            },
                        )
                    }
                }

                ShareActionMode.VAULT -> {
                    item {
                        ShareToVaultCard(
                            shareText = vm.shareText,
                            sharedFileNames = sharedFileNames,
                            targets = vaultTargets,
                            selectedTarget = selectedVaultTarget,
                            onSelectTarget = {
                                selectedTargetId = it.id
                                vm.resetArchiveState()
                            },
                            folder = archiveFolder,
                            onFolderChange = {
                                archiveFolder = it
                                vm.resetArchiveState()
                            },
                            customTitle = archiveTitle,
                            onCustomTitleChange = {
                                archiveTitle = it
                                vm.resetArchiveState()
                            },
                            archiveState = archiveState,
                            assistants = assistants,
                            selectedAssistant = selectedAssistant,
                            defaultAssistantName = defaultAssistantName,
                            onSelectAssistant = { selectedAssistantIdStr = it.id.toString() },
                            assistantAlreadyBound = assistantAlreadyBoundToVault,
                            bindAssistantWorkspace = bindAssistantToVaultWorkspace,
                            onBindAssistantWorkspaceChange = { bindAssistantToVaultWorkspace = it },
                            navigating = navigating,
                            onOpenWorkspaces = {
                                navController.navigate(Screen.Workspaces)
                            },
                            onOpenSavedWorkspace = { workspaceId ->
                                navController.navigate(Screen.WorkspaceDetail(workspaceId))
                            },
                            onInstantArchive = {
                                val target = selectedVaultTarget ?: return@ShareToVaultCard
                                vm.archiveToVault(
                                    target = target,
                                    folder = archiveFolder,
                                    customTitle = archiveTitle.takeIf { it.isNotBlank() },
                                    sharedFileNames = sharedFileNames,
                                )
                            },
                            onAskAiArchive = {
                                val target = selectedVaultTarget ?: return@ShareToVaultCard
                                val assistant = selectedAssistant ?: return@ShareToVaultCard
                                if (!navigating) {
                                    navigating = true
                                    val suggestedFile = buildVaultClipFileName(
                                        rawText = vm.shareText,
                                        customTitle = archiveTitle.takeIf { it.isNotBlank() },
                                    )
                                    val prompt = buildAiVaultArchivePrompt(
                                        target = target,
                                        folder = archiveFolder,
                                        suggestedFileName = suggestedFile,
                                        rawText = vm.shareText,
                                    )
                                    val shouldBind = !assistantAlreadyBoundToVault && bindAssistantToVaultWorkspace
                                    scope.launch {
                                        vm.selectAssistantForVault(
                                            assistantId = assistant.id,
                                            bindWorkspaceId = if (shouldBind) target.workspaceId else null,
                                        )
                                        navigateToChatPage(
                                            navigator = navController,
                                            initText = prompt.base64Encode(),
                                            initFiles = allowedFileUris,
                                            assistantId = assistant.id,
                                        )
                                    }
                                }
                            },
                        )
                    }
                }

                ShareActionMode.CHAT -> {
                    item {
                        Text(
                            text = "选择助手带入对话追问",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(assistants, key = { it.id.toString() }) { assistant ->
                        Surface(
                            onClick = {
                                if (!navigating) {
                                    navigating = true
                                    scope.launch {
                                        vm.updateAssistant(assistant.id)
                                        navigateToChatPage(
                                            navigator = navController,
                                            initText = vm.shareText.takeIf { it.isNotBlank() }?.base64Encode(),
                                            initFiles = allowedFileUris,
                                            assistantId = assistant.id,
                                        )
                                    }
                                }
                            },
                            enabled = !navigating,
                            tonalElevation = 4.dp,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            ListItem(
                                headlineContent = {
                                    Text(
                                        text = assistant.name.ifEmpty { defaultAssistantName },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = assistant.workspaceId?.let { wsUuid ->
                                    val boundName = vaultTargets.firstOrNull {
                                        it.workspaceId == wsUuid.toString()
                                    }?.workspaceName
                                    if (boundName != null) {
                                        { Text("已绑定工作区：$boundName") }
                                    } else {
                                        null
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareToCalendarCard(
    draft: ExtractedCalendarDraft,
    titleInput: String,
    onTitleChange: (String) -> Unit,
    locationInput: String,
    onLocationChange: (String) -> Unit,
    assistants: List<Assistant>,
    selectedAssistant: Assistant?,
    defaultAssistantName: String,
    onSelectAssistant: (Assistant) -> Unit,
    navigating: Boolean,
    onInsertSystemCalendar: () -> Unit,
    onAskAiCreateSchedule: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 3.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.CalendarAdd01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "从分享内容提炼日程",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (draft.hasExplicitDateTime) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                contentColor = if (draft.hasExplicitDateTime) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(HugeIcons.Clock01, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        text = draft.timeSummary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            OutlinedTextField(
                value = titleInput,
                onValueChange = onTitleChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("日程标题") },
                singleLine = true,
            )

            OutlinedTextField(
                value = locationInput,
                onValueChange = onLocationChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("地点 / 会议室（可选）") },
                placeholder = { Text("未识别到地点时可留空或手动填写") },
                singleLine = true,
            )

            Button(
                onClick = onInsertSystemCalendar,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = HugeIcons.CalendarAdd01,
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize),
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text("直接拉起系统日历新建")
            }

            if (assistants.isNotEmpty()) {
                AssistantSelectorChips(
                    assistants = assistants,
                    selectedAssistant = selectedAssistant,
                    defaultAssistantName = defaultAssistantName,
                    onSelect = onSelectAssistant,
                )
                FilledTonalButton(
                    onClick = onAskAiCreateSchedule,
                    enabled = !navigating && selectedAssistant != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("交给助手核对冲突并创建日程")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareToVaultCard(
    shareText: String,
    sharedFileNames: List<String>,
    targets: List<VaultArchiveTarget>,
    selectedTarget: VaultArchiveTarget?,
    onSelectTarget: (VaultArchiveTarget) -> Unit,
    folder: String,
    onFolderChange: (String) -> Unit,
    customTitle: String,
    onCustomTitleChange: (String) -> Unit,
    archiveState: VaultArchiveUiState,
    assistants: List<Assistant>,
    selectedAssistant: Assistant?,
    defaultAssistantName: String,
    onSelectAssistant: (Assistant) -> Unit,
    assistantAlreadyBound: Boolean,
    bindAssistantWorkspace: Boolean,
    onBindAssistantWorkspaceChange: (Boolean) -> Unit,
    navigating: Boolean,
    onOpenWorkspaces: () -> Unit,
    onOpenSavedWorkspace: (String) -> Unit,
    onInstantArchive: () -> Unit,
    onAskAiArchive: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 3.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Book02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "归档入 Obsidian / Markdown 笔记库",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            if (targets.isEmpty() || selectedTarget == null) {
                Text(
                    text = "当前尚未创建工作区或挂载 Obsidian / Markdown 笔记库。挂载后可一键速存到 Inbox/*.md 或由 AI 自动整理归档。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onOpenWorkspaces,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.Folder01,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("前往工作区挂载笔记库")
                }
                return@Column
            }

            Text(
                text = "目标笔记库",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                targets.forEach { target ->
                    val selected = target.id == selectedTarget.id
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectTarget(target) },
                        label = {
                            val badge = when (target.kind) {
                                StorageMountKind.OBSIDIAN_VAULT -> " · Vault"
                                StorageMountKind.MARKDOWN_NOTES -> " · .md"
                                StorageMountKind.DIRECTORY -> ""
                            }
                            Text(
                                text = target.displayName + badge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = if (target.isVaultOrMarkdown) HugeIcons.Book02 else HugeIcons.Folder01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }
            }

            if (selectedTarget.isObsidianVault) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Text(
                        text = "已自动选中 Obsidian Vault（${selectedTarget.markdownNoteCount} 篇 .md · .obsidian 配置受写保护）",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            val sanitizedFolderResult = remember(folder) {
                runCatching { sanitizeVaultRelativeFolder(folder) }
            }
            val folderError = sanitizedFolderResult.exceptionOrNull()?.message
            val previewFileName = remember(shareText, customTitle) {
                buildVaultClipFileName(
                    rawText = shareText,
                    customTitle = customTitle.takeIf { it.isNotBlank() },
                )
            }
            val previewPath = remember(selectedTarget, sanitizedFolderResult, previewFileName) {
                val cleanFolder = sanitizedFolderResult.getOrNull() ?: "Inbox"
                "${selectedTarget.guestBaseDir.trimEnd('/')}/$cleanFolder/$previewFileName"
            }

            OutlinedTextField(
                value = customTitle,
                onValueChange = onCustomTitleChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("笔记标题（可选，留空自动提炼）") },
                singleLine = true,
            )

            OutlinedTextField(
                value = folder,
                onValueChange = onFolderChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("归档子目录（默认 Inbox）") },
                isError = folderError != null,
                supportingText = {
                    if (folderError != null) {
                        Text(folderError)
                    } else {
                        Text(
                            text = "速存路径：$previewPath",
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                singleLine = true,
            )

            val canArchiveContent = shareText.isNotBlank() || sharedFileNames.isNotEmpty()
            val isSaving = archiveState is VaultArchiveUiState.Saving

            Button(
                onClick = onInstantArchive,
                enabled = canArchiveContent && folderError == null && !isSaving,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = HugeIcons.Book02,
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize),
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(if (isSaving) "正在原子写入 Markdown…" else "一键速存 Markdown")
            }

            when (archiveState) {
                VaultArchiveUiState.Idle, VaultArchiveUiState.Saving -> Unit
                is VaultArchiveUiState.Saved -> {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "已速存到 ${archiveState.result.targetDisplayName}",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(
                                text = archiveState.result.savedDisplayPath,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(
                                    onClick = { onOpenSavedWorkspace(archiveState.result.workspaceId) }
                                ) {
                                    Text("查看工作区文件")
                                }
                            }
                        }
                    }
                }
                is VaultArchiveUiState.Error -> {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(HugeIcons.Alert02, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(
                                text = "归档失败：${archiveState.message}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            if (assistants.isNotEmpty()) {
                AssistantSelectorChips(
                    assistants = assistants,
                    selectedAssistant = selectedAssistant,
                    defaultAssistantName = defaultAssistantName,
                    onSelect = onSelectAssistant,
                )

                if (!assistantAlreadyBound) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "将所选助手绑定到此笔记库工作区",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = "开启后进入会话即可调用 workspace_search_notes 与原子写笔记工具",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = bindAssistantWorkspace,
                            onCheckedChange = onBindAssistantWorkspaceChange,
                        )
                    }
                }

                FilledTonalButton(
                    onClick = onAskAiArchive,
                    enabled = !navigating && selectedAssistant != null && folderError == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("AI 总结提炼并归档入库")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantSelectorChips(
    assistants: List<Assistant>,
    selectedAssistant: Assistant?,
    defaultAssistantName: String,
    onSelect: (Assistant) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "执行助手",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            assistants.forEach { assistant ->
                FilterChip(
                    selected = assistant.id == selectedAssistant?.id,
                    onClick = { onSelect(assistant) },
                    label = {
                        Text(
                            text = assistant.name.ifEmpty { defaultAssistantName },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
    }
}

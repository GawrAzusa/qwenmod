package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.FolderAdd
import me.rerere.hugeicons.stroke.FolderLinks
import me.rerere.hugeicons.stroke.FolderOpen
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.InvalidStorageMountPathException
import me.rerere.rikkahub.data.model.StorageMountInspection
import me.rerere.rikkahub.data.model.StorageMountKind
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.model.inspectStorageMountDirectory
import me.rerere.rikkahub.data.model.normalizeStorageMountPath
import me.rerere.rikkahub.data.model.resolveSafTreeStoragePath
import me.rerere.rikkahub.data.model.sanitizeStorageMountAlias
import me.rerere.rikkahub.data.model.sharedStorageRoot
import me.rerere.rikkahub.data.model.suggestStorageMountAlias
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import java.io.File

internal fun supportsDirectStorageMount(): Boolean =
    !BuildConfig.IS_PLAY_STORE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceStorageMountCard(
    workspace: WorkspaceEntity?,
    onMountsChange: (List<WorkspaceStorageMount>) -> Unit,
) {
    // 依赖只在 github 渠道声明的 MANAGE_EXTERNAL_STORAGE, Android 11 以下没有这个权限
    if (!supportsDirectStorageMount()) return
    val context = LocalContext.current
    val mounts = workspace?.storageMountList().orEmpty()
    // 从系统设置授权回来时刷新
    var hasPermission by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleResumeEffect(Unit) {
        hasPermission = Environment.isExternalStorageManager()
        onPauseOrDispose { }
    }
    // null: 不显示; -1: 新增普通目录; -2: 一键挂载 Obsidian / Markdown 笔记库; >=0: 编辑对应下标
    var editingIndex by rememberSaveable { mutableStateOf<Int?>(null) }
    val mountInspections = remember(mounts, hasPermission) {
        mounts.map { mount -> mount to mount.resolveEffectiveInspection() }
    }

    CardGroup(
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.workspace_detail_storage_title))
                Text(
                    text = stringResource(R.string.workspace_detail_storage_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        if (!hasPermission) {
            item(
                onClick = { context.openAllFilesAccessSettings() },
                leadingContent = { CardGroupIcon(HugeIcons.Alert02) },
                headlineContent = { Text(stringResource(R.string.workspace_detail_storage_permission_missing)) },
                supportingContent = {
                    Text(stringResource(R.string.workspace_detail_storage_permission_missing_desc))
                },
            )
        }
        mountInspections.forEachIndexed { index, (mount, inspection) ->
            item(
                onClick = { editingIndex = index },
                leadingContent = {
                    CardGroupIcon(
                        if (inspection.isVaultOrMarkdown) HugeIcons.Book02 else HugeIcons.FolderLinks
                    )
                },
                headlineContent = {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = mount.displayAlias(),
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        StorageMountBadges(inspection = inspection)
                    }
                },
                supportingContent = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = mount.path,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val accessLabel = stringResource(
                            if (mount.writable) {
                                R.string.workspace_detail_storage_writable
                            } else {
                                R.string.workspace_detail_storage_needs_approval
                            }
                        )
                        val protectionHint = if (inspection.isObsidianVault) " · .obsidian 受保护" else ""
                        Text(text = accessLabel + protectionHint)
                    }
                },
            )
        }
        item(
            onClick = if (workspace != null) {
                { editingIndex = -2 }
            } else {
                null
            },
            leadingContent = { CardGroupIcon(HugeIcons.Book02) },
            headlineContent = { Text("挂载 Obsidian / Markdown 笔记库") },
            supportingContent = {
                Text("选择 Obsidian Vault 或 Markdown 文件夹，自动识别 .obsidian 与 .md 笔记并保护配置")
            },
        )
        item(
            onClick = if (workspace != null) {
                { editingIndex = -1 }
            } else {
                null
            },
            leadingContent = { CardGroupIcon(HugeIcons.FolderAdd) },
            headlineContent = { Text(stringResource(R.string.workspace_detail_storage_add)) },
        )
    }

    editingIndex?.let { index ->
        val editing = if (index >= 0) mounts.getOrNull(index) else null
        val vaultPreset = index == -2 || editing?.isVaultOrMarkdown() == true
        StorageMountDialog(
            initial = editing,
            vaultPreset = vaultPreset,
            onDismiss = { editingIndex = null },
            onConfirm = { mount ->
                val updated = if (editing == null) {
                    mounts.filterNot { it.path == mount.path } + mount
                } else {
                    mounts.toMutableList().apply { this[index] = mount }
                }
                onMountsChange(updated)
                editingIndex = null
            },
            onDelete = editing?.let {
                {
                    onMountsChange(mounts.filterIndexed { i, _ -> i != index })
                    editingIndex = null
                }
            },
        )
    }
}

@Composable
internal fun StorageMountBadges(
    inspection: StorageMountInspection,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    when (inspection.kind) {
        StorageMountKind.OBSIDIAN_VAULT -> {
            SmallMountPill(
                text = "Obsidian Vault",
                containerColor = colorScheme.primaryContainer,
                contentColor = colorScheme.onPrimaryContainer,
                modifier = modifier,
            )
        }
        StorageMountKind.MARKDOWN_NOTES -> {
            SmallMountPill(
                text = "Markdown 笔记库",
                containerColor = colorScheme.tertiaryContainer,
                contentColor = colorScheme.onTertiaryContainer,
                modifier = modifier,
            )
        }
        StorageMountKind.DIRECTORY -> Unit
    }
    if (inspection.markdownNoteCount > 0) {
        SmallMountPill(
            text = "${inspection.markdownNoteCount} 篇 .md",
            containerColor = colorScheme.secondaryContainer,
            contentColor = colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
internal fun SmallMountPill(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun StorageMountDialog(
    initial: WorkspaceStorageMount?,
    vaultPreset: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (WorkspaceStorageMount) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val context = LocalContext.current
    val defaultPath = remember(vaultPreset) {
        if (vaultPreset) "${sharedStorageRoot()}/Documents/" else "${sharedStorageRoot()}/"
    }
    var path by rememberSaveable { mutableStateOf(initial?.path ?: defaultPath) }
    var alias by rememberSaveable { mutableStateOf(initial?.alias.orEmpty()) }
    var aliasEditedManually by rememberSaveable { mutableStateOf(!initial?.alias.isNullOrBlank()) }
    var writable by rememberSaveable { mutableStateOf(initial?.writable ?: vaultPreset) }
    // 选择器返回的目录无法换算成路径 / 保存时目录不可访问; 改动路径后清除
    var pickFailed by rememberSaveable { mutableStateOf(false) }
    var unavailable by rememberSaveable { mutableStateOf(false) }
    val normalizedPath = runCatching { normalizeStorageMountPath(path) }
    val targetPath = normalizedPath.getOrNull()
    val liveInspection = remember(targetPath) {
        targetPath?.let(::File)?.takeIf { it.isDirectory }?.let(::inspectStorageMountDirectory)
    }
    val suggestedAlias = remember(targetPath, liveInspection, vaultPreset) {
        liveInspection?.suggestedAlias
            ?: targetPath?.let { suggestStorageMountAlias(it, preferVaultFallback = vaultPreset) }
            ?: if (vaultPreset) "vault" else ""
    }
    val effectiveAliasInput = if (aliasEditedManually) alias else suggestedAlias

    val pathError = when ((normalizedPath.exceptionOrNull() as? InvalidStorageMountPathException)?.reason) {
        null -> null
        InvalidStorageMountPathException.Reason.NOT_ABSOLUTE ->
            stringResource(R.string.workspace_detail_storage_path_not_absolute)

        InvalidStorageMountPathException.Reason.OUTSIDE_STORAGE ->
            stringResource(R.string.workspace_detail_storage_path_outside, "${sharedStorageRoot()}/Documents")
    }
    val errorText = when {
        pickFailed -> stringResource(R.string.workspace_detail_storage_pick_failed)
        pathError != null -> pathError
        unavailable -> stringResource(R.string.workspace_detail_storage_path_unavailable)
        else -> null
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val picked = resolveSafTreeStoragePath(context, uri)
        pickFailed = picked == null
        unavailable = false
        if (picked != null) {
            path = picked
            if (!aliasEditedManually) {
                val inspected = File(picked).takeIf { it.isDirectory }?.let(::inspectStorageMountDirectory)
                alias = inspected?.suggestedAlias
                    ?: suggestStorageMountAlias(picked, preferVaultFallback = vaultPreset)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    initial != null -> stringResource(R.string.workspace_detail_storage_edit)
                    vaultPreset -> "挂载 Obsidian / Markdown 笔记库"
                    else -> stringResource(R.string.workspace_detail_storage_add)
                }
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(
                    onClick = { folderPicker.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = if (vaultPreset) HugeIcons.Book02 else HugeIcons.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(
                        if (vaultPreset) {
                            "选择 Obsidian Vault / Markdown 文件夹"
                        } else {
                            stringResource(R.string.workspace_detail_storage_pick_folder)
                        }
                    )
                }
                OutlinedTextField(
                    value = path,
                    onValueChange = {
                        path = it
                        pickFailed = false
                        unavailable = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_detail_storage_path)) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    isError = errorText != null,
                    supportingText = errorText?.let { message -> { Text(message) } },
                    maxLines = 3,
                )
                OutlinedTextField(
                    value = effectiveAliasInput,
                    onValueChange = {
                        alias = it
                        aliasEditedManually = it.isNotBlank()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("挂载别名 (如 vault 或笔记库名)") },
                    singleLine = true,
                )
                VaultDetectionBanner(
                    inspection = liveInspection,
                    vaultPreset = vaultPreset,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.workspace_detail_storage_writable),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = if (vaultPreset) {
                                "允许千问读写与归档 Markdown 笔记（.obsidian 目录始终拒绝修改）"
                            } else {
                                stringResource(R.string.workspace_detail_storage_writable_desc)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = writable, onCheckedChange = { writable = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val target = normalizedPath.getOrNull() ?: return@TextButton
                    // 新路径要能访问, 否则 PRoot 会跳过挂载; 原有路径不再校验, 失效时仍能改开关
                    if (target != initial?.path && !File(target).isDirectory) {
                        unavailable = true
                    } else {
                        val inspected = File(target).takeIf { it.isDirectory }?.let(::inspectStorageMountDirectory)
                        val resolvedKind = when {
                            inspected != null && inspected.kind != StorageMountKind.DIRECTORY -> inspected.kind
                            vaultPreset -> StorageMountKind.MARKDOWN_NOTES
                            initial != null -> initial.kind
                            else -> StorageMountKind.DIRECTORY
                        }
                        val cleanAlias = sanitizeStorageMountAlias(effectiveAliasInput).ifEmpty {
                            suggestStorageMountAlias(
                                target,
                                preferVaultFallback = resolvedKind != StorageMountKind.DIRECTORY,
                            )
                        }
                        onConfirm(
                            WorkspaceStorageMount(
                                path = target,
                                writable = writable,
                                alias = cleanAlias,
                                kind = resolvedKind,
                            )
                        )
                    }
                },
                enabled = pathError == null && !unavailable,
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            Row {
                onDelete?.let {
                    TextButton(onClick = it) {
                        Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        },
    )
}

/**
 * 工作区列表页「一键挂载 Obsidian / Markdown 笔记库」弹窗:
 * 选择/填写目录后自动推导工作区名称与挂载别名, 一步创建本地工作区并完成笔记库挂载。
 */
@Composable
internal fun QuickVaultWorkspaceDialog(
    existingWorkspaceNames: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (workspaceName: String, mount: WorkspaceStorageMount) -> Unit,
) {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
        )
    }
    LifecycleResumeEffect(Unit) {
        hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
        onPauseOrDispose { }
    }
    var path by rememberSaveable { mutableStateOf("${sharedStorageRoot()}/Documents/") }
    var workspaceName by rememberSaveable { mutableStateOf("") }
    var nameEditedManually by rememberSaveable { mutableStateOf(false) }
    var writable by rememberSaveable { mutableStateOf(true) }
    var pickFailed by rememberSaveable { mutableStateOf(false) }
    var unavailable by rememberSaveable { mutableStateOf(false) }

    val normalizedPath = runCatching { normalizeStorageMountPath(path) }
    val targetPath = normalizedPath.getOrNull()
    val liveInspection = remember(targetPath, hasPermission) {
        targetPath?.let(::File)?.takeIf { it.isDirectory }?.let(::inspectStorageMountDirectory)
    }
    val suggestedAlias = remember(targetPath, liveInspection) {
        liveInspection?.suggestedAlias
            ?: targetPath?.let { suggestStorageMountAlias(it, preferVaultFallback = true) }
            ?: "vault"
    }
    val effectiveName = (if (nameEditedManually) workspaceName else suggestedAlias).trim()
    val isDuplicateName = effectiveName.isNotEmpty() && effectiveName in existingWorkspaceNames

    val pathError = when ((normalizedPath.exceptionOrNull() as? InvalidStorageMountPathException)?.reason) {
        null -> null
        InvalidStorageMountPathException.Reason.NOT_ABSOLUTE ->
            stringResource(R.string.workspace_detail_storage_path_not_absolute)
        InvalidStorageMountPathException.Reason.OUTSIDE_STORAGE ->
            stringResource(R.string.workspace_detail_storage_path_outside, "${sharedStorageRoot()}/Documents")
    }
    val errorText = when {
        pickFailed -> stringResource(R.string.workspace_detail_storage_pick_failed)
        pathError != null -> pathError
        unavailable -> stringResource(R.string.workspace_detail_storage_path_unavailable)
        else -> null
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val picked = resolveSafTreeStoragePath(context, uri)
        pickFailed = picked == null
        unavailable = false
        if (picked != null) {
            path = picked
            if (!nameEditedManually) {
                val inspected = File(picked).takeIf { it.isDirectory }?.let(::inspectStorageMountDirectory)
                workspaceName = inspected?.suggestedAlias
                    ?: suggestStorageMountAlias(picked, preferVaultFallback = true)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("挂载 Obsidian / Markdown 笔记库") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!hasPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Surface(
                        onClick = { context.openAllFilesAccessSettings() },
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
                                text = "请先点击授予「所有文件访问权限」，以便读写外部笔记库目录",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                FilledTonalButton(
                    onClick = { folderPicker.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.Book02,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("通过系统文件夹选择器定位 Vault")
                }
                OutlinedTextField(
                    value = path,
                    onValueChange = {
                        path = it
                        pickFailed = false
                        unavailable = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_detail_storage_path)) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    isError = errorText != null,
                    supportingText = errorText?.let { msg -> { Text(msg) } },
                    maxLines = 3,
                )
                OutlinedTextField(
                    value = if (nameEditedManually) workspaceName else suggestedAlias,
                    onValueChange = {
                        workspaceName = it
                        nameEditedManually = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("工作区与笔记库别名") },
                    singleLine = true,
                    isError = isDuplicateName,
                    supportingText = if (isDuplicateName) {
                        { Text(stringResource(R.string.workspace_page_name_duplicate)) }
                    } else null,
                )
                VaultDetectionBanner(
                    inspection = liveInspection,
                    vaultPreset = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.workspace_detail_storage_writable),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "允许千问直接创建/编辑笔记与一键分享速存（.obsidian 配置受写保护）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = writable, onCheckedChange = { writable = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val target = normalizedPath.getOrNull() ?: return@TextButton
                    if (!File(target).isDirectory) {
                        unavailable = true
                        return@TextButton
                    }
                    val inspected = inspectStorageMountDirectory(File(target))
                    val resolvedKind = if (inspected.kind != StorageMountKind.DIRECTORY) {
                        inspected.kind
                    } else {
                        StorageMountKind.MARKDOWN_NOTES
                    }
                    val alias = sanitizeStorageMountAlias(effectiveName).ifEmpty { suggestedAlias }
                    onConfirm(
                        effectiveName,
                        WorkspaceStorageMount(
                            path = target,
                            writable = writable,
                            alias = alias,
                            kind = resolvedKind,
                        ),
                    )
                },
                enabled = pathError == null && !unavailable && effectiveName.isNotBlank() && !isDuplicateName,
            ) {
                Text("创建并挂载")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

@Composable
private fun VaultDetectionBanner(
    inspection: StorageMountInspection?,
    vaultPreset: Boolean,
) {
    val text = when {
        inspection?.kind == StorageMountKind.OBSIDIAN_VAULT ->
            "已识别 Obsidian Vault（发现 ${inspection.markdownNoteCount} 篇 .md 笔记，.obsidian 配置已启用保护）"
        inspection?.kind == StorageMountKind.MARKDOWN_NOTES ->
            "已识别 Markdown 笔记目录（发现 ${inspection.markdownNoteCount} 篇 .md 笔记）"
        vaultPreset && inspection != null ->
            "未检测到 .obsidian，将作为 Markdown 笔记目录挂载（支持分享速存 Inbox/*.md）"
        else -> null
    } ?: return

    val isVault = inspection?.isObsidianVault == true
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isVault) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
        contentColor = if (isVault) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSecondaryContainer
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(HugeIcons.Book02, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@RequiresApi(Build.VERSION_CODES.R)
internal fun Context.openAllFilesAccessSettings() {
    val appIntent = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.fromParts("package", packageName, null),
    )
    try {
        startActivity(appIntent)
    } catch (_: ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    }
}

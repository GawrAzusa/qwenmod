package me.rerere.rikkahub.ui.components.ai

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R

/**
 * MOD r19: 应用内相册选择页。
 * 系统照片选择器（Android 14 Photo Picker）的相册页只列相机/截图/下载等少数集合，
 * 这里在拿到完整「照片和视频」权限后直接查 MediaStore，按目录分组列出全部已收录相册。
 */
internal enum class GalleryKind { IMAGE, VIDEO }

private data class GalleryItem(
    val uri: Uri,
    val albumId: String,
    val albumName: String,
    val mimeType: String?,
    val durationMs: Long,
    val isVideo: Boolean,
)

private data class GalleryAlbum(
    val id: String,
    val name: String,
    val count: Int,
)

@Composable
internal fun LocalGalleryPickerDialog(
    kind: GalleryKind,
    onDismiss: () -> Unit,
    onConfirm: (List<Uri>) -> Unit,
    onBrowseFiles: () -> Unit,
) {
    val context = LocalContext.current
    var items by remember(kind) { mutableStateOf<List<GalleryItem>?>(null) }
    var selectedAlbumId by remember(kind) { mutableStateOf<String?>(null) }
    var selected by remember(kind) { mutableStateOf<List<Uri>>(emptyList()) }

    LaunchedEffect(kind) {
        items = withContext(Dispatchers.IO) {
            runCatching { queryGalleryItems(context, kind) }.getOrDefault(emptyList())
        }
    }

    val allItems = items
    val albums = remember(allItems) {
        allItems.orEmpty()
            .groupBy { it.albumId }
            .map { (id, list) -> GalleryAlbum(id, list.first().albumName, list.size) }
            .sortedWith(compareByDescending<GalleryAlbum> { it.count }.thenBy { it.name })
    }
    val visibleItems = remember(allItems, selectedAlbumId) {
        val source = allItems.orEmpty()
        if (selectedAlbumId == null) source else source.filter { it.albumId == selectedAlbumId }
    }
    val toggle: (Uri) -> Unit = { uri ->
        selected = if (selected.contains(uri)) selected - uri else selected + uri
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.cancel))
                    }
                    Text(
                        text = stringResource(
                            if (kind == GalleryKind.IMAGE) R.string.gallery_picker_title_image
                            else R.string.gallery_picker_title_video
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    if (visibleItems.isNotEmpty()) {
                        Text(
                            text = visibleItems.size.toString(),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (albums.isNotEmpty()) {
                    // r23: 按行而不是按列分组，每行胶囊只占自身内容宽度，不再被同列最长名称撑出空白；三排共用一个横向滚动
                    val allLabel = "${stringResource(R.string.gallery_picker_album_all)} ${allItems.orEmpty().size}"
                    val entries: List<Pair<String?, String>> = buildList {
                        add(null to allLabel)
                        albums.forEach { add(it.id to "${it.name} ${it.count}") }
                    }
                    val perRow = (entries.size + 2) / 3
                    val rows = entries.chunked(perRow.coerceAtLeast(1))
                    // r24: FilterChip 默认带 48dp 最小触控热区，视觉只有 32dp 高，行间距会被额外撑开 16dp；这里只在相册区关掉最小触控尺寸
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 2.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            rows.forEach { row ->
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    row.forEach { (albumId, label) ->
                                        FilterChip(
                                            selected = selectedAlbumId == albumId,
                                            onClick = { selectedAlbumId = albumId },
                                            modifier = Modifier.widthIn(max = 120.dp),
                                            label = {
                                                Text(
                                                    text = label,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                when {
                    allItems == null -> {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }

                    visibleItems.isEmpty() -> {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(
                                    if (kind == GalleryKind.IMAGE) R.string.gallery_picker_empty_image
                                    else R.string.gallery_picker_empty_video
                                ),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    else -> {
                        LazyVerticalGrid(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            columns = GridCells.Fixed(3),
                            contentPadding = PaddingValues(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            gridItems(visibleItems, key = { it.uri.toString() }) { item ->
                                GalleryCell(
                                    item = item,
                                    selectionIndex = selected.indexOf(item.uri).takeIf { it >= 0 }?.plus(1),
                                    onClick = { toggle(item.uri) },
                                )
                            }
                        }
                    }
                }

                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onBrowseFiles) {
                        Text(stringResource(R.string.gallery_picker_browse_files))
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    if (selected.isNotEmpty()) {
                        TextButton(onClick = { selected = emptyList() }) {
                            Text(stringResource(R.string.gallery_picker_clear))
                        }
                    }
                    Button(
                        onClick = { onConfirm(selected) },
                        enabled = selected.isNotEmpty(),
                    ) {
                        Text(
                            if (selected.isEmpty()) {
                                stringResource(R.string.gallery_picker_done)
                            } else {
                                stringResource(R.string.gallery_picker_done_count, selected.size)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryCell(
    item: GalleryItem,
    selectionIndex: Int?,
    onClick: () -> Unit,
) {
    val selected = selectionIndex != null
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onClick),
    ) {
        if (item.isVideo) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = HugeIcons.Video01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            AsyncImage(
                model = item.uri,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (item.isVideo && item.durationMs > 0) {
            Text(
                text = formatDuration(item.durationMs),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .size(24.dp)
                .clip(CircleShape)
                .background(
                    if (selected) MaterialTheme.colorScheme.primary
                    else Color.Black.copy(alpha = 0.35f)
                )
                .border(2.dp, Color.White, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selectionIndex != null) {
                Text(
                    text = selectionIndex.toString(),
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

private fun queryGalleryItems(context: Context, kind: GalleryKind): List<GalleryItem> {
    val collection = if (kind == GalleryKind.IMAGE) {
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    } else {
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    }
    val hasBucketColumns = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    val projection = buildList {
        add(MediaStore.MediaColumns._ID)
        add(MediaStore.MediaColumns.DATE_ADDED)
        add(MediaStore.MediaColumns.MIME_TYPE)
        if (kind == GalleryKind.VIDEO) add(MediaStore.Video.VideoColumns.DURATION)
        if (hasBucketColumns) {
            add(MediaStore.MediaColumns.BUCKET_ID)
            add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
        } else {
            @Suppress("DEPRECATION")
            add(MediaStore.MediaColumns.DATA)
        }
    }.toTypedArray()
    val fallbackAlbumName = context.getString(R.string.gallery_picker_other_album)
    val result = ArrayList<GalleryItem>()
    context.contentResolver.query(
        collection,
        projection,
        null,
        null,
        "${MediaStore.MediaColumns.DATE_ADDED} DESC",
    )?.use { cursor ->
        val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
        if (idIdx < 0) return@use
        val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
        val durationIdx = if (kind == GalleryKind.VIDEO) {
            cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION)
        } else {
            -1
        }
        val bucketIdIdx = if (hasBucketColumns) cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID) else -1
        val bucketNameIdx = if (hasBucketColumns) cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME) else -1
        @Suppress("DEPRECATION")
        val dataIdx = if (hasBucketColumns) -1 else cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

        while (cursor.moveToNext()) {
            if (cursor.isNull(idIdx)) continue
            val id = cursor.getLong(idIdx)
            var albumId = "0"
            var albumName = fallbackAlbumName
            if (hasBucketColumns) {
                if (bucketIdIdx >= 0 && !cursor.isNull(bucketIdIdx)) {
                    albumId = cursor.getLong(bucketIdIdx).toString()
                }
                if (bucketNameIdx >= 0 && !cursor.isNull(bucketNameIdx)) {
                    albumName = cursor.getString(bucketNameIdx).orEmpty().ifBlank { fallbackAlbumName }
                }
            } else if (dataIdx >= 0 && !cursor.isNull(dataIdx)) {
                val path = cursor.getString(dataIdx).orEmpty()
                val dir = path.substringBeforeLast('/', missingDelimiterValue = "")
                if (dir.isNotEmpty()) {
                    albumId = dir
                    albumName = dir.substringAfterLast('/').ifBlank { fallbackAlbumName }
                }
            }
            result.add(
                GalleryItem(
                    uri = ContentUris.withAppendedId(collection, id),
                    albumId = albumId,
                    albumName = albumName,
                    mimeType = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else null,
                    durationMs = if (durationIdx >= 0 && !cursor.isNull(durationIdx)) cursor.getLong(durationIdx) else 0L,
                    isVideo = kind == GalleryKind.VIDEO,
                )
            )
        }
    }
    return result
}
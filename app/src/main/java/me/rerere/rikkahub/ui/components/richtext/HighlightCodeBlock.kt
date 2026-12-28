package me.rerere.rikkahub.ui.components.richtext

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.bettertext.highlight.HighlightTextColorPalette
import me.rerere.bettertext.highlight.rememberHighlightedCode
import me.rerere.bettertext.text.BetterText
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.View
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.modifier.onClick
import me.rerere.rikkahub.ui.theme.AtomOneDarkPalette
import me.rerere.rikkahub.ui.theme.AtomOneLightPalette
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.components.richtext.preview.InlineHtmlPreview
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewChrome
import me.rerere.rikkahub.ui.components.richtext.preview.LocalInlinePreviewAuto
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewFrame
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewFullscreenDialog
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewTheme
import me.rerere.rikkahub.ui.components.richtext.preview.InlineSvgPreview
import me.rerere.rikkahub.ui.components.richtext.preview.buildStandaloneHtml
import me.rerere.rikkahub.ui.components.richtext.preview.previewLanguageOf
import me.rerere.rikkahub.utils.toCssHex
import me.rerere.rikkahub.utils.exportToUri
import me.rerere.rikkahub.utils.toDp
import kotlin.time.Clock

private const val COLLAPSE_LINES = 10
@Composable
fun HighlightCodeBlock(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
    completeCodeBlock: Boolean = true,
    style: TextStyle? = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    isStreaming: Boolean = !completeCodeBlock,
) {
    val settings = LocalSettings.current.displaySetting
    val autoPreviewAllowed = LocalInlinePreviewAuto.current && settings.autoPreviewCodeBlocks
    val darkMode = LocalDarkMode.current
    val clipboardManager = LocalClipboard.current
    val scope = rememberCoroutineScope()
val toaster = LocalToaster.current
    val context = LocalContext.current
    val normalizedLanguage = remember(language) { language.lowercase() }
    val previewLanguage = remember(normalizedLanguage) { previewLanguageOf(normalizedLanguage) }
    val complete = completeCodeBlock || !isStreaming
    val colorScheme = MaterialTheme.colorScheme
    val previewTheme = remember(darkMode, colorScheme) {
        InlinePreviewTheme(
            dark = darkMode,
            surface = colorScheme.surface.toCssHex(),
            onSurface = colorScheme.onSurface.toCssHex(),
            primary = colorScheme.primary.toCssHex(),
        )
    }
    var manualPreviewMode by remember(normalizedLanguage) { mutableStateOf<Boolean?>(null) }
    val previewMode = previewLanguage != null && (manualPreviewMode ?: autoPreviewAllowed)
    var fullscreenHtml by remember { mutableStateOf<String?>(null) }
    var fullscreenTitle by remember { mutableStateOf("") }
    val mermaidController = remember { MermaidPreviewController() }

    val openFullscreen: () -> Unit = {
        if (complete) {
            scope.launch {
                val html = withContext(Dispatchers.Default) {
                    when (previewLanguage) {
                        "html", "svg" -> buildStandaloneHtml(
                            code = code,
                            previewLanguage = previewLanguage,
                            theme = previewTheme,
                        )
                        "mermaid" -> buildMermaidHtml(code = code, colorScheme = colorScheme)
                        else -> null
                    }
                }
                if (html != null) {
                    fullscreenTitle = language
                    fullscreenHtml = html
                }
            }
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        uri?.let {
            scope.launch {
                context.exportToUri(it, toaster) { outputStream ->
                    outputStream.write(code.toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    val downloadCode: () -> Unit = {
        createDocumentLauncher.launch(
            "code_${
                Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
            }.${codeFileExtension(language)}"
        )
    }
    val copyCode: () -> Unit = {
        scope.launch {
            clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("code", code)))
        }
    }

    Column(
        modifier = modifier.then(
            if (!previewMode) {
                Modifier
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
                    .clip(MaterialTheme.shapes.large)
                    .background(MaterialTheme.colorScheme.surfaceContainer)
            } else {
                Modifier
            }
        )
    ) {
        val activePreviewLanguage = previewLanguage
        if (previewMode && activePreviewLanguage != null) {
            InlinePreviewChrome(
                language = language,
                streaming = !complete,
                showExport = activePreviewLanguage == "mermaid",
                onViewSource = { manualPreviewMode = false },
                onFullscreen = openFullscreen,
                onDownload = downloadCode,
                onCopy = copyCode,
                onExport = { mermaidController.export() },
            )
            InlinePreviewFrame(
                previewLanguage = activePreviewLanguage,
                code = code,
                complete = complete,
            ) { heightState, _ ->
                when (activePreviewLanguage) {
                    "html" -> InlineHtmlPreview(
                        code = code,
                        complete = complete,
                        theme = previewTheme,
                        heightState = heightState,
                    )
                    "svg" -> InlineSvgPreview(
                        code = code,
                        complete = complete,
                        theme = previewTheme,
                        heightState = heightState,
                    )
                    "mermaid" -> Mermaid(
                        code = code,
                        complete = complete,
                        heightState = heightState,
                        controller = mermaidController,
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                HighlightCodeActions(
                    language = language,
                    canPreview = previewLanguage != null,
                    canFullscreen = previewLanguage != null && complete,
                    onPreview = { manualPreviewMode = true },
                    onFullscreen = openFullscreen,
                    onDownload = downloadCode,
                    onCopy = copyCode,
                )
            }
            CodeBlockSource(
                code = code,
                language = language,
                style = style,
            )
        }
    }

    fullscreenHtml?.let { html ->
        InlinePreviewFullscreenDialog(
            title = fullscreenTitle,
            html = html,
            onDismiss = { fullscreenHtml = null },
        )
    }
}

@Composable
private fun CodeBlockSource(
    code: String,
    language: String,
    style: TextStyle?,
) {
    val settings = LocalSettings.current.displaySetting
    val darkMode = LocalDarkMode.current
    val colorPalette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
    val scrollState = rememberScrollState()
    var isExpanded by remember(settings.codeBlockAutoCollapse) {
        mutableStateOf(!settings.codeBlockAutoCollapse)
    }
    val autoWrap = settings.codeBlockAutoWrap
    val showLineNumbers = settings.showLineNumbers
    val textStyle = LocalTextStyle.current.merge(style)
    val codeLines = remember(code) { code.lines() }
    val collapsedCode = remember(codeLines) { codeLines.take(COLLAPSE_LINES).joinToString("\n") }
    val displayCode = if (isExpanded) code else collapsedCode
    val displayLines = remember(displayCode) { displayCode.lines() }

    Column(
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
    ) {
        when {
            showLineNumbers && autoWrap -> {
                CodeBlockWithLineNumbersWrapped(
                    displayLines = displayLines,
                    language = language,
                    textStyle = textStyle,
                    colorPalette = colorPalette,
                )
            }
            else -> {
                CodeBlockDefault(
                    displayCode = displayCode,
                    displayLines = displayLines,
                    language = language,
                    textStyle = textStyle,
                    colorPalette = colorPalette,
                    autoWrap = autoWrap,
                    showLineNumbers = showLineNumbers,
                    scrollState = scrollState,
                )
            }
        }

        Spacer(Modifier.height(4.dp))
        // 代码折叠按钮
        if (settings.codeBlockAutoCollapse && codeLines.size > COLLAPSE_LINES) {
            Box(
                modifier = Modifier
                    .onClick {
                        isExpanded = !isExpanded
                    }
                    .fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.size(textStyle.fontSize.toDp())
                    )
                    Text(
                        text = if (isExpanded) {
                            stringResource(id = R.string.code_block_collapse)
                        } else {
                            stringResource(id = R.string.code_block_expand)
                        },
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockWithLineNumbersWrapped(
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
) {
    val lineNumberWidth = remember(displayLines.size) {
        displayLines.size.toString().length
    }
    val codeStyle = codeTextStyle(textStyle)
    // 行号用普通的 Text，不参与选择；每行代码是一个 BetterText，选中多行时以换行连接
    SelectableContent {
        Column {
            displayLines.forEachIndexed { index, line ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        softWrap = false,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                    BetterText(
                        text = rememberHighlightedCode(line, language, colorPalette),
                        style = codeStyle,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockDefault(
    displayCode: String,
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    autoWrap: Boolean,
    showLineNumbers: Boolean,
    scrollState: ScrollState,
) {
    Row(
        modifier = Modifier.then(
            if (autoWrap) {
                Modifier
            } else {
                Modifier.horizontalScroll(scrollState)
            }
        )
    ) {
        // 行号列
        if (showLineNumbers) {
            val lineNumberWidth = remember(displayLines.size) {
                displayLines.size.toString().length
            }
            Column(
                modifier = Modifier.padding(end = 8.dp)
            ) {
                displayLines.forEachIndexed { index, _ ->
                    Text(
                        text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        softWrap = false,
                    )
                }
            }
        }

        // 代码列：在横向滚动里宽度不受限，不会折行；自动换行时按可用宽度折行
        SelectableContent {
            BetterText(
                text = rememberHighlightedCode(displayCode, language, colorPalette),
                modifier = Modifier.animateContentSize(),
                style = codeTextStyle(textStyle),
            )
        }
    }
}

/** 代码的文字样式：等宽字体、关掉连字；没有颜色时用 `LocalContentColor`，和 `Text` 一样 */
@Composable
private fun codeTextStyle(textStyle: TextStyle): TextStyle = textStyle.merge(
    TextStyle(
        color = textStyle.color.takeOrElse { LocalContentColor.current },
        fontFamily = JetbrainsMono,
        fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0",
    )
)

@Composable
private fun HighlightCodeActions(
    language: String,
    canPreview: Boolean,
    canFullscreen: Boolean,
    onPreview: () -> Unit,
    onFullscreen: () -> Unit,
    onDownload: () -> Unit,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = language,
            fontSize = 12.sp,
            lineHeight = 12.sp,
            fontFamily = JetbrainsMono,
            color = MaterialTheme.colorScheme.onSurfaceVariant
                .copy(alpha = 0.5f),
        )
        Spacer(Modifier.weight(1f))
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val iconSize = 16.dp
            val iconTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)

            Icon(
                imageVector = HugeIcons.Download04,
                contentDescription = stringResource(id = R.string.chat_page_save),
                tint = iconTint,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .onClick { onDownload() }
                    .padding(4.dp)
                    .size(iconSize)
            )

            Icon(
                imageVector = HugeIcons.Copy01,
                contentDescription = stringResource(id = R.string.code_block_copy),
                tint = iconTint,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .onClick { onCopy() }
                    .padding(4.dp)
                    .size(iconSize)
            )

            if (canPreview) {
                Icon(
                    imageVector = HugeIcons.View,
                    contentDescription = stringResource(id = R.string.code_block_preview),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick { onPreview() }
                        .padding(4.dp)
                        .size(iconSize)
                )
            }

            if (canFullscreen) {
                Icon(
                    imageVector = HugeIcons.Eye,
                    contentDescription = stringResource(id = R.string.code_block_fullscreen_preview),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick { onFullscreen() }
                        .padding(4.dp)
                        .size(iconSize)
                )
            }
        }
    }
}

private fun codeFileExtension(language: String): String = when (language.lowercase()) {
    "kotlin" -> "kt"
    "java" -> "java"
    "python" -> "py"
    "javascript" -> "js"
    "typescript" -> "ts"
    "cpp", "c++" -> "cpp"
    "c" -> "c"
    "html" -> "html"
    "css" -> "css"
    "xml" -> "xml"
    "json" -> "json"
    "yaml", "yml" -> "yml"
    "markdown", "md" -> "md"
    "sql" -> "sql"
    "sh", "bash" -> "sh"
    "svg" -> "svg"
    else -> "txt"
}

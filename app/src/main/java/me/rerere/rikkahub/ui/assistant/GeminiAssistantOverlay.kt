package me.rerere.rikkahub.ui.assistant

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Rect
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdown
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState

internal val GeminiAssistantUiState.voiceReplyLabel: String
    get() = if (ttsEnabled) "语音回复：开" else "语音回复：关"

@Composable
internal fun GeminiAssistantOverlay(
    state: GeminiAssistantUiState,
    driver: GeminiAssistantSessionDriver?,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onOpenChat: () -> Unit,
    onTouchableBoundsChanged: (Rect) -> Unit,
) {
    var panel by remember { mutableStateOf(AssistantPanel()) }
    var draft by remember { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    val tts = rememberCustomTtsState()
    val speaking by tts.isSpeaking.collectAsStateWithLifecycle()
    val ttsError by tts.error.collectAsStateWithLifecycle()
    val hasActivity = state.generating || state.isSharing || state.attachedScreen != null || state.pendingTools.isNotEmpty()
    LaunchedEffect(hasActivity) {
        if (hasActivity && panel.mode == AssistantMode.LISTENING_CAPSULE) panel = panel.expand()
    }
    LaunchedEffect(state.awaitingScreenDecision) {
        if (state.awaitingScreenDecision) panel = panel.expand()
    }
    val pill = panel.mode == AssistantMode.MINIMIZED_PILL
    val expanded = panel.mode == AssistantMode.EXPANDED_CARD
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(Unit) { entrance.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 380f)) }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        val density = LocalDensity.current
        val direction = LocalLayoutDirection.current
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val margin = with(density) { 10.dp.roundToPx() }
        val space = AssistantDragPhysics(
            IntSize(constraints.maxWidth, constraints.maxHeight),
            IntRect(
                bars.getLeft(density, direction) + margin, bars.getTop(density) + margin,
                bars.getRight(density, direction) + margin, bars.getBottom(density) + margin,
            ),
            WindowInsets.ime.getBottom(density) + margin,
        )
        var panelSize by remember { mutableStateOf(IntSize.Zero) }
        var position by remember { mutableStateOf<Offset?>(null) }
        var dragging by remember { mutableStateOf(false) }
        val origin = position?.round() ?: space.bottomCenter(panelSize)
        val target = if (dragging) space.clamp(origin, panelSize) else space.release(origin, panelSize, pill)
        val animated by animateIntOffsetAsState(
            target, if (dragging || position == null && !pill) snap() else spring(0.8f, 420f), label = "snap",
        )
        val current = space.clamp(if (dragging) target else animated, panelSize)
        val drag = Modifier.pointerInput(space, pill) {
            detectDragGestures(
                onDragStart = {
                    position = space.clamp(animated, panelSize).toOffset()
                    dragging = true
                },
                onDragEnd = { dragging = false },
                onDragCancel = { dragging = false },
            ) { change, delta ->
                change.consume()
                val next = requireNotNull(position) + delta
                val rounded = next.round()
                position = next + (space.clamp(rounded, panelSize) - rounded).toOffset()
            }
        }
        val radius = if (pill) 30.dp else 32.dp
        val bloom = entrance.value
        val lift = ((1f - bloom) * (panelSize.height + bars.getBottom(density) + margin)).toInt()
        Surface(
            modifier = Modifier.absoluteOffset { current + IntOffset(0, lift) }
                .width(with(density) { space.surfaceWidth(panel.mode, this.density).toDp() })
                .heightIn(max = with(density) { space.height.toDp() })
                .onSizeChanged { panelSize = it }
                .graphicsLayer(scaleX = 0.88f + 0.12f * bloom, scaleY = 0.88f + 0.12f * bloom, alpha = bloom.coerceIn(0f, 1f))
                .onGloballyPositioned { coordinates ->
                    val r = touchableBounds(coordinates.boundsInWindow(), false)
                    onTouchableBoundsChanged(Rect(r.left, r.top, r.right, r.bottom))
                }
                .geminiGlow(radius, state),
            shape = RoundedCornerShape(radius),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 4.dp,
            shadowElevation = 8.dp,
        ) {
            // animateContentSize clips its child. Keep that clip inside the shadow and glow.
            val contentSize = Modifier.animateContentSize(spring(dampingRatio = 0.8f, stiffness = 420f))
            if (pill) {
                Row(
                    contentSize.then(drag).fillMaxWidth().clickable { panel = panel.restore() }.padding(horizontal = 18.dp).height(52.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Sparkle()
                    ActivityIndicator(state)
                }
            } else {
                Column(contentSize.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 10.dp)) {
                    Box(drag.fillMaxWidth().height(26.dp), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier.size(40.dp, 5.dp)
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f), CircleShape),
                        )
                    }
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                Modifier.weight(1f).clickable { panel = panel.expand() }.padding(start = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Sparkle()
                                Text(
                                    state.status(driver != null), Modifier.weight(1f), maxLines = 2,
                                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmallEmphasized,
                                )
                                ActivityIndicator(state)
                            }
                            TextButton(onClick = { keyboard?.hide(); panel = panel.minimize() }) { Text("收起") }
                            IconButton(onClick = onClose) {
                                Icon(HugeIcons.Cancel01, "关闭", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        (state.error ?: ttsError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (driver == null) {
                            if (state.error != null) TextButton(onClick = onRetry) { Text("重试") }
                        } else {
                            if (state.microphoneRequired) MicrophonePermission(onClose)
                            if (expanded) {
                                Conversation(state, driver, onOpenChat)
                            }
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val actionSize = Modifier.height(36.dp)
                                val actionPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)
                                FilterChip(
                                    modifier = actionSize,
                                    shape = CircleShape,
                                    selected = state.ttsEnabled,
                                    onClick = {
                                        tts.stop()
                                        driver.setTtsEnabled(!state.ttsEnabled)
                                    },
                                    label = { Text(state.voiceReplyLabel) },
                                )
                                FilledTonalButton(
                                    modifier = actionSize,
                                    shape = CircleShape,
                                    contentPadding = actionPadding,
                                    onClick = {
                                        panel = panel.expand()
                                        driver.captureScreen(false)
                                    },
                                    enabled = !state.sending,
                                ) { Text("看屏幕") }
                                FilledTonalButton(
                                    modifier = actionSize,
                                    shape = CircleShape,
                                    contentPadding = actionPadding,
                                    onClick = {
                                        panel = panel.expand()
                                        driver.setSharing(!state.isSharing)
                                    },
                                ) { Text(if (state.isSharing) "停止共享" else "共享屏幕") }
                                FilledTonalButton(
                                    modifier = actionSize,
                                    shape = CircleShape,
                                    contentPadding = actionPadding,
                                    onClick = {
                                        if (panel.keyboard) keyboard?.hide() else driver.cancelListening()
                                        panel = panel.toggleKeyboard()
                                    },
                                ) { Text(if (panel.keyboard) "收键盘" else "键盘") }
                            }
                            if (expanded) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(onClick = {
                                        tts.stop()
                                        keyboard?.hide()
                                        panel = panel.copy(keyboard = false)
                                        driver.listen()
                                    }) {
                                        Icon(HugeIcons.Mic01, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        val listening = state.voicePhase == AssistantVoicePhase.LISTENING
                                        val label = when {
                                            !listening -> stringResource(R.string.assistant_wake_listen)
                                            LocalConfiguration.current.locales[0].language == "zh" -> "说完发送"
                                            else -> stringResource(R.string.assistant_wake_finish_speech)
                                        }
                                        Text(label)
                                    }
                                    val body = state.reply.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                                    val playing = speaking || state.phase == AssistantPhase.SPEAKING
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (state.voicePhase == AssistantVoicePhase.THINKING_STREAMING) {
                                            TextButton(onClick = driver::stopGeneration) {
                                                Text(if (state.awaitingToolApproval) "取消本轮" else "停止生成")
                                            }
                                        }
                                        if (state.voicePhase == AssistantVoicePhase.ERROR) {
                                            TextButton(onClick = driver::listen) { Text("重新提问") }
                                        }
                                        TextButton(onClick = onOpenChat) {
                                            Text(stringResource(R.string.floating_chat_open_conversation))
                                        }
                                        IconButton(
                                            onClick = {
                                                when {
                                                    speaking -> tts.stop()
                                                    playing -> driver.stopGeneration()
                                                    else -> {
                                                        driver.cancelListening()
                                                        tts.speak(body)
                                                    }
                                                }
                                            },
                                            colors = IconButtonDefaults.iconButtonColors(
                                                contentColor = if (playing) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.42f),
                                            ),
                                            enabled = playing || (!state.generating && state.error == null && body.isNotBlank()),
                                        ) {
                                            Icon(
                                                if (playing) HugeIcons.StopCircle else HugeIcons.VolumeHigh,
                                                if (playing) "停止朗读" else "朗读",
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (panel.keyboard && driver != null) {
                        TextInput(draft, { draft = it }, state) {
                            tts.stop()
                            driver.send(draft) {
                                draft = ""
                                keyboard?.hide()
                                panel = panel.copy(keyboard = false)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MicrophonePermission(onClose: () -> Unit) {
    val context = LocalContext.current
    Text(stringResource(R.string.assistant_wake_microphone_hint), style = MaterialTheme.typography.bodyMedium)
    FilledTonalButton(onClick = {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            onClose()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.assistant_wake_microphone_hint, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.assistant_wake_microphone_hint, Toast.LENGTH_LONG).show()
        }
    }) { Text(stringResource(R.string.assistant_wake_microphone_action)) }
}

@Composable
private fun GeminiAssistantUiState.status(ready: Boolean): String = when {
    !ready -> if (error == null) "正在准备…" else "暂时无法启动"
    partialTranscript.isNotBlank() -> partialTranscript
    voicePhase == AssistantVoicePhase.CONNECTING -> stringResource(R.string.assistant_wake_connecting)
    voicePhase == AssistantVoicePhase.FINALIZING_ASR -> stringResource(R.string.assistant_wake_finalizing)
    phase == AssistantPhase.LISTENING -> "正在聆听…"
    pendingTools.isNotEmpty() -> "等待你的确认"
    awaitingScreenDecision -> "等待截屏确认"
    phase == AssistantPhase.THINKING -> "正在思考…"
    phase == AssistantPhase.STREAMING -> "正在回答…"
    phase == AssistantPhase.SPEAKING -> "正在朗读…"
    else -> "有什么可以帮你？"
}

@Composable
private fun Sparkle() {
    val angle by rememberInfiniteTransition(label = "sparkle").animateFloat(
        -10f, 14f, infiniteRepeatable(tween(1300), RepeatMode.Reverse), label = "tilt",
    )
    Icon(
        HugeIcons.Sparkles, "助手", Modifier.graphicsLayer { rotationZ = angle },
        tint = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun ActivityIndicator(state: GeminiAssistantUiState) {
    if (state.isSharing) Box(Modifier.size(10.dp).background(Color(0xFF20BC79), CircleShape))
    if (state.phase == AssistantPhase.LISTENING) GeminiWaveform(state.audioLevel, Modifier.size(48.dp, 26.dp))
    if (state.generating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
}

@Composable
private fun TextInput(text: String, change: (String) -> Unit, state: GeminiAssistantUiState, send: () -> Unit) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val canSend = !state.sending && (text.isNotBlank() || state.attachedScreen != null)
    OutlinedTextField(
        value = text, onValueChange = change, readOnly = state.sending,
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        placeholder = { Text("输入问题") }, shape = RoundedCornerShape(26.dp), maxLines = 3,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
        keyboardActions = KeyboardActions(onSend = { if (canSend) send() }),
        trailingIcon = { IconButton(onClick = send, enabled = canSend) { Icon(HugeIcons.ArrowUp02, "发送") } },
    )
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
}

@Composable
private fun Conversation(state: GeminiAssistantUiState, driver: GeminiAssistantSessionDriver, onOpenChat: () -> Unit) {
    val context = LocalContext.current
    if (state.isSharing) {
        Surface(
            onClick = { driver.setSharing(false) },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ) {
            Text("正在共享屏幕 · 点击停止", Modifier.padding(12.dp))
        }
    }
    val statusMessage = when (state.captureStatus) {
        ScreenCaptureStatus.CAPTURING -> R.string.assistant_wake_capturing
        ScreenCaptureStatus.NO_PERMISSION -> R.string.assistant_wake_capture_permission
        ScreenCaptureStatus.PROTECTED_SCREEN -> R.string.assistant_wake_capture_protected
        ScreenCaptureStatus.CAPTURE_FAILED -> R.string.assistant_wake_capture_failed
        else -> null
    }
    statusMessage?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
    if (state.awaitingScreenDecision) {
        val sharedTurn = state.captureStatus == ScreenCaptureStatus.IDLE && state.attachedScreen == null
        if (sharedTurn) {
            Text(
                if (state.isSharing) "未能获取不含浮窗的共享画面" else "屏幕共享已停止",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            if (!sharedTurn || state.isSharing) {
                TextButton(onClick = { driver.captureScreen(true) }) { Text(if (sharedTurn) "重试" else "重试截屏") }
            }
            state.attachedScreen?.let { previous ->
                TextButton(onClick = driver::sendExistingScreen) {
                    Text(if (previous.isTextFallback) "使用已有屏幕文字发送" else "使用已有截图发送")
                }
            }
            TextButton(onClick = driver::sendTextOnly) { Text("仅发送文字") }
        }
    }
    AnimatedContent(targetState = state.attachedScreen, label = "screenshot") { attachment ->
        if (attachment != null) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (attachment.isTextFallback) {
                        Text(stringResource(R.string.assistant_wake_screen_text), Modifier.weight(1f))
                    } else {
                        AsyncImage(attachment.thumbnailUri, "已附加截屏", Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)))
                    }
                    TextButton(onClick = { driver.captureScreen(true) }, enabled = !state.sending) { Text("重截") }
                    TextButton(onClick = driver::removeScreenshot, enabled = !state.sending) { Text("移除") }
                }
            }
        } else if (!state.awaitingScreenDecision && state.captureStatus == ScreenCaptureStatus.CAPTURE_FAILED) {
            TextButton(onClick = { driver.captureScreen(true) }) { Text("无障碍重截") }
        }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(scroll.maxValue, state.generating) {
        if (state.generating) scroll.scrollTo(scroll.maxValue)
    }
    Column(
        Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(scroll).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.transcript.isNotBlank()) {
            Surface(
                modifier = Modifier.align(Alignment.End),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Text(state.transcript, Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
            }
        }
        state.reply.forEach { part ->
            when (part) {
                is UIMessagePart.Text -> MaterialMarkdown(
                    part.text, style = MaterialTheme.typography.bodyMedium, streaming = state.generating,
                    onLinkClick = { url ->
                        val uri = url.toUri()
                        if (uri.scheme == "https" || uri.scheme == "http") {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: ActivityNotFoundException) {
                                Toast.makeText(context, "找不到浏览器", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                )
                is UIMessagePart.Image -> AsyncImage(
                    part.url, "生成的图片", Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(18.dp)),
                )
                is UIMessagePart.Tool -> if (!part.isPending) {
                    Text(part.toolName, style = MaterialTheme.typography.labelMedium)
                }
                is UIMessagePart.ServerTool -> Text(part.toolName, style = MaterialTheme.typography.labelMedium)
                else -> Unit
            }
        }
        state.pendingTools.forEach { tool ->
            Text("${tool.toolName}\n${tool.input}")
            Row {
                if (tool.toolName == ASK_USER_TOOL_NAME) {
                    Button(onClick = onOpenChat) { Text("在对话中回答") }
                } else {
                    TextButton(onClick = { driver.approve(tool.toolCallId, false) }) { Text("拒绝") }
                    Button(onClick = { driver.approve(tool.toolCallId, true) }) { Text("允许") }
                }
            }
        }
    }
}

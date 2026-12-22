package me.rerere.rikkahub.ui.pages.assistant.detail

import android.Manifest
import android.os.Build
import androidx.annotation.StringRes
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ui.toast.ToastType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.ChartLineData01
import me.rerere.hugeicons.stroke.ClipboardPaste
import me.rerere.hugeicons.stroke.Clock01
import me.rerere.hugeicons.stroke.Cloud
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.DashboardSpeed02
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.JavaScript
import me.rerere.hugeicons.stroke.Layers01
import me.rerere.hugeicons.stroke.MessageQuestion
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Tap01
import me.rerere.hugeicons.stroke.Time02
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem
import me.rerere.rikkahub.phoneuse.isFloatingChatWindowOn
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.components.ui.permission.PermissionInfo
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.canScheduleExactAlarms
import me.rerere.rikkahub.utils.canWriteSystemSettings
import me.rerere.rikkahub.utils.hasUsageStatsPermission
import me.rerere.rikkahub.utils.isNotificationListenerEnabled
import me.rerere.rikkahub.utils.openAccessibilitySettings
import me.rerere.rikkahub.utils.openExactAlarmSettings
import me.rerere.rikkahub.utils.openNotificationListenerSettings
import me.rerere.rikkahub.utils.openUsageAccessSettings
import me.rerere.rikkahub.utils.openWriteSettingsSettings
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantLocalToolPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.assistant_page_tab_local_tools))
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
        AssistantLocalToolContent(
            innerPadding = innerPadding,
            assistant = assistant,
            onUpdate = { vm.update(it) }
        )
    }
}

@Composable
private fun AssistantLocalToolContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val navController = LocalNavController.current
    val settingsStore: SettingsStore = koinInject()
    val phoneUseManager: PhoneUseManager = koinInject()
    // r10: 虚拟屏轮结束自动销毁开关（全局，放在虚拟屏工具旁边便于发现）
    val virtualScreenManager: me.rerere.rikkahub.vscreen.VirtualScreenManager = koinInject()
    var vsAutoDestroy by remember { mutableStateOf(virtualScreenManager.autoDestroyEnabled) }
    // r11: 到点让 AI 在原会话发言（用户独占总闸）、天气默认城市
    var wakeAiMessage by remember { mutableStateOf(WakePrefs.aiMessageEnabled(context)) }
    var weatherCity by remember { mutableStateOf(WakePrefs.weatherCity(context)) }
    val phoneUseServiceOn = phoneUseManager.controller.collectAsStateWithLifecycle().value != null
    // 系统设置里勾选着但服务没连上：被系统停掉了，要关掉重开。从系统设置回来时重新读
    var phoneUseCheckedInSystem by remember { mutableStateOf(isPhoneUseCheckedInSystem(context)) }
    LifecycleResumeEffect(Unit) {
        phoneUseCheckedInSystem = isPhoneUseCheckedInSystem(context)
        onPauseOrDispose {}
    }
    val phoneUseServiceStopped = !phoneUseServiceOn && phoneUseCheckedInSystem
    val permissionRequiredText =
        stringResource(R.string.assistant_page_local_tools_screen_time_permission_required)
    val floatingWindowRequiredText =
        stringResource(R.string.assistant_page_local_tools_phone_use_floating_window_required)
    val enableServiceText = stringResource(R.string.assistant_page_local_tools_phone_use_enable_service)
    val restartServiceText = stringResource(R.string.assistant_page_local_tools_phone_use_restart_service)
    val systemSettingsPermissionText =
        stringResource(R.string.assistant_page_local_tools_system_settings_permission_required)
    val alarmsPermissionText =
        stringResource(R.string.assistant_page_local_tools_alarms_permission_required)
    val notificationsPermissionText =
        stringResource(R.string.assistant_page_local_tools_notifications_permission_required)
    val mediaControlPermissionText =
        stringResource(R.string.assistant_page_local_tools_media_control_permission_required)

    val calendarPermissionState = rememberPermissionState(
        permissions = setOf(
            PermissionInfo(
                permission = Manifest.permission.READ_CALENDAR,
                displayName = { Text(stringResource(R.string.permission_calendar_read)) },
                usage = { Text(stringResource(R.string.permission_calendar_read_desc)) },
                required = true
            ),
            PermissionInfo(
                permission = Manifest.permission.WRITE_CALENDAR,
                displayName = { Text(stringResource(R.string.permission_calendar_write)) },
                usage = { Text(stringResource(R.string.permission_calendar_write_desc)) },
                required = true
            ),
        )
    )
    PermissionManager(permissionState = calendarPermissionState)

    // MOD r20: 文件与相册检索需要照片/视频运行时权限（Android 14+ 含部分访问权限）
    val fileSearchPermissions = remember {
        buildSet {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(PermissionInfo(
                    permission = Manifest.permission.READ_MEDIA_IMAGES,
                    displayName = { Text(stringResource(R.string.permission_check_media)) },
                    usage = { Text(stringResource(R.string.permission_check_media)) },
                    required = true
                ))
                add(PermissionInfo(
                    permission = Manifest.permission.READ_MEDIA_VIDEO,
                    displayName = { Text(stringResource(R.string.permission_check_media)) },
                    usage = { Text(stringResource(R.string.permission_check_media)) },
                    required = true
                ))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    add(PermissionInfo(
                        permission = Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                        displayName = { Text(stringResource(R.string.permission_check_media)) },
                        usage = { Text(stringResource(R.string.permission_check_media)) },
                        required = true
                    ))
                }
            } else {
                add(PermissionInfo(
                    permission = Manifest.permission.READ_EXTERNAL_STORAGE,
                    displayName = { Text(stringResource(R.string.permission_check_media)) },
                    usage = { Text(stringResource(R.string.permission_check_media)) },
                    required = true
                ))
            }
        }
    }
    val fileSearchPermissionState = rememberPermissionState(permissions = fileSearchPermissions)
    PermissionManager(permissionState = fileSearchPermissionState)

    fun toggleLocalTool(option: LocalToolOption, enabled: Boolean) {
        // 没有悬浮窗就看不到 AI 在做什么、也不方便随时停下，先去把它打开，这次不开启工具
        if (enabled && option == LocalToolOption.PhoneUse &&
            !isFloatingChatWindowOn(context, settingsStore.settingsFlow.value)
        ) {
            toaster.show(message = floatingWindowRequiredText, type = ToastType.Warning)
            navController.navigate(Screen.SettingPreferencesNotification)
            return
        }
        // 无障碍服务还没开时带用户去系统设置，开关照常打开，开完服务就能用
        if (enabled && option == LocalToolOption.PhoneUse && !phoneUseServiceOn) {
            toaster.show(
                message = if (phoneUseServiceStopped) restartServiceText else enableServiceText,
                type = ToastType.Warning,
            )
            context.openAccessibilitySettings()
        }
        if (enabled && option == LocalToolOption.ScreenTime && !context.hasUsageStatsPermission()) {
            toaster.show(message = permissionRequiredText, type = ToastType.Warning)
            context.openUsageAccessSettings()
        }
        if (enabled && option == LocalToolOption.Calendar && !calendarPermissionState.allPermissionsGranted) {
            calendarPermissionState.requestPermissions()
            return
        }
        // 特殊权限没给时带用户去授权页，开关照常打开，授完权就能用
        if (enabled && option == LocalToolOption.SystemSettings && !context.canWriteSystemSettings()) {
            toaster.show(message = systemSettingsPermissionText, type = ToastType.Warning)
            context.openWriteSettingsSettings()
        }
        if (enabled && option == LocalToolOption.Alarms && !context.canScheduleExactAlarms()) {
            toaster.show(message = alarmsPermissionText, type = ToastType.Warning)
            context.openExactAlarmSettings()
        }
        if (enabled && option == LocalToolOption.Notifications && !context.isNotificationListenerEnabled()) {
            toaster.show(message = notificationsPermissionText, type = ToastType.Warning)
            context.openNotificationListenerSettings()
        }
        // MOD r20: 媒体控制读取当前播放需要通知使用权；文件检索开启时申请照片/视频权限
        if (enabled && option == LocalToolOption.MediaControl && !context.isNotificationListenerEnabled()) {
            toaster.show(message = mediaControlPermissionText, type = ToastType.Warning)
            context.openNotificationListenerSettings()
        }
        if (enabled && option == LocalToolOption.FileSearch && !fileSearchPermissionState.allPermissionsGranted) {
            fileSearchPermissionState.requestPermissions()
        }
        val newLocalTools = if (enabled) {
            assistant.localTools + option
        } else {
            assistant.localTools - option
        }
        onUpdate(assistant.copy(localTools = newLocalTools))
    }

    fun CardGroupScope.toolItem(
        option: LocalToolOption,
        icon: ImageVector,
        title: @Composable () -> Unit,
        description: @Composable () -> Unit,
    ) {
        val checked = assistant.localTools.contains(option)
        switchItem(
            checked = checked,
            onCheckedChange = { toggleLocalTool(option, it) },
            // 图标底色跟着开关状态变化
            leadingContent = {
                CardGroupIcon(
                    icon = icon,
                    containerColor = if (checked) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = if (checked) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            },
            supportingContent = description,
            headlineContent = title,
        )
    }

    fun CardGroupScope.toolItem(
        option: LocalToolOption,
        icon: ImageVector,
        @StringRes title: Int,
        @StringRes description: Int,
    ) = toolItem(
        option = option,
        icon = icon,
        title = { Text(stringResource(title)) },
        description = { Text(stringResource(description)) },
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
        CardGroup {
            toolItem(
                option = LocalToolOption.JavascriptEngine,
                icon = HugeIcons.JavaScript,
                title = R.string.assistant_page_local_tools_javascript_engine_title,
                description = R.string.assistant_page_local_tools_javascript_engine_desc,
            )
            toolItem(
                option = LocalToolOption.TimeInfo,
                icon = HugeIcons.Clock01,
                title = R.string.assistant_page_local_tools_time_info_title,
                description = R.string.assistant_page_local_tools_time_info_desc,
            )
            toolItem(
                option = LocalToolOption.DeviceInfo,
                icon = HugeIcons.DashboardSpeed02,
                title = R.string.assistant_page_local_tools_device_info_title,
                description = R.string.assistant_page_local_tools_device_info_desc,
            )
            toolItem(
                option = LocalToolOption.Clipboard,
                icon = HugeIcons.ClipboardPaste,
                title = R.string.assistant_page_local_tools_clipboard_title,
                description = R.string.assistant_page_local_tools_clipboard_desc,
            )
            toolItem(
                option = LocalToolOption.Tts,
                icon = HugeIcons.VolumeHigh,
                title = R.string.assistant_page_local_tools_tts_title,
                description = R.string.assistant_page_local_tools_tts_desc,
            )
            toolItem(
                option = LocalToolOption.AskUser,
                icon = HugeIcons.MessageQuestion,
                title = R.string.assistant_page_local_tools_ask_user_title,
                description = R.string.assistant_page_local_tools_ask_user_desc,
            )
            toolItem(
                option = LocalToolOption.ScreenTime,
                icon = HugeIcons.SmartPhone01,
                title = R.string.assistant_page_local_tools_screen_time_title,
                description = R.string.assistant_page_local_tools_screen_time_desc,
            )
            toolItem(
                option = LocalToolOption.Calendar,
                icon = HugeIcons.Calendar03,
                title = R.string.assistant_page_local_tools_calendar_title,
                description = R.string.assistant_page_local_tools_calendar_desc,
            )
            // MOD r20: 文件与相册检索（MediaStore 图片/视频/文件）
            toolItem(
                option = LocalToolOption.FileSearch,
                icon = HugeIcons.Files02,
                title = R.string.assistant_page_local_tools_file_search_title,
                description = R.string.assistant_page_local_tools_file_search_desc,
            )
            toolItem(
                option = LocalToolOption.ImageGeneration,
                icon = HugeIcons.Image02,
                title = R.string.assistant_page_local_tools_image_generation_title,
                description = R.string.assistant_page_local_tools_image_generation_desc,
            )
            // r11: 天气工具 + 默认城市（早安简报和手动问天气都用它）
            toolItem(
                option = LocalToolOption.Weather,
                icon = HugeIcons.Cloud,
                title = R.string.assistant_page_local_tools_weather_title,
                description = R.string.assistant_page_local_tools_weather_desc,
            )
            if (LocalToolOption.Weather in assistant.localTools) {
                formItem(
                    headlineContent = { Text(stringResource(R.string.assistant_page_local_tools_weather_city_label)) },
                    supportingContent = { Text(stringResource(R.string.assistant_page_local_tools_weather_city_desc)) },
                ) {
                    OutlinedTextField(
                        value = weatherCity,
                        onValueChange = {
                            weatherCity = it
                            WakePrefs.setWeatherCity(context, it)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }
            toolItem(
                option = LocalToolOption.ChartDisplay,
                icon = HugeIcons.ChartLineData01,
                title = R.string.assistant_page_local_tools_chart_display_title,
                description = R.string.assistant_page_local_tools_chart_display_desc,
            )
            toolItem(
                option = LocalToolOption.SystemSettings,
                icon = HugeIcons.Settings02,
                title = R.string.assistant_page_local_tools_system_settings_title,
                description = R.string.assistant_page_local_tools_system_settings_desc,
            )
            toolItem(
                option = LocalToolOption.Alarms,
                icon = HugeIcons.Time02,
                title = R.string.assistant_page_local_tools_alarms_title,
                description = R.string.assistant_page_local_tools_alarms_desc,
            )
            // r11: 到点让 AI 在原会话发言的总闸（用户独占，AI 无法修改；关掉后只剩普通提醒通知）
            switchItem(
                checked = wakeAiMessage,
                onCheckedChange = {
                    wakeAiMessage = it
                    WakePrefs.setAiMessageEnabled(context, it)
                },
                leadingContent = {
                    CardGroupIcon(
                        icon = HugeIcons.Time02,
                        containerColor = if (wakeAiMessage) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = if (wakeAiMessage) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_wake_ai_message_desc))
                },
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_wake_ai_message_title))
                },
            )
            toolItem(
                option = LocalToolOption.Notifications,
                icon = HugeIcons.Notification01,
                title = R.string.assistant_page_local_tools_notifications_title,
                description = R.string.assistant_page_local_tools_notifications_desc,
            )
            // MOD r20: 媒体控制（MediaSession 状态 + 播放/暂停/切歌/进度）
            toolItem(
                option = LocalToolOption.MediaControl,
                icon = HugeIcons.MusicNote03,
                title = R.string.assistant_page_local_tools_media_control_title,
                description = R.string.assistant_page_local_tools_media_control_desc,
            )
            toolItem(
                option = LocalToolOption.VirtualScreen,
                icon = HugeIcons.Layers01,
                title = R.string.assistant_page_local_tools_virtual_screen_title,
                description = R.string.assistant_page_local_tools_virtual_screen_desc,
            )
            // r18.5: Shizuku ADB shell（默认关闭，开启后工具首次调用会触发 Shizuku 授权）
            toolItem(
                option = LocalToolOption.ShizukuShell,
                icon = HugeIcons.ComputerTerminal01,
                title = R.string.assistant_page_local_tools_shizuku_shell_title,
                description = R.string.assistant_page_local_tools_shizuku_shell_desc,
            )
            switchItem(
                checked = vsAutoDestroy,
                onCheckedChange = {
                    vsAutoDestroy = it
                    virtualScreenManager.autoDestroyEnabled = it
                },
                leadingContent = {
                    CardGroupIcon(
                        icon = HugeIcons.Layers01,
                        containerColor = if (vsAutoDestroy) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = if (vsAutoDestroy) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_virtual_screen_auto_destroy_desc))
                },
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_virtual_screen_auto_destroy_title))
                },
            )
            // 只有 github 渠道的 Android 11 及以上才有
            if (PhoneUseManager.isSupported) {
                toolItem(
                    option = LocalToolOption.PhoneUse,
                    icon = HugeIcons.Tap01,
                    title = { Text(stringResource(R.string.assistant_page_local_tools_phone_use_title)) },
                    description = {
                        Column {
                            Text(stringResource(R.string.assistant_page_local_tools_phone_use_desc))
                            // 开了工具但服务没开时模型调用会直接报错，在这里说明原因
                            if (LocalToolOption.PhoneUse in assistant.localTools && !phoneUseServiceOn) {
                                Text(
                                    text = stringResource(
                                        if (phoneUseServiceStopped) {
                                            R.string.assistant_page_local_tools_phone_use_service_stopped
                                        } else {
                                            R.string.assistant_page_local_tools_phone_use_service_off
                                        }
                                    ),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    },
                )
            }
        }
    }
}

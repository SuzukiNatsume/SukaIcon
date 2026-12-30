// Controls adapted from KernelSU SettingsMiuix and ColorPaletteScreenMiuix, GPL-3.0-or-later.
// Source revision: 2fe188310309bd7a7c9b5a80beed6f14469c6cd2.
package io.github.suzukinatsume.monoiconglass.ui.screens

import io.github.suzukinatsume.monoiconglass.config.MonetStyle
import android.content.ClipData
import android.content.ClipboardManager
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Colorize
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.suzukinatsume.monoiconglass.config.ConfigManager
import io.github.suzukinatsume.monoiconglass.config.GlassAppearance
import io.github.suzukinatsume.monoiconglass.config.GlassRefractionLab
import io.github.suzukinatsume.monoiconglass.config.IconTint
import io.github.suzukinatsume.monoiconglass.config.SystemAccent
import io.github.suzukinatsume.monoiconglass.hook.AccentSyncService
import io.github.suzukinatsume.monoiconglass.hook.HyperOs4ThemeSync
import io.github.suzukinatsume.monoiconglass.hook.UserThemeOperation
import io.github.suzukinatsume.monoiconglass.theme.render.IconTintFilter
import io.github.suzukinatsume.monoiconglass.theme.wallpaper.WallpaperSnapshot
import io.github.suzukinatsume.monoiconglass.theme.wallpaper.WallpaperSourceRepository
import io.github.suzukinatsume.monoiconglass.ui.LocalStrings
import io.github.suzukinatsume.monoiconglass.ui.UiLanguage
import io.github.suzukinatsume.monoiconglass.ui.uiLanguage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.time.LocalTime
import kotlin.math.roundToInt

/**
 * Liquid Glass icon, notification/control-center glass, and decoupled system accent settings.
 */
@Composable
fun IconStyleScreen(
    modifier: Modifier = Modifier,
    wallpaperSnapshot: WallpaperSnapshot? = null,
) {
    val strings = LocalStrings.current
    val repositoryWallpaper by WallpaperSourceRepository.state.collectAsState()
    var glassAppearance by remember { mutableStateOf(ConfigManager.glassAppearance()) }
    var useNeuralRenderer by remember { mutableStateOf(ConfigManager.experimentalNeuralRenderer()) }
    var notifBlur by remember { mutableIntStateOf(ConfigManager.shadeBlur()) }
    var notifTint by remember { mutableIntStateOf(ConfigManager.notificationTint()) }
    var lockscreenBackdrop by remember { mutableStateOf(ConfigManager.notificationLockscreenBackdrop()) }
    var islandTransparency by remember { mutableIntStateOf(ConfigManager.islandTransparency()) }
    var islandClarity by remember { mutableIntStateOf(ConfigManager.islandClarity()) }
    var ctrlBlur by remember { mutableIntStateOf(ConfigManager.controlCenterBlur()) }
    var ctrlTint by remember { mutableIntStateOf(ConfigManager.controlCenterTint()) }
    var refractLab by remember { mutableStateOf(ConfigManager.refractLabSnapshotFromUi()) }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        val listener: (String?) -> Unit = {
            scope.launch {
                glassAppearance = ConfigManager.glassAppearance()
                useNeuralRenderer = ConfigManager.experimentalNeuralRenderer()
                notifBlur = ConfigManager.shadeBlur()
                notifTint = ConfigManager.notificationTint()
                lockscreenBackdrop = ConfigManager.notificationLockscreenBackdrop()
                islandTransparency = ConfigManager.islandTransparency()
                islandClarity = ConfigManager.islandClarity()
                ctrlBlur = ConfigManager.controlCenterBlur()
                ctrlTint = ConfigManager.controlCenterTint()
                refractLab = ConfigManager.refractLabSnapshotFromUi()
            }
        }
        ConfigManager.addOnConfigChangedListener(listener)
        onDispose { ConfigManager.removeOnConfigChangedListener(listener) }
    }

    Column(modifier = modifier.padding(top = 12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(PageSpacing.betweenCards)) {
            val language = strings.uiLanguage
            fun label(zh: String, ja: String, en: String) = when (language) {
                UiLanguage.CHINESE -> zh
                UiLanguage.JAPANESE -> ja
                UiLanguage.ENGLISH -> en
            }
            val context = LocalContext.current.applicationContext
            val operation by UserThemeOperation.busy.collectAsState()
            val service by ConfigManager.serviceState.collectAsState()
            val controlsEnabled = operation == null && service != null && ConfigManager.isEnabledFromUi()

            Card(modifier = Modifier.padding(horizontal = PageSpacing.gutter)) {
                val labels = listOf("Original", "Dark", "Clear Light", "Clear Dark", "Auto Wallpaper", "Auto Time", "Tinted Light", "Tinted Dark")
                OverlayDropdownPreference(
                    title = label("玻璃外观", "ガラスの外観", "Glass appearance"),
                    items = labels,
                    selectedIndex = glassAppearance.ordinal,
                    startAction = { IconStylePreferenceIcon(Icons.Rounded.Style) },
                    modifier = Modifier.testTag("glass-mode"),
                    enabled = controlsEnabled,
                    onSelectedIndexChange = { index ->
                        val choice = GlassAppearance.entries[index]
                        if (HyperOs4ThemeSync.requestAppearance(context, choice)) glassAppearance = choice
                    },
                )
                if (glassAppearance.isTinted) {
                    val savedTint = rememberIconTint()
                    var tint by remember(savedTint) { mutableStateOf(savedTint) }
                    DisposableEffect(Unit) {
                        onDispose { IconTint.setPreview(null) }
                    }
                    fun commitTint() {
                        IconTint.setPreview(null)
                        if (!HyperOs4ThemeSync.requestIconTint(context, tint)) tint = IconTint.read(context)
                    }
                    IconStyleSlider(
                        title = label("图标色相", "アイコンの色相", "Icon hue"),
                        summary = label("两种 Tinted 图标共用这组配色。", "2 種類の Tinted アイコンで同じ配色を使用します。", "Both Tinted icon sets share this palette."),
                        icon = Icons.Rounded.Colorize,
                        value = tint.hue,
                        startLabel = "0°",
                        endLabel = "360°",
                        tag = "desktop-icon-hue",
                        onValueChange = {
                            tint = tint.copy(hue = it)
                            IconTint.setPreview(tint)
                        },
                        onValueChangeFinished = ::commitTint,
                        enabled = controlsEnabled,
                        maximum = 360,
                        unit = "°",
                        swatchArgb = IconTint.hueColorArgb(tint.hue),
                    )
                    IconStyleSlider(
                        title = label("图标着色强度", "アイコンの着色の強さ", "Icon tint strength"),
                        summary = label("松手后同步当前图标集。", "スライダーを離すと使用中のセットを同期します。", "Release to sync the current icon set."),
                        icon = Icons.Rounded.Style,
                        value = tint.strength,
                        startLabel = "0%",
                        endLabel = "100%",
                        tag = "desktop-icon-strength",
                        onValueChange = {
                            tint = tint.copy(strength = it)
                            IconTint.setPreview(tint)
                        },
                        onValueChangeFinished = ::commitTint,
                        enabled = controlsEnabled,
                    )
                }
                TextButton(
                    text = label("增量更新当前图标集", "現在のアイコンセットを差分更新", "Update current icon set incrementally"),
                    enabled = controlsEnabled && glassAppearance != GlassAppearance.ORIGINAL,
                    onClick = { HyperOs4ThemeSync.requestIconSetUpdate(context, HyperOs4ThemeSync.IconUpdate.INCREMENTAL_SET) },
                    modifier = Modifier.fillMaxWidth().testTag("icon-update-current"),
                )
                IconUpdateProgress(language)
            }

            Card(modifier = Modifier.padding(horizontal = PageSpacing.gutter)) {
                SwitchPreference(
                    title = label(
                        "使用实验性图标渲染功能",
                        "実験的なアイコンレンダリング機能を使用",
                        "Use Experimental Icon Rendering Feature",
                    ),
                    summary = label(
                        "启用 3.6 端侧神经网络图标渲染；关闭时默认使用 3.5.3 经典渲染逻辑。",
                        "3.6 のオンデバイスモデルでアイコンを生成します。オフ時は 3.5.3 従来方式を使用します。",
                        "Use the 3.6 on-device neural icon renderer; turn off to use the classic 3.5.3 renderer.",
                    ),
                    checked = useNeuralRenderer,
                    enabled = controlsEnabled && glassAppearance != GlassAppearance.ORIGINAL,
                    modifier = Modifier.testTag("experimental-neural-renderer"),
                    onCheckedChange = { enabled ->
                        if (HyperOs4ThemeSync.requestExperimentalNeuralRenderer(context, enabled)) {
                            useNeuralRenderer = enabled
                        }
                    },
                )
            }

            Card(modifier = Modifier.padding(horizontal = PageSpacing.gutter)) {
                OverlayDropdownPreference(
                    title = label("玻璃预设", "ガラスプリセット", "Glass preset"),
                    items = listOf("iOS 27 Preset", "HyperOS 4 Preset", label("无预设 · 手动", "プリセットなし・手動", "No preset · Manual")),
                    selectedIndex = refractLab.profile.ordinal,
                    startAction = { IconStylePreferenceIcon(Icons.Rounded.Tune) },
                    modifier = Modifier.testTag("glass-preset"),
                    onSelectedIndexChange = { index ->
                        ConfigManager.setGlassProfile(GlassRefractionLab.Profile.entries[index])
                        refractLab = ConfigManager.refractLabSnapshotFromUi()
                    },
                )
                if (refractLab.profile == GlassRefractionLab.Profile.MANUAL) {
                    TextButton(
                        text = label("复制当前参数", "パラメータをコピー", "Copy values"),
                        onClick = {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(ClipData.newPlainText("SukaIcon glass parameters", refractLab.formatForClipboard()))
                            Toast.makeText(
                                context,
                                label("已复制玻璃参数", "ガラスパラメータをコピーしました", "Copied glass parameters"),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                        modifier = Modifier.fillMaxWidth().testTag("refract-lab-copy"),
                    )
                    var currentSection: GlassRefractionLab.Section? = null
                    for (param in GlassRefractionLab.params) {
                        if (param.section != currentSection) {
                            currentSection = param.section
                            Text(
                                text = if (language == UiLanguage.CHINESE) param.section.titleZh else param.section.titleEn,
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 2.dp),
                            )
                        }
                        RefractionParamSlider(
                            param = param,
                            value = refractLab.values[param.id] ?: param.defaultInt,
                            language = language,
                            enabled = true,
                            onValueChange = { next ->
                                refractLab = refractLab.copy(values = refractLab.values + (param.id to next))
                            },
                            onValueChangeFinished = {
                                ConfigManager.setRefractLabInt(param, refractLab.values[param.id] ?: param.defaultInt)
                            },
                        )
                    }
                }
            }

            Card(modifier = Modifier.padding(horizontal = PageSpacing.gutter)) {
                NotificationTintPreview(
                    if (refractLab.supportsPanelAdjustments) notifTint else 0,
                    notifBlur,
                    refractLab.glassBlurPercent,
                    label("通知中心", "通知センター", "Notifications"),
                    (wallpaperSnapshot ?: repositoryWallpaper).bitmap,
                )
                SwitchPreference(
                    title = label("通知下拉背景对齐锁屏", "通知背景をロック画面に同期", "Match lockscreen backdrop"),
                    summary = label(
                        "复刻 iOS 27 下拉帘，下拉通知时展示锁屏壁纸并平滑衔接控制中心。",
                        "iOS 27 風に通知シェード背面へロック画面の壁紙を表示し、切り替えを滑らかにします。",
                        "Show the lockscreen wallpaper behind the notification pull-down like iOS 27.",
                    ),
                    checked = lockscreenBackdrop,
                    onCheckedChange = { checked ->
                        lockscreenBackdrop = checked
                        ConfigManager.setNotificationLockscreenBackdrop(checked)
                    },
                    startAction = { IconStylePreferenceIcon(Icons.Rounded.Wallpaper) },
                    modifier = Modifier.testTag("notification-lockscreen-backdrop"),
                )
                IconStyleSlider(
                    title = label("通知中心玻璃", "通知センターのガラス", "Notification glass"),
                    summary = label("向左更清晰，向右更磨砂着色。", "左でクリア、右で磨りガラス着色。", "Slide left for clear glass or right for frosted tint."),
                    icon = Icons.Rounded.Style,
                    value = notifTint,
                    minimum = -100,
                    centerLabel = label("系统默认", "標準", "Default"),
                    startLabel = label("清晰", "クリア", "Clear"),
                    endLabel = label("着色", "色付き", "Tinted"),
                    tag = "notification-glass-tint",
                    onValueChange = { notifTint = it },
                    enabled = refractLab.supportsPanelAdjustments,
                    onValueChangeFinished = { ConfigManager.setNotificationTint(notifTint) },
                )
                IconStyleSlider(
                    title = label("通知背景模糊", "通知の背景ぼかし", "Notification background blur"),
                    summary = label("单独调整通知下拉后方的整屏背景模糊（默认 100%）。", "通知背面のぼかし量を調整します（標準 100%）。", "Adjust the backdrop blur behind notifications (default 100%)."),
                    icon = Icons.Rounded.Style,
                    value = notifBlur,
                    startLabel = label("清晰", "クリア", "Clear"),
                    endLabel = label("100%", "100%", "100%"),
                    tag = "shade-background-blur",
                    onValueChange = { notifBlur = it },
                    onValueChangeFinished = { ConfigManager.setShadeBlur(notifBlur) },
                )
            }

            Card(modifier = Modifier.padding(horizontal = PageSpacing.gutter)) {
                Text(
                    text = label("展开灵动岛", "展開ダイナミックアイランド", "Expanded Dynamic Island"),
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 2.dp),
                )
                IconStyleSlider(
                    title = label("展开灵动岛透明度", "展開アイランド透明度", "Expanded island transparency"),
                    summary = label(
                        "保持深色底，单独调节展开灵动岛的通透程度（默认 40%）。",
                        "ダークベースを保ったまま、展開時の透明度を個別に調整します（標準 40%）。",
                        "Keep dark backing and adjust expanded Dynamic Island transparency (default 40%).",
                    ),
                    icon = Icons.Rounded.Style,
                    value = islandTransparency,
                    startLabel = label("实底", "不透明", "Opaque"),
                    endLabel = label("通透", "透過", "Transparent"),
                    tag = "dynamic-island-transparency",
                    onValueChange = { islandTransparency = it },
                    onValueChangeFinished = { ConfigManager.setIslandTransparency(islandTransparency) },
                )
                IconStyleSlider(
                    title = label("展开灵动岛清晰度", "展開アイランド清晰度", "Expanded island clarity"),
                    summary = label(
                        "单独调节展开灵动岛背景清晰度；外缘高光自动与通知预设一致。",
                        "展開時の背景クリア度を個別に調整します。外縁ハイライトは通知プリセットに連動します。",
                        "Adjust expanded Dynamic Island backdrop clarity; rim highlight matches the notification preset.",
                    ),
                    icon = Icons.Rounded.Tune,
                    value = islandClarity,
                    startLabel = label("默认", "標準", "Default"),
                    endLabel = label("清晰", "クリア", "Clear"),
                    tag = "dynamic-island-clarity",
                    onValueChange = { islandClarity = it },
                    onValueChangeFinished = { ConfigManager.setIslandClarity(islandClarity) },
                )
            }

            Card(modifier = Modifier.padding(horizontal = PageSpacing.gutter)) {
                NotificationTintPreview(
                    if (refractLab.supportsPanelAdjustments) ctrlTint else 0,
                    ctrlBlur,
                    refractLab.glassBlurPercent,
                    label("控制中心", "コントロールセンター", "Control Center"),
                    (wallpaperSnapshot ?: repositoryWallpaper).bitmap,
                )
                IconStyleSlider(
                    title = label("控制中心与音量玻璃", "コントロールセンター・音量ガラス", "Control Center & volume glass"),
                    summary = label("联动控制中心磁贴与音量滑块；向左清晰，向右着色。", "コントロールセンターと音量スライダーに連動します。", "Applies to Control Center tiles and volume slider."),
                    icon = Icons.Rounded.Style,
                    value = ctrlTint,
                    minimum = -100,
                    centerLabel = label("系统默认", "標準", "Default"),
                    startLabel = label("清晰", "クリア", "Clear"),
                    endLabel = label("着色", "色付き", "Tinted"),
                    tag = "control-center-glass-tint",
                    onValueChange = { ctrlTint = it },
                    enabled = refractLab.supportsPanelAdjustments,
                    onValueChangeFinished = { ConfigManager.setControlCenterTint(ctrlTint) },
                )
                IconStyleSlider(
                    title = label("控制中心背景模糊", "コントロールセンターの背景ぼかし", "Control Center background blur"),
                    summary = label("单独调整控制中心后方的整屏背景模糊（默认 100%）。", "コントロールセンター背面のぼかし量を調整します（標準 100%）。", "Adjust the backdrop blur behind Control Center (default 100%)."),
                    icon = Icons.Rounded.Style,
                    value = ctrlBlur,
                    startLabel = label("清晰", "クリア", "Clear"),
                    endLabel = label("100%", "100%", "100%"),
                    tag = "control-center-background-blur",
                    onValueChange = { ctrlBlur = it },
                    onValueChangeFinished = { ConfigManager.setControlCenterBlur(ctrlBlur) },
                )
            }

            val draft by ConfigManager.accentDraft.collectAsState()
            val accentSyncStatus by AccentSyncService.status.collectAsState()
            Card(modifier = Modifier.padding(horizontal = PageSpacing.gutter)) {
                SystemAccentCardContent(
                    selected = draft.accent,
                    style = draft.style,
                    status = accentSyncStatus,
                    language = language,
                    enabled = controlsEnabled,
                    onSelect = { AccentSyncService.select(it) },
                    onSyncApps = { AccentSyncService.start(context) },
                )
            }
        }
    }
}

@Composable
internal fun GlobalIconStylePreview() {
    var glassAppearance by remember { mutableStateOf(ConfigManager.glassAppearance()) }
    var useNeuralRenderer by remember { mutableStateOf(ConfigManager.experimentalNeuralRenderer()) }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        val listener: (String?) -> Unit = { key ->
            if (key == null || key == ConfigManager.KEY_GLASS) {
                scope.launch { glassAppearance = ConfigManager.glassAppearance() }
            }
        }
        ConfigManager.addOnConfigChangedListener(listener)
        onDispose { ConfigManager.removeOnConfigChangedListener(listener) }
    }
    GlassIconStylePreview(glassAppearance)
}

@Composable
private fun rememberIconTint(): IconTint {
    val context = LocalContext.current.applicationContext
    val tint by produceState(IconTint.read(context), context) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> value = IconTint.read(context) }
        val prefs = IconTint.preferences(context)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = IconTint.read(context)
        awaitDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return tint
}

@Composable
private fun GlassIconStylePreview(appearance: GlassAppearance) {
    val context = LocalContext.current
    val wallpaper by WallpaperSourceRepository.state.collectAsState()
    val systemNight = LocalConfiguration.current.isNightModeActive
    val hour by produceState(LocalTime.now().hour, appearance) {
        if (appearance == GlassAppearance.AUTO_TIME) {
            while (true) {
                val now = LocalTime.now()
                value = now.hour
                delay((60L - now.second) * 1000)
            }
        }
    }
    val resolved = remember(context, appearance, hour, systemNight, wallpaper) { appearance.resolve(context, hour) }
    val savedTint = if (appearance.isTinted) rememberIconTint() else null
    val liveTint by IconTint.preview.collectAsState()
    val tint = if (appearance.isTinted) (liveTint ?: savedTint) else null
    val filter = remember(resolved, tint) { resolved?.let { IconTintFilter.create(tint, it) } }
    IconStylePreview(
        previewKey = "glass:${resolved?.name ?: "original"}:${tint?.renderKey.orEmpty()}",
        loadExamples = { ctx -> IconStylePreviewRepository.loadGlassExamples(ctx, resolved, filter) },
        modifier = Modifier.padding(horizontal = PageSpacing.gutter).padding(top = 12.dp, bottom = 12.dp),
    )
}

/** KernelSU's BasicComponent + bottomAction Slider layout, with explicit endpoints. */
@Composable
internal fun IconStyleSlider(
    title: String,
    summary: String,
    icon: ImageVector,
    value: Int,
    startLabel: String,
    endLabel: String,
    tag: String,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit,
    enabled: Boolean = true,
    minimum: Int = 0,
    centerLabel: String? = null,
    maximum: Int = 100,
    unit: String = "%",
    swatchArgb: Int? = null,
) {
    BasicComponent(
        title = title,
        summary = summary,
        startAction = { IconStylePreferenceIcon(icon) },
        endActions = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (swatchArgb != null) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(Color(swatchArgb))
                            .border(1.dp, MiuixTheme.colorScheme.outline, CircleShape),
                    )
                }
                Text("$value$unit", color = MiuixTheme.colorScheme.onSurfaceVariantActions)
            }
        },
        bottomAction = {
            Column {
                Slider(
                    value = value.toFloat(),
                    onValueChange = { onValueChange(it.roundToInt().coerceIn(minimum, maximum)) },
                    onValueChangeFinished = onValueChangeFinished,
                    valueRange = minimum.toFloat()..maximum.toFloat(),
                    steps = 0,
                    enabled = enabled,
                    modifier = Modifier.testTag(tag).semantics {
                        contentDescription = title
                        if (!enabled) disabled()
                        setProgress { target ->
                            if (!enabled) return@setProgress false
                            onValueChange(target.roundToInt().coerceIn(minimum, maximum))
                            onValueChangeFinished()
                            true
                        }
                    },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(startLabel, style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    if (centerLabel != null) Text(centerLabel, style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    Text(endLabel, style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        },
    )
}

@Composable
private fun RefractionParamSlider(
    param: GlassRefractionLab.Param,
    value: Int,
    language: UiLanguage,
    enabled: Boolean,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    val title = if (language == UiLanguage.CHINESE) param.titleZh else param.titleEn
    val summary = if (language == UiLanguage.CHINESE) param.summaryZh else param.summaryEn
    BasicComponent(
        title = title,
        summary = summary,
        endActions = {
            Text(
                param.formatValue(value),
                color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                fontWeight = FontWeight.Medium,
            )
        },
        bottomAction = {
            Column {
                Slider(
                    value = value.toFloat(),
                    onValueChange = { onValueChange(it.roundToInt().coerceIn(param.minInt, param.maxInt)) },
                    onValueChangeFinished = onValueChangeFinished,
                    valueRange = param.minInt.toFloat()..param.maxInt.toFloat(),
                    steps = 0,
                    enabled = enabled,
                    modifier = Modifier.testTag("refract-${param.id}").semantics {
                        contentDescription = title
                        if (!enabled) disabled()
                        setProgress { target ->
                            if (!enabled) return@setProgress false
                            onValueChange(target.roundToInt().coerceIn(param.minInt, param.maxInt))
                            onValueChangeFinished()
                            true
                        }
                    },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        param.formatValue(param.minInt),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        "${if (language == UiLanguage.CHINESE) "默认" else "Default"} ${param.formatValue(param.defaultInt)}",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        param.formatValue(param.maxInt),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        },
    )
}

@Composable
internal fun IconStylePreferenceIcon(icon: ImageVector) {
    Icon(icon, contentDescription = null, modifier = Modifier.padding(end = 6.dp),
        tint = MiuixTheme.colorScheme.onBackground)
}

@Composable
private fun SystemAccentCardContent(
    selected: SystemAccent,
    style: MonetStyle,
    status: AccentSyncService.Status,
    language: UiLanguage,
    enabled: Boolean,
    onSelect: (SystemAccent) -> Unit,
    onSyncApps: () -> Unit,
) {
    val title = when (language) {
        UiLanguage.CHINESE -> "系统强调色"
        UiLanguage.JAPANESE -> "システムアクセントカラー"
        UiLanguage.ENGLISH -> "System accent color"
    }
    val selectedName = when (language) {
        UiLanguage.CHINESE -> selected.labelZh
        UiLanguage.JAPANESE -> selected.labelJa
        UiLanguage.ENGLISH -> selected.labelEn
    }
    val syncStatus = when (status) {
        AccentSyncService.Status.SYNCED -> when (language) {
            UiLanguage.CHINESE -> "应用强调色已同步"
            UiLanguage.JAPANESE -> "アプリに同期済み"
            UiLanguage.ENGLISH -> "App accent synced"
        }
        AccentSyncService.Status.PENDING -> when (language) {
            UiLanguage.CHINESE -> "应用强调色待手动同步"
            UiLanguage.JAPANESE -> "アプリへの同期を待機中"
            UiLanguage.ENGLISH -> "App accent waiting to sync"
        }
        AccentSyncService.Status.SYNCING -> when (language) {
            UiLanguage.CHINESE -> "正在后台同步应用强调色…"
            UiLanguage.JAPANESE -> "バックグラウンドで同期中…"
            UiLanguage.ENGLISH -> "Syncing app accent in the background…"
        }
        AccentSyncService.Status.FAILED -> when (language) {
            UiLanguage.CHINESE -> "应用强调色同步失败，可重试"
            UiLanguage.JAPANESE -> "同期できませんでした。再試行できます"
            UiLanguage.ENGLISH -> "App accent sync failed. Try again."
        }
    }
    val cardBg = MiuixTheme.colorScheme.surfaceContainer

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = selectedName,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("system-accent-picker"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (accent in SystemAccent.entries) {
                val isSelected = accent == selected
                val swatch = Color(accent.swatchArgb)
                val label = when (language) {
                    UiLanguage.CHINESE -> accent.labelZh
                    UiLanguage.JAPANESE -> accent.labelJa
                    UiLanguage.ENGLISH -> accent.labelEn
                }
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .then(
                            if (isSelected) Modifier.border(2.2.dp, swatch, CircleShape)
                            else Modifier,
                        )
                        .clickable(
                            enabled = enabled,
                            role = Role.RadioButton,
                            onClickLabel = label,
                        ) { onSelect(accent) }
                        .testTag("system-accent-${accent.name.lowercase()}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (isSelected) 24.dp else 26.dp)
                            .clip(CircleShape)
                            .background(swatch)
                            .then(
                                if (isSelected) Modifier.border(1.5.dp, cardBg, CircleShape)
                                else Modifier,
                            ),
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        OverlayDropdownPreference(
            title = when (language) {
                UiLanguage.CHINESE -> "Monet 配色样式"
                UiLanguage.JAPANESE -> "Monet の配色スタイル"
                UiLanguage.ENGLISH -> "Monet style"
            },
            items = MonetStyle.entries.map { it.label },
            selectedIndex = style.ordinal,
            enabled = enabled && status != AccentSyncService.Status.SYNCING,
            modifier = Modifier.testTag("system-accent-monet-style"),
            onSelectedIndexChange = { AccentSyncService.select(selected, MonetStyle.entries[it]) },
        )
        Text(
            text = syncStatus,
            modifier = Modifier.testTag("system-accent-sync-status"),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(Modifier.height(8.dp))
        TextButton(
            text = when (language) {
                UiLanguage.CHINESE -> "同步到应用"
                UiLanguage.JAPANESE -> "アプリに同期"
                UiLanguage.ENGLISH -> "Sync to apps"
            },
            onClick = onSyncApps,
            enabled = enabled && status != AccentSyncService.Status.SYNCING,
            modifier = Modifier.fillMaxWidth().testTag("system-accent-sync-apps"),
        )

    }
}

@Composable
internal fun IconUpdateProgress(language: UiLanguage) {
    val progress by UserThemeOperation.progress.collectAsState()
    val current = progress ?: return
    fun text(zh: String, ja: String, en: String) = when (language) {
        UiLanguage.CHINESE -> zh
        UiLanguage.JAPANESE -> ja
        UiLanguage.ENGLISH -> en
    }
    val message = when (current.label) {
        "queued" -> text("等待同步", "同期を待機中", "Waiting to sync")
        "catalog" -> text("检查已安装应用", "インストール済みアプリを確認中", "Checking installed apps")
        "rendering" -> text("图标集", "アイコンセット", "Icon set") +
            " ${current.set}/${current.sets} · ${current.done}/${current.total}"
        "installing" -> text("正在安装图标", "アイコンを適用中", "Installing icons")
        "complete" -> text("图标更新完成", "アイコンの更新完了", "Icon update complete")
        else -> text("图标更新失败", "アイコンの更新に失敗", "Icon update failed")
    }
    Text(message, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("icon-update-progress"),
        style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

package studio.cluvex.aether.ui.settings

import android.widget.Toast
import kotlinx.coroutines.launch
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Article
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import studio.cluvex.aether.R
import studio.cluvex.aether.core.AppLog
import studio.cluvex.aether.core.GuardianPrefs
import studio.cluvex.aether.core.OemBackground
import studio.cluvex.aether.core.AccessToken
import studio.cluvex.aether.core.ShareBridge
import studio.cluvex.aether.core.SmartPlusPlan
import studio.cluvex.aether.data.AppLanguage
import studio.cluvex.aether.data.LanguagePrefs
import studio.cluvex.aether.model.ConnectionProfile
import studio.cluvex.aether.model.ConnectionState
import studio.cluvex.aether.model.CoreLogLevel
import studio.cluvex.aether.model.EndpointMode
import studio.cluvex.aether.model.GoolMode
import studio.cluvex.aether.model.ExternalKind
import studio.cluvex.aether.model.IpVersion
import studio.cluvex.aether.model.Nat64Mode
import studio.cluvex.aether.model.Noize
import studio.cluvex.aether.model.Opener
import studio.cluvex.aether.model.FragmentPreset
import studio.cluvex.aether.model.Protocol
import studio.cluvex.aether.model.ScanMode
import studio.cluvex.aether.model.SplitMode
import studio.cluvex.aether.model.TeamAuth
import studio.cluvex.aether.model.TorBridges
import studio.cluvex.aether.model.TorMode
import studio.cluvex.aether.model.TransportBackend
import studio.cluvex.aether.transport.AetherExitCountries
import studio.cluvex.aether.transport.ExitRegions
import studio.cluvex.aether.transport.TorCountries
import studio.cluvex.aether.ui.AboutPanel
import studio.cluvex.aether.ui.SharePanel
import studio.cluvex.aether.ui.components.AppPickerDialog
import studio.cluvex.aether.ui.components.DiagnosticsLogPage
import studio.cluvex.aether.ui.components.DiagnosticsPanel
import studio.cluvex.aether.ui.components.LtrOutlinedTextField
import studio.cluvex.aether.ui.components.SegmentedSelector
import studio.cluvex.aether.ui.components.SecureSurface
import studio.cluvex.aether.ui.theme.AetherAmber
import studio.cluvex.aether.ui.theme.AetherBlue
import studio.cluvex.aether.ui.theme.AetherGlowCyan
import studio.cluvex.aether.ui.theme.AetherMint
import studio.cluvex.aether.ui.theme.AetherViolet
import studio.cluvex.aether.ui.theme.OnDarkMuted

/**
 * Every screen the settings area can show.
 *
 * A flat enum plus an explicit stack, instead of a navigation library: the graph
 * is one level deep, so a dependency and the recomposition its host graph brings
 * would buy nothing. The stack lives in [SettingsHost] and the system back
 * gesture pops it.
 */
enum class SettingsRoute {
    HOME,

    CONNECTION,
    TRANSPORT,
    DNS_ROUTING,
    UPSTREAM,
    ZERO_TRUST,
    APPS,
    SECURITY,
    ENGINE,
    APPEARANCE,

    DIAGNOSTICS,
    GUARDIAN,
    TVA_AI,

    /**
     * The Gemini API key, model ID, and connection test - split out of
     * [TVA_AI] so that page can be chat only. Reachable both from its own
     * row on [HOME] and from a gear icon on [TVA_AI] itself.
     */
    TVA_AI_SETTINGS,

    /** 1.3.2: the diagnostics log, on its own page so it isn't buried under the
     *  checks and buttons on [DIAGNOSTICS] - that made the copy button hard to
     *  find on a long check list. Opened from [DIAGNOSTICS]; never a start
     *  destination on its own. */
    LOGS,

    SHARE,
    ABOUT,

    /** Check GitHub Releases for a newer build and install it in-app. */
    UPDATE,

    /** 1.5.0: the user's own V2Ray/Xray and NapsternetV configs, and their chain. */
    CUSTOM_CONFIGS,

    /** Export the tunnel settings to a file / import them from one. */
    BACKUP,

    /**
     * Step-by-step app-flow events ([studio.cluvex.aether.core.AppLog]) -
     * deliberately separate from [LOGS], which is the tunnel/connection log.
     * This one is app-wide (any screen can log to it, not only backup
     * import/export) and is a normal top-level row on [HOME] next to
     * Diagnostics, same as every other destination here.
     */
    APP_LOG,
}

/**
 * The settings area.
 *
 * Only ONE page is composed at a time, and a page is a list of independently lazy
 * sections, so opening settings costs the rows on screen rather than the fifty
 * controls the old single-card panel built in one frame. See SettingsUi.kt.
 */
@Composable
fun SettingsHost(
    start: SettingsRoute,
    state: ConnectionState,
    profile: ConnectionProfile,
    onProfileChange: (ConnectionProfile) -> Unit,
    onClose: () -> Unit,
    /**
     * True when [start] came from the app's navigation drawer (TVA AI,
     * Diagnostics, Share, About) instead of from Settings itself.
     *
     * Those pages are top-level app screens, but they are pushed onto THIS
     * host's stack - which used to always begin at [SettingsRoute.HOME]. That
     * made "back" out of the AI chat, the diagnostics page or the share page
     * land in Settings, as if they had been opened from there. Rooting the
     * stack at the page itself (`fromMenu = true`) means the first back closes
     * the page and returns to the home screen, which is where it was opened
     * from. Pages opened from a settings row still stack on top of that row.
     */
    fromMenu: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val stack = remember(start, fromMenu) {
        mutableStateListOf<SettingsRoute>().also {
            if (fromMenu) {
                it.add(start)
            } else {
                it.add(SettingsRoute.HOME)
                if (start != SettingsRoute.HOME) it.add(start)
            }
        }
    }
    val route = stack.last()

    // Single choke point for every settings navigation: every route in
    // SettingsRoute is reached only through this `open`, so one log call
    // here covers all of Settings instead of one at each of the ~18 rows
    // on the home page.
    val open: (SettingsRoute) -> Unit = { next ->
        AppLog.event("settings-nav", "opened ${next.name}")
        stack.add(next)
    }
    val back: () -> Unit = {
        if (stack.size > 1) {
            AppLog.event("settings-nav", "back from ${stack.last().name}")
            stack.removeAt(stack.lastIndex)
        } else {
            onClose()
        }
    }

    BackHandler(enabled = true) { back() }

    // Engine settings can only change while the tunnel is down: they are
    // command-line flags handed to a process that is already running.
    val editable = state is ConnectionState.Idle || state is ConnectionState.Error

    // "ask AI" affordance on every row of every actual tunnel-settings page
    // (1.5.7): BaseRow reads LocalAskAi and, whenever it is non-null, draws
    // the small sparkle button itself - so every SettingsSwitchRow,
    // SettingsChoiceRow, SettingsActionRow etc. on CONNECTION through ENGINE
    // below gets it for free, with no change needed at any individual row's
    // call site. Tapping it hands the row's own title to Gemini as a ready
    // question and jumps straight to the chat - see TvaAiChatSession in
    // TvaAiPage.kt, now internal so this file can prefill it. Scoped to only
    // the pages that are genuine tunnel settings: Home, Appearance, About,
    // Share, and the TVA AI pages themselves never provide it, so the icon
    // never appears somewhere it would not make sense.
    val context = LocalContext.current
    // Same "tva_ai_settings" prefs file TvaAiSettingsPage itself reads/writes -
    // see the "show_ask_ai_rows" switch there. Read directly (no `remember`
    // around the boolean itself, only around the SharedPreferences instance):
    // this whole function body re-runs on every navigation change, so turning
    // the switch off and then opening any settings page immediately reflects
    // it with nothing extra to wire up here.
    val aiPrefs = remember(context) { context.getSharedPreferences("tva_ai_settings", Context.MODE_PRIVATE) }
    val askAi: ((String) -> Unit)? = if (aiPrefs.getBoolean("show_ask_ai_rows", true)) {
        { settingTitle ->
            TvaAiChatSession.messageInput = context.getString(R.string.settings_ask_ai_prompt, settingTitle)
            open(SettingsRoute.TVA_AI)
        }
    } else {
        null
    }

    when (route) {
        SettingsRoute.HOME -> SettingsHomePage(profile, editable, open, onProfileChange, onClose, modifier)
        SettingsRoute.CONNECTION -> CompositionLocalProvider(LocalAskAi provides askAi) {
            ConnectionPage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.TRANSPORT -> CompositionLocalProvider(LocalAskAi provides askAi) {
            TransportPage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.DNS_ROUTING -> CompositionLocalProvider(LocalAskAi provides askAi) {
            DnsRoutingPage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.UPSTREAM -> CompositionLocalProvider(LocalAskAi provides askAi) {
            UpstreamPage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.ZERO_TRUST -> CompositionLocalProvider(LocalAskAi provides askAi) {
            ZeroTrustPage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.APPS -> CompositionLocalProvider(LocalAskAi provides askAi) {
            AppsPage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.SECURITY -> CompositionLocalProvider(LocalAskAi provides askAi) {
            SecurityPage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.ENGINE -> CompositionLocalProvider(LocalAskAi provides askAi) {
            EnginePage(profile, editable, onProfileChange, back, modifier)
        }
        SettingsRoute.APPEARANCE -> AppearancePage(back, modifier)
        SettingsRoute.CUSTOM_CONFIGS -> CustomConfigsPage(editable, back, modifier)
        SettingsRoute.BACKUP -> BackupPage(profile, editable, onProfileChange, back, modifier)
        SettingsRoute.APP_LOG -> AppLogPage(back, modifier)
        SettingsRoute.DIAGNOSTICS -> PanelPage(stringResource(R.string.diag_title), back, modifier) {
            DiagnosticsPanel(startExpanded = true, onOpenLogs = { open(SettingsRoute.LOGS) })
        }
        SettingsRoute.GUARDIAN -> GuardianPage(back, modifier)
        SettingsRoute.TVA_AI -> TvaAiPage(state, profile, onProfileChange, back, onOpenSettings = { open(SettingsRoute.TVA_AI_SETTINGS) }, modifier = modifier)
        SettingsRoute.TVA_AI_SETTINGS -> TvaAiSettingsPage(state, back, modifier)
        SettingsRoute.LOGS -> DiagnosticsLogPage(onBack = back, modifier = modifier)
        SettingsRoute.SHARE -> PanelPage(stringResource(R.string.share_title), back, modifier) {
            SharePanel(
                state = state,
                profile = profile,
                onProfileChange = onProfileChange,
                startExpanded = true,
            )
        }
        SettingsRoute.ABOUT -> PanelPage(stringResource(R.string.about_title), back, modifier) {
            AboutPanel(startExpanded = true)
        }
        SettingsRoute.UPDATE -> UpdatePage(back, modifier)
    }
}

@Composable
private fun GuardianPage(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var monitoring by remember { mutableStateOf(GuardianPrefs.isMonitoringEnabled(context)) }
    var recovery by remember { mutableStateOf(GuardianPrefs.isQualityRecoveryEnabled(context)) }

    SettingsScaffold(
        title = stringResource(R.string.guardian_title),
        onBack = onBack,
        modifier = modifier,
        icon = Icons.Rounded.HealthAndSafety,
        accent = AetherMint,
        subtitle = stringResource(R.string.guardian_intro),
    ) {
        settingsSection {
            GroupCaption(stringResource(R.string.guardian_group))
            SettingsGroup {
                SettingsSwitchRow(
                    title = stringResource(R.string.guardian_monitor_title),
                    summary = stringResource(R.string.guardian_monitor_desc),
                    checked = monitoring,
                    icon = Icons.Rounded.Speed,
                    iconTint = AetherMint,
                    onCheckedChange = { enabled ->
                        monitoring = enabled
                        GuardianPrefs.setMonitoringEnabled(context, enabled)
                    },
                )
                RowDivider()
                SettingsSwitchRow(
                    title = stringResource(R.string.guardian_recovery_title),
                    summary = stringResource(R.string.guardian_recovery_desc),
                    checked = recovery,
                    enabled = monitoring,
                    icon = Icons.Rounded.RestartAlt,
                    iconTint = AetherBlue,
                    onCheckedChange = { enabled ->
                        recovery = enabled
                        GuardianPrefs.setQualityRecoveryEnabled(context, enabled)
                    },
                )
            }
        }
        settingsSection {
            GroupCaption(stringResource(R.string.guardian_safety_group))
            SettingsGroup {
                Text(
                    text = stringResource(R.string.guardian_safety_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = OnDarkMuted,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
            }
        }
    }
}

// ---------------------------------------------------------------- home

@Composable
private fun SettingsHomePage(
    profile: ConnectionProfile,
    editable: Boolean,
    onOpen: (SettingsRoute) -> Unit,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmReset by remember { mutableStateOf(false) }
    val context = LocalContext.current

    SettingsScaffold(stringResource(R.string.settings_title), onBack, modifier, accent = AetherBlue) {
        // The summary card: the tunnel's live configuration at a glance.
        settingsSection {
            SettingsHero(
                title = stringResource(R.string.settings_hero_title),
                icon = Icons.Rounded.Shield,
                chips = listOfNotNull(
                    backendShortLabel(profile.backend),
                    noizeLabel(profile.noize),
                    // The "ready to edit" chip is gone; only the locked state is worth a chip.
                    if (editable) null else stringResource(R.string.settings_status_locked),
                ),
                accent = if (editable) AetherBlue else AetherAmber,
            )
        }

        if (!editable) {
            settingsSection {
                SettingsGroup {
                    SettingsNoticeRow(
                        text = stringResource(R.string.settings_locked_hint),
                        icon = Icons.Rounded.Info,
                    )
                }
            }
        }

        // The decisions that change what the tunnel actually IS come first, each
        // with its current value on the row, so the whole configuration can be
        // read without opening anything.
        settingsSection {
            GroupCaption(stringResource(R.string.cat_group_tunnel))
            SettingsGroup {
                SettingsNavRow(
                    title = stringResource(R.string.cat_connection),
                    summary = stringResource(R.string.cat_connection_desc),
                    icon = Icons.Rounded.Layers,
                    value = backendShortLabel(profile.backend),
                    iconTint = AetherBlue,
                    onClick = { onOpen(SettingsRoute.CONNECTION) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.cc_title),
                    summary = stringResource(R.string.cc_nav_desc),
                    icon = Icons.Rounded.Route,
                    value = customConfigsValue(),
                    iconTint = AetherViolet,
                    onClick = { onOpen(SettingsRoute.CUSTOM_CONFIGS) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.section_transport),
                    summary = stringResource(R.string.cat_transport_desc),
                    icon = Icons.Rounded.Bolt,
                    value = noizeLabel(profile.noize),
                    iconTint = AetherAmber,
                    onClick = { onOpen(SettingsRoute.TRANSPORT) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.cat_dns_routing),
                    summary = stringResource(R.string.cat_dns_routing_desc),
                    icon = Icons.Rounded.Dns,
                    iconTint = AetherGlowCyan,
                    onClick = { onOpen(SettingsRoute.DNS_ROUTING) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.section_upstream),
                    summary = stringResource(R.string.cat_upstream_desc),
                    icon = Icons.Rounded.Link,
                    iconTint = AetherMint,
                    onClick = { onOpen(SettingsRoute.UPSTREAM) },
                )
            }
        }

        settingsSection {
            GroupCaption(stringResource(R.string.cat_group_device))
            SettingsGroup {
                SettingsNavRow(
                    title = stringResource(R.string.cat_apps),
                    summary = stringResource(R.string.cat_apps_desc),
                    icon = Icons.Rounded.Apps,
                    iconTint = AetherBlue,
                    onClick = { onOpen(SettingsRoute.APPS) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.section_security),
                    summary = stringResource(R.string.cat_security_desc),
                    icon = Icons.Rounded.Lock,
                    iconTint = AetherMint,
                    onClick = { onOpen(SettingsRoute.SECURITY) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.share_title),
                    summary = stringResource(R.string.share_subtitle),
                    icon = Icons.Rounded.Wifi,
                    iconTint = AetherGlowCyan,
                    onClick = { onOpen(SettingsRoute.SHARE) },
                )
            }
        }

        settingsSection {
            GroupCaption(stringResource(R.string.cat_group_app))
            SettingsGroup {
                // The TVA AI chat itself is no longer listed here: it is its
                // own top-level destination, reachable from the nav drawer
                // (see HomeScreen.kt), not nested under Settings. Only the
                // Gemini key/model/connection-test page stays in Settings,
                // since that is ordinary app configuration like the rows
                // around it.
                SettingsNavRow(
                    title = stringResource(R.string.tva_ai_settings_title),
                    summary = stringResource(R.string.tva_ai_settings_nav_desc),
                    icon = Icons.Rounded.VpnKey,
                    iconTint = AetherViolet,
                    onClick = { onOpen(SettingsRoute.TVA_AI_SETTINGS) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.language_title),
                    summary = stringResource(R.string.cat_appearance_desc),
                    icon = Icons.Rounded.Language,
                    value = languageLabel(LanguagePrefs.read(context)),
                    iconTint = AetherBlue,
                    onClick = { onOpen(SettingsRoute.APPEARANCE) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.backup_title),
                    summary = stringResource(R.string.backup_nav_desc),
                    icon = Icons.Rounded.Save,
                    iconTint = AetherMint,
                    onClick = { onOpen(SettingsRoute.BACKUP) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.diag_title),
                    summary = stringResource(R.string.diag_subtitle),
                    icon = Icons.Rounded.BugReport,
                    iconTint = AetherAmber,
                    onClick = { onOpen(SettingsRoute.DIAGNOSTICS) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.guardian_title),
                    summary = stringResource(R.string.guardian_nav_desc),
                    icon = Icons.Rounded.HealthAndSafety,
                    iconTint = AetherMint,
                    onClick = { onOpen(SettingsRoute.GUARDIAN) },
                )
                RowDivider()
                // Event log (AppLog): every UI flow in the app logs here, not
                // just backup import/export - this used to be reachable only
                // from inside the Backup page, which made it look like an
                // import/export-only tool. A top-level row, next to
                // Diagnostics, is where a general app event log belongs.
                SettingsNavRow(
                    title = stringResource(R.string.applog_nav_title),
                    summary = stringResource(R.string.applog_nav_desc),
                    icon = Icons.Rounded.Article,
                    iconTint = AetherGlowCyan,
                    onClick = { onOpen(SettingsRoute.APP_LOG) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.section_engine_tuning),
                    summary = stringResource(R.string.cat_engine_desc),
                    icon = Icons.Rounded.Tune,
                    iconTint = AetherViolet,
                    onClick = { onOpen(SettingsRoute.ENGINE) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.section_zerotrust),
                    summary = stringResource(R.string.cat_zerotrust_desc),
                    icon = Icons.Rounded.VpnKey,
                    iconTint = AetherGlowCyan,
                    onClick = { onOpen(SettingsRoute.ZERO_TRUST) },
                )
                // ISSUE #5 (1.3.1): "when I turn the screen off and on again the
                // connection drops - the VPN still says connected but nothing
                // loads." On most vendor Android builds that is Doze / app standby
                // suspending the process the tunnel lives in, and the only cure is
                // an exemption the USER has to grant; an app cannot grant it to
                // itself.
                //
                // The row only appears while the exemption is missing, so it
                // disappears once it is dealt with rather than becoming permanent
                // furniture. It opens the system's own battery-optimisation list:
                // ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS needs NO permission,
                // unlike ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, which needs
                // REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in the manifest. Keeping the
                // permission count at five was worth one extra tap.
                val power = context.getSystemService(PowerManager::class.java)
                fun readExempt(): Boolean =
                    runCatching { power?.isIgnoringBatteryOptimizations(context.packageName) }
                        .getOrNull() ?: true
                var exempt by remember(power) { mutableStateOf(readExempt()) }
                // r8: read once and remembered, the row outlived the grant: the
                // user taps it, allows Aether in the system list, comes back - and
                // this page, which never left the composition, still shows it.
                // Re-read on every resume, which is exactly the moment the user
                // returns from that system screen.
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner, power) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) exempt = readExempt()
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                if (!exempt) {
                    RowDivider()
                    SettingsNavRow(
                        title = stringResource(R.string.battery_title),
                        summary = stringResource(R.string.battery_desc),
                        icon = Icons.Rounded.BatteryAlert,
                        iconTint = AetherAmber,
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                                )
                            }
                        },
                    )
                }
                // XIAOMI/HYPEROS (MIUI): the battery exemption above is necessary
                // but not enough there. MIUI adds its own per-app "Autostart"
                // switch, and while it is off MIUI refuses to let tvaVPN restart
                // itself - which is exactly why the tunnel dies when the app is
                // swiped away from recents on Xiaomi and not on other phones. Only
                // a user can flip it, so the app's job is to take them straight to
                // that switch instead of hoping they find it. Shown only on those
                // devices.
                //
                // Same lesson as the battery row above, and one more: asking MIUI
                // whether the switch is on does not work (see
                // OemBackground.needsAutostartStep - the hidden API answers "off"
                // long after the user turned it on, so the row never went away).
                // The row is therefore a one-time step: it is shown until it has
                // been opened from here, and this page re-reads that on resume
                // because it never leaves the composition while the user is away in
                // the Security app.
                var autostartNeeded by remember {
                    mutableStateOf(OemBackground.needsAutostartStep(context))
                }
                DisposableEffect(lifecycleOwner, context) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            autostartNeeded = OemBackground.needsAutostartStep(context)
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                if (autostartNeeded) {
                    RowDivider()
                    SettingsNavRow(
                        title = stringResource(R.string.oem_autostart_title),
                        summary = stringResource(R.string.oem_autostart_desc),
                        icon = Icons.Rounded.Shield,
                        iconTint = AetherAmber,
                        onClick = {
                            AppLog.event("settings", "opening Xiaomi/MIUI autostart settings")
                            // Remembered BEFORE the jump: the row must be gone when
                            // the user comes back, whatever MIUI answers afterwards.
                            OemBackground.markAutostartOpened(context)
                            autostartNeeded = false
                            OemBackground.openAutostartSettings(context)
                        },
                    )
                }
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.update_title),
                    summary = stringResource(R.string.update_nav_desc),
                    icon = Icons.Rounded.SystemUpdate,
                    iconTint = AetherMint,
                    onClick = { onOpen(SettingsRoute.UPDATE) },
                )
                RowDivider()
                SettingsNavRow(
                    title = stringResource(R.string.about_title),
                    summary = stringResource(R.string.about_subtitle),
                    icon = Icons.Rounded.Info,
                    iconTint = OnDarkMuted,
                    onClick = { onOpen(SettingsRoute.ABOUT) },
                )
            }
        }

        settingsSection {
            SettingsGroup {
                SettingsActionRow(
                    title = stringResource(R.string.reset_settings),
                    summary = stringResource(R.string.reset_confirm_body),
                    icon = Icons.Rounded.RestartAlt,
                    enabled = editable,
                    destructive = true,
                    onClick = { confirmReset = true },
                )
            }
        }
    }

    if (confirmReset) {
        // A confirmation, which the old inline button did not have: one tap wiped
        // every setting, including hand-typed endpoint ranges and enrolment
        // details, with no way back.
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.reset_confirm_title)) },
            text = { Text(stringResource(R.string.reset_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    onProfileChange(ConnectionProfile())
                    Toast.makeText(context, R.string.reset_done, Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.reset_confirm_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        )
    }
}

// ---------------------------------------------------------------- connection

@Composable
private fun ConnectionPage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) = SettingsScaffold(
    stringResource(R.string.cat_connection), onBack, modifier,
    icon = Icons.Rounded.Layers, accent = AetherBlue, subtitle = stringResource(R.string.cat_connection_desc),
) {
    settingsSection {
        GroupCaption(stringResource(R.string.backend_label))
        SettingsGroup {
            SettingsChoiceRow(
                title = stringResource(R.string.backend_label),
                icon = Icons.Rounded.Layers,
                options = TransportBackend.entries,
                selected = profile.backend,
                label = { backendShortLabel(it) },
                onSelect = { onProfileChange(profile.copy(backend = it)) },
                enabled = editable,
            )
            // The Warp NAT64 country (NL/GB/FI/US) only applies when the
            // effective protocol can be GOOL; MASQUE/WireGuard/HTTP-2 ignore
            // `--nat64`, so the row is hidden there. Psiphon exit country is
            // independent of protocol, so it stays visible for Psiphon modes.
            val finalExitIsPsiphon = profile.backend.externalKind == ExternalKind.PSIPHON
            val finalExitIsWarp = profile.backend == TransportBackend.AETHER
            val warpCountryApplies = finalExitIsWarp &&
                (profile.protocol == Protocol.GOOL || profile.protocol == Protocol.AUTO)
            val showCountryRow = finalExitIsPsiphon || warpCountryApplies
            val aetherExit = finalExitIsWarp && warpCountryApplies
            // Only backends that actually have a selectable exit country show the
            // row. Modes whose exit is fixed (Tor, Lantern) or whose protocol
            // cannot use a country hide it entirely.
            if (showCountryRow) {
                RowDivider()
                // Plain tvaVPN mode can pin its exit after all: core 2.5.0 leaves
                // Cloudflare through a public NAT64 in NL, GB, FI or US (`--nat64`),
                // and Cloudflare then puts the exit in that country. Only those four
                // exist, so the row offers those four and nothing else.
                SettingsChoiceRow(
                    title = stringResource(R.string.exit_country_label),
                icon = Icons.Rounded.Public,
                options = if (aetherExit) AetherExitCountries.values else ExitRegions.values,
                selected = if (aetherExit) {
                    profile.aetherExitCountry
                } else {
                    profile.exitRegion.takeIf { it in ExitRegions.values } ?: ""
                },
                label = { AetherExitCountries.label(it) },
                onSelect = {
                    onProfileChange(
                        if (aetherExit) profile.withAetherExitCountry(it)
                        else profile.copy(exitRegion = it),
                    )
                },
                enabled = editable && (aetherExit || profile.backend.usesExternal),
                summary = when {
                    aetherExit -> stringResource(R.string.exit_help_aether_choice)
                    // Tor picks its own exit country, per circuit, and there is no
                    // setting anywhere that changes that. Saying so is better than
                    // a greyed-out row with a sentence about Aether next to it.
                    profile.backend.needsTorFront -> stringResource(R.string.exit_help_tor)
                    profile.backend.externalKind == ExternalKind.PSIPHON ->
                        stringResource(R.string.exit_help_psiphon)
                    else -> stringResource(R.string.exit_help_aether)
                },
            )
            }
        }
        GroupFooter(backendHelp(profile.backend))
    }

    // ---- Tor (engine core 2.0.0) -------------------------------------------
    //
    // Shown only when the chosen mode actually contains Tor. A settings group that
    // does nothing is worse than a missing one: it invites the user to change
    // something and then silently ignores it.
    if (profile.backend.usesTor) {
        settingsSection {
            GroupCaption(stringResource(R.string.section_tor))
            SettingsGroup {
                SettingsChoiceRow(
                    title = stringResource(R.string.tor_bridges_title),
                    icon = Icons.Rounded.Dns,
                    options = TorBridges.entries,
                    selected = profile.torBridges,
                    label = { torBridgesLabel(it) },
                    onSelect = { onProfileChange(profile.copy(torBridges = it)) },
                    // In `Aether -> Tor` the guards are dialled through the tunnel,
                    // so the local network never sees Tor and a bridge has nothing
                    // to hide from. The row is disabled rather than hidden, because
                    // the reason is worth reading.
                    enabled = editable && profile.backend.torMode != TorMode.CHAIN,
                    summary = if (profile.backend.torMode != TorMode.CHAIN) {
                        stringResource(R.string.tor_bridges_desc)
                    } else {
                        stringResource(R.string.tor_bridges_not_needed)
                    },
                )
                if (profile.backend.torMode != TorMode.CHAIN) {
                    RowDivider(inset = false)
                    SettingsChoiceRow(
                        title = stringResource(R.string.tor_country_title),
                        icon = Icons.Rounded.Public,
                        // Blank means "let the engine detect it"; the rest are the
                        // countries where a bridge is most often the only way in.
                        options = TorCountries.values,
                        selected = profile.torCountry.trim().lowercase()
                            .takeIf { TorCountries.isOffered(it) } ?: "",
                        label = { torCountryLabel(it) },
                        onSelect = { onProfileChange(profile.copy(torCountry = it)) },
                        summary = stringResource(R.string.tor_country_desc),
                        enabled = editable,
                    )
                    RowDivider(inset = false)
                    SettingsChoiceRow(
                        title = stringResource(R.string.tor_direct_secs_title),
                        icon = Icons.Rounded.Timer,
                        // Presets, not a free number: the useful range is narrow and a
                        // typed value here is a way to make Tor look broken.
                        options = TOR_DIRECT_PRESETS,
                        selected = profile.torDirectSecs
                            .takeIf { it in TOR_DIRECT_PRESETS } ?: 0,
                        label = { torDirectLabel(it) },
                        onSelect = { onProfileChange(profile.copy(torDirectSecs = it)) },
                        summary = stringResource(R.string.tor_direct_secs_desc),
                        enabled = editable,
                    )
                    RowDivider(inset = false)
                    // A text BLOCK, not a row: bridge lines are long, LTR and
                    // multi-line, which is exactly what SettingsBlock hosts (the
                    // same shape the routing rules use).
                    SettingsBlock(
                        helper = stringResource(R.string.tor_bridge_lines_desc),
                    ) {
                        LtrOutlinedTextField(
                            value = profile.torBridgeLines,
                            onValueChange = { onProfileChange(profile.copy(torBridgeLines = it)) },
                            enabled = editable,
                            singleLine = false,
                            label = { Text(stringResource(R.string.tor_bridge_lines_title)) },
                            placeholder = { Text(stringResource(R.string.tor_bridge_lines_hint)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                RowDivider(inset = false)
                // Applies in every Tor mode, chained included: the proof runs after
                // the bootstrap, and the default target can be blocked either way.
                SettingsBlock(
                    helper = stringResource(R.string.tor_check_desc),
                ) {
                    LtrOutlinedTextField(
                        value = profile.torCheck,
                        onValueChange = { onProfileChange(profile.copy(torCheck = it)) },
                        enabled = editable,
                        singleLine = true,
                        isError = profile.torCheck.isNotBlank() &&
                            profile.sanitizedTorCheck() == null,
                        label = { Text(stringResource(R.string.tor_check_title)) },
                        placeholder = { Text(stringResource(R.string.tor_check_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            GroupFooter(stringResource(R.string.tor_group_footer))
        }
    }

    settingsSection {
        GroupCaption(stringResource(R.string.section_core))
        SettingsGroup {
            SettingsBlock(title = stringResource(R.string.protocol)) {
                SegmentedSelector(
                    options = Protocol.entries,
                    selected = profile.protocol,
                    onSelect = { onProfileChange(profile.copy(protocol = it)) },
                    label = { protocolLabel(it) },
                    // The reverse chain runs MASQUE/HTTP-2 or nothing: the engine
                    // refuses --wg and --gool through Tor. Disabled with the reason
                    // written out, rather than accepting a choice that gets silently
                    // overridden in Profile.effectiveProtocol.
                    enabled = editable && profile.backend.usesAetherEngine &&
                        profile.backend.torMode != TorMode.REVERSE,
                )
                if (profile.backend.torMode == TorMode.REVERSE) {
                    SettingsNoticeRow(
                        text = stringResource(R.string.protocol_forced_reverse),
                        icon = Icons.Rounded.Info,
                    )
                }
                // Smart says which of its two implementations this profile gets:
                // the race needs the plain Aether backend and automatic endpoint
                // selection, and a user who picked Smart on a chained backend should
                // not have to read the diagnostics log to learn that.
                if (profile.protocol == Protocol.AUTO) {
                    SettingsNoticeRow(
                        text = stringResource(
                            if (SmartPlusPlan.eligible(profile)) {
                                R.string.protocol_auto_race
                            } else {
                                R.string.protocol_auto_ladder
                            },
                        ),
                        icon = Icons.Rounded.Info,
                    )
                }
            }
            // Core 2.3.0: `--gool` became WireGuard inside MASQUE and the older
            // WireGuard-inside-WireGuard moved to `--gool-classic`. Shown for WARP×2,
            // and for Smart too because Smart can resolve to gool. Hidden in the
            // reverse chain, where the engine refuses gool altogether.
            if ((profile.protocol == Protocol.GOOL || profile.protocol == Protocol.AUTO) &&
                profile.backend.torMode != TorMode.REVERSE
            ) {
                RowDivider(inset = false)
                SettingsBlock(
                    title = stringResource(R.string.gool_mode_title),
                    helper = stringResource(
                        when (profile.goolMode) {
                            GoolMode.MODERN -> R.string.gool_mode_modern_desc
                            GoolMode.CLASSIC -> R.string.gool_mode_classic_desc
                        },
                    ),
                ) {
                    SegmentedSelector(
                        options = GoolMode.entries,
                        selected = profile.goolMode,
                        onSelect = { onProfileChange(profile.copy(goolMode = it)) },
                        label = { goolModeLabel(it) },
                        enabled = editable && profile.backend.usesAetherEngine,
                    )
                }
            }
            RowDivider(inset = false)
            SettingsChoiceRow(
                title = stringResource(R.string.scan_mode),
                icon = Icons.Rounded.Speed,
                options = ScanMode.entries,
                selected = profile.scanMode,
                label = { scanLabel(it) },
                onSelect = { onProfileChange(profile.copy(scanMode = it)) },
                enabled = editable && profile.backend.usesAetherEngine,
            )
            RowDivider(inset = false)
            SettingsBlock(title = stringResource(R.string.ip_version)) {
                SegmentedSelector(
                    options = IpVersion.entries,
                    selected = profile.ipVersion,
                    onSelect = { onProfileChange(profile.copy(ipVersion = it)) },
                    label = { ipLabel(it) },
                    enabled = editable && profile.backend.usesAetherEngine,
                )
            }
        }
    }

    // Where gool finds its NAT64. The exit-country row above writes this too;
    // the free form is here for a country list or a private prefix.
    if (profile.backend.usesAetherEngine) {
        settingsSection {
            GroupCaption(stringResource(R.string.cat_group_nat64))
            SettingsGroup {
                SettingsChoiceRow(
                    title = stringResource(R.string.nat64_mode_title),
                    options = Nat64Mode.entries,
                    selected = profile.nat64Mode,
                    label = { nat64ModeLabel(it) },
                    optionDescription = { nat64ModeDescription(it) },
                    onSelect = { onProfileChange(profile.copy(nat64Mode = it)) },
                    enabled = editable,
                )
                if (profile.nat64Mode == Nat64Mode.COUNTRY || profile.nat64Mode == Nat64Mode.PREFIX) {
                    RowDivider(inset = false)
                    SettingsBlock {
                        LtrOutlinedTextField(
                            value = profile.nat64,
                            onValueChange = { onProfileChange(profile.copy(nat64 = it.trim())) },
                            enabled = editable,
                            singleLine = true,
                            isError = profile.nat64.isNotBlank() && profile.sanitizedNat64() == null,
                            label = { Text(stringResource(R.string.nat64_label)) },
                            placeholder = {
                                Text(
                                    stringResource(
                                        if (profile.nat64Mode == Nat64Mode.COUNTRY) R.string.nat64_hint_country
                                        else R.string.nat64_hint_prefix,
                                    ),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            GroupFooter(stringResource(R.string.nat64_group_footer))
        }

        // 1.8.0 (#151) / 2.4.0: the MASQUE server names, chatgpt.com first, and
        // the API the WARP handshake talks to. Both belong with the connection
        // itself, not under the core's advanced flags.
        masqueSniSection(profile, editable, onProfileChange)
        tls24ApiSection(profile, editable, onProfileChange)
    }
}

// ---------------------------------------------------------------- transport

@Composable
private fun TransportPage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingsScaffold(
        stringResource(R.string.section_transport), onBack, modifier,
        icon = Icons.Rounded.Bolt, accent = AetherAmber, subtitle = stringResource(R.string.cat_transport_desc),
    ) {
    settingsSection {
        SettingsGroup {
            SettingsChoiceRow(
                title = stringResource(R.string.noize_title),
                icon = Icons.Rounded.Bolt,
                options = Noize.entries,
                selected = profile.noize,
                label = { noizeLabel(it) },
                onSelect = { onProfileChange(profile.copy(noize = it)) },
                enabled = editable && profile.backend.usesAetherEngine,
            )
        }
        GroupFooter(stringResource(R.string.noize_desc))
    }

    settingsSection {
        GroupCaption(stringResource(R.string.endpoint_mode))
        SettingsGroup {
            SettingsBlock {
                SegmentedSelector(
                    options = EndpointMode.entries,
                    selected = profile.endpointMode,
                    onSelect = { onProfileChange(profile.copy(endpointMode = it)) },
                    label = { endpointLabel(it) },
                    enabled = editable && profile.backend.usesAetherEngine,
                )
            }
            if (profile.endpointMode == EndpointMode.MANUAL_PEER) {
                RowDivider(inset = false)
                SettingsBlock {
                    LtrOutlinedTextField(
                        value = profile.manualPeer,
                        onValueChange = { onProfileChange(profile.copy(manualPeer = it)) },
                        enabled = editable,
                        singleLine = true,
                        label = { Text(stringResource(R.string.manual_peer_label)) },
                        placeholder = { Text(stringResource(R.string.manual_peer_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (profile.endpointMode == EndpointMode.MANUAL_RANGE) {
                RowDivider(inset = false)
                SettingsBlock {
                    LtrOutlinedTextField(
                        value = profile.manualRange,
                        onValueChange = { onProfileChange(profile.copy(manualRange = it)) },
                        enabled = editable,
                        singleLine = false,
                        label = { Text(stringResource(R.string.manual_range_label)) },
                        placeholder = { Text(stringResource(R.string.manual_range_hint)) },
                        supportingText = { Text(stringResource(R.string.manual_range_help)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    settingsSection {
        GroupCaption(stringResource(R.string.cat_group_tuning))
        SettingsGroup {
            SettingsChoiceRow(
                title = stringResource(R.string.keepalive_label),
                options = ConnectionProfile.KEEPALIVE_PRESETS,
                selected = profile.keepalive,
                label = { if (it == 0) stringResource(R.string.keepalive_default) else "$it" },
                onSelect = { onProfileChange(profile.copy(keepalive = it)) },
                enabled = editable,
            )
            RowDivider(inset = false)
            SettingsChoiceRow(
                title = stringResource(R.string.mtu_label),
                options = ConnectionProfile.MTU_PRESETS,
                selected = profile.mtu.takeIf { it in ConnectionProfile.MTU_PRESETS } ?: 0,
                label = { "$it" },
                onSelect = { onProfileChange(profile.copy(mtu = it)) },
                enabled = editable,
            )
            RowDivider(inset = false)
            // ISSUE #33 (1.3.1): "let the MTU be chosen freely, not by clicking
            // between options." The presets stay - they are the four or five values
            // that actually matter and most users should not be typing here - but
            // path MTU is a property of a network, and a user hunting for the one
            // value that stops Telegram stalling needs to be able to enter it.
            //
            // The field owns its own text rather than reading profile.mtu back,
            // because a partially typed number ("12" on the way to "1280") is not a
            // valid MTU and must not be pushed into the profile: the SCRAMBLED-INPUT
            // fix in MainActivity solved echo, not semantics. Only a value inside
            // the range the TUN can actually carry is committed.
            var mtuText by remember(profile.mtu) { mutableStateOf(profile.mtu.toString()) }
            val mtuTyped = mtuText.toIntOrNull()
            val mtuBad = mtuText.isNotEmpty() &&
                (mtuTyped == null || mtuTyped !in ConnectionProfile.MTU_MIN..ConnectionProfile.MTU_MAX)
            LtrOutlinedTextField(
                value = mtuText,
                onValueChange = { typed ->
                    mtuText = typed.filter { it.isDigit() }.take(5)
                    mtuText.toIntOrNull()
                        ?.takeIf { it in ConnectionProfile.MTU_MIN..ConnectionProfile.MTU_MAX }
                        ?.let { onProfileChange(profile.copy(mtu = it)) }
                },
                enabled = editable,
                singleLine = true,
                isError = mtuBad,
                label = { Text(stringResource(R.string.mtu_custom_label)) },
                supportingText = {
                    Text(
                        if (mtuBad) {
                            stringResource(
                                R.string.mtu_custom_range,
                                ConnectionProfile.MTU_MIN,
                                ConnectionProfile.MTU_MAX,
                            )
                        } else {
                            stringResource(R.string.mtu_custom_help)
                        },
                    )
                },
                keyboardType = KeyboardType.Number,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        GroupFooter(stringResource(R.string.mtu_desc))
    }

    settingsSection {
        GroupCaption(stringResource(R.string.cat_group_antidpi))
        SettingsGroup {
            SettingsSwitchRow(
                title = stringResource(R.string.fragment_title),
                summary = stringResource(R.string.fragment_desc),
                checked = profile.fragment,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(fragment = it)) },
            )
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.ech_title),
                summary = stringResource(R.string.ech_desc),
                checked = profile.ech,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(ech = it)) },
            )
            // ISSUE #44 (1.3.1): only meaningful while ECH is on, so it is not
            // shown otherwise - an always-visible field for a switched-off feature
            // is a setting people fill in and then wonder about.
            if (profile.ech) {
                LtrOutlinedTextField(
                    value = profile.echConfig,
                    onValueChange = { onProfileChange(profile.copy(echConfig = it.trim())) },
                    enabled = editable,
                    singleLine = true,
                    label = { Text(stringResource(R.string.ech_config_label)) },
                    supportingText = { Text(stringResource(R.string.ech_config_help)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.masque_http2),
                summary = stringResource(R.string.masque_http2_desc),
                checked = profile.masqueHttp2,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(masqueHttp2 = it)) },
            )
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.quick_reconnect),
                summary = stringResource(R.string.quick_reconnect_desc),
                checked = profile.quickReconnect,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(quickReconnect = it)) },
            )
            if (profile.quickReconnect) {
                RowDivider(inset = false)
                SettingsSwitchRow(
                    title = stringResource(R.string.fast_endpoint_title),
                    summary = stringResource(R.string.fast_endpoint_desc),
                    checked = profile.fastEndpointOnly,
                    enabled = editable,
                    onCheckedChange = { onProfileChange(profile.copy(fastEndpointOnly = it)) },
                )
            }
        }
    }

    if (profile.fragment) {
        settingsSection {
            GroupCaption(stringResource(R.string.fragment_title))
            SettingsGroup {
                // Picking "Custom" when the fields already happen to match a preset
                // (e.g. straight from "Default") must still land on Custom and show
                // the raw fields, even though nothing in the profile actually changed
                // - fragmentPresetOf alone could not tell that case apart from "the
                // fields still match Default", so the explicit choice is tracked here.
                // rememberSaveable, not remember: a rotation (or the activity being
                // recreated while the keyboard is open) used to drop this, so the
                // boxes vanished and the page fell back to whichever preset the
                // values happened to match - including "Default" for an empty pair,
                // which hid the fields the user was typing in.
                var customChosen by rememberSaveable { mutableStateOf(false) }
                val preset = if (customChosen) {
                    FragmentPreset.CUSTOM
                } else {
                    fragmentPresetOf(profile.fragmentSize, profile.fragmentDelay)
                }
                SettingsChoiceRow(
                    title = stringResource(R.string.fragment_preset_title),
                    icon = Icons.Rounded.Shield,
                    options = FragmentPreset.entries,
                    selected = preset,
                    label = { fragmentPresetLabel(it) },
                    optionDescription = { fragmentPresetDescription(it) },
                    onSelect = {
                        if (it == FragmentPreset.CUSTOM) {
                            customChosen = true
                        } else {
                            customChosen = false
                            val (size, delay) = FRAGMENT_PRESET_VALUES.getValue(it)
                            onProfileChange(profile.copy(fragmentSize = size, fragmentDelay = delay))
                        }
                    },
                    enabled = editable,
                )
                if (preset != FragmentPreset.DEFAULT) {
                    GroupFooter(fragmentPresetDescription(preset))
                }
                if (preset == FragmentPreset.CUSTOM) {
                    RowDivider(inset = false)
                    SettingsBlock {
                        // ROOT-CAUSE FIX (the custom fragment boxes "accepted no
                        // text"): both fields were driven straight off
                        // profile.fragmentSize / .fragmentDelay, values that the
                        // engine only accepts through Profile.sanitizedRange().
                        // Anything else was written to the profile and then
                        // dropped - and because the value round-trips, the box
                        // could come back looking unchanged/empty, which reads as
                        // "typing does nothing". They now own their text, exactly
                        // like the free MTU field above, and an entry the engine
                        // cannot use is flagged instead of being swallowed.
                        var sizeText by remember(profile.fragmentSize) {
                            mutableStateOf(profile.fragmentSize)
                        }
                        var delayText by remember(profile.fragmentDelay) {
                            mutableStateOf(profile.fragmentDelay)
                        }
                        val sizeBad = sizeText.isNotBlank() &&
                            !FRAGMENT_RANGE.matches(sizeText.trim())
                        val delayBad = delayText.isNotBlank() &&
                            !FRAGMENT_RANGE.matches(delayText.trim())
                        LtrOutlinedTextField(
                            value = sizeText,
                            onValueChange = { typed ->
                                sizeText = typed
                                onProfileChange(profile.copy(fragmentSize = typed.trim()))
                            },
                            enabled = editable,
                            singleLine = true,
                            isError = sizeBad,
                            label = { Text(stringResource(R.string.fragment_size_label)) },
                            placeholder = { Text(stringResource(R.string.fragment_size_hint)) },
                            supportingText = if (sizeBad) {
                                { Text(stringResource(R.string.fragment_range_invalid)) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))
                        LtrOutlinedTextField(
                            value = delayText,
                            onValueChange = { typed ->
                                delayText = typed
                                onProfileChange(profile.copy(fragmentDelay = typed.trim()))
                            },
                            enabled = editable,
                            singleLine = true,
                            isError = delayBad,
                            label = { Text(stringResource(R.string.fragment_delay_label)) },
                            placeholder = { Text(stringResource(R.string.fragment_delay_hint)) },
                            supportingText = if (delayBad) {
                                { Text(stringResource(R.string.fragment_range_invalid)) }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }


    // The TLS fingerprint belongs with the other anti-DPI controls: it is the
    // same kind of obfuscation, so it lives here instead of the core page.
    tls24TlsSections(profile, editable, onProfileChange)
    }
}

// ---------------------------------------------------------------- dns + routing

@Composable
private fun DnsRoutingPage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) = SettingsScaffold(
    stringResource(R.string.cat_dns_routing), onBack, modifier,
    icon = Icons.Rounded.Dns, accent = AetherGlowCyan, subtitle = stringResource(R.string.cat_dns_routing_desc),
) {
    settingsSection {
        GroupCaption(stringResource(R.string.dns_label))
        SettingsGroup {
            SettingsBlock(helper = stringResource(R.string.dns_help)) {
                LtrOutlinedTextField(
                    value = profile.dnsServers,
                    onValueChange = { onProfileChange(profile.copy(dnsServers = it)) },
                    enabled = editable,
                    singleLine = true,
                    label = { Text(stringResource(R.string.dns_label)) },
                    placeholder = { Text(stringResource(R.string.dns_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    settingsSection {
        GroupCaption(stringResource(R.string.section_routes))
        SettingsGroup {
            // 1.4.0 smart routing (core/SmartLists.kt)
            SettingsSwitchRow(
                title = stringResource(R.string.bypass_iran_title),
                summary = stringResource(R.string.bypass_iran_desc),
                checked = profile.bypassIran,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(bypassIran = it)) },
            )
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.block_ads_title),
                summary = stringResource(R.string.block_ads_desc),
                checked = profile.blockAds,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(blockAds = it)) },
            )
            RowDivider(inset = false)
            SettingsBlock {
                LtrOutlinedTextField(
                    value = profile.routeBlock,
                    onValueChange = { onProfileChange(profile.copy(routeBlock = it)) },
                    enabled = editable,
                    singleLine = false,
                    label = { Text(stringResource(R.string.route_block_label)) },
                    placeholder = { Text(stringResource(R.string.route_block_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                LtrOutlinedTextField(
                    value = profile.routeDirect,
                    onValueChange = { onProfileChange(profile.copy(routeDirect = it)) },
                    enabled = editable,
                    singleLine = false,
                    label = { Text(stringResource(R.string.route_direct_label)) },
                    placeholder = { Text(stringResource(R.string.route_direct_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.route_sniff_title),
                summary = stringResource(R.string.route_sniff_desc),
                checked = profile.routeSniff,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(routeSniff = it)) },
            )
            if (profile.routeSniff) {
                RowDivider(inset = false)
                SettingsBlock {
                    LtrOutlinedTextField(
                        value = if (profile.routeSniffMs == 0) "" else profile.routeSniffMs.toString(),
                        onValueChange = {
                            onProfileChange(
                                profile.copy(
                                    routeSniffMs = it.filter(Char::isDigit).take(4).toIntOrNull() ?: 0,
                                ),
                            )
                        },
                        enabled = editable,
                        singleLine = true,
                        label = { Text(stringResource(R.string.route_sniff_ms_label)) },
                        placeholder = { Text(stringResource(R.string.route_sniff_ms_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        GroupFooter(stringResource(R.string.routes_help))
    }
}

// ---------------------------------------------------------------- upstream

@Composable
private fun UpstreamPage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) = SettingsScaffold(
    stringResource(R.string.section_upstream), onBack, modifier,
    icon = Icons.Rounded.Link, accent = AetherMint, subtitle = stringResource(R.string.cat_upstream_desc),
) {
    settingsSection {
        SettingsGroup {
            SettingsBlock {
                LtrOutlinedTextField(
                    value = profile.upstreamProxy,
                    onValueChange = { onProfileChange(profile.copy(upstreamProxy = it)) },
                    enabled = editable,
                    singleLine = true,
                    label = { Text(stringResource(R.string.upstream_label)) },
                    placeholder = { Text(stringResource(R.string.upstream_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        GroupFooter(stringResource(R.string.upstream_help))
    }
}

// ---------------------------------------------------------------- zero trust

@Composable
private fun ZeroTrustPage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) = SettingsScaffold(
    stringResource(R.string.section_zerotrust), onBack, modifier,
    icon = Icons.Rounded.VpnKey, accent = AetherGlowCyan, subtitle = stringResource(R.string.cat_zerotrust_desc),
) {
    settingsSection {
        SettingsGroup {
            SettingsChoiceRow(
                title = stringResource(R.string.team_auth_label),
                icon = Icons.Rounded.VpnKey,
                options = TeamAuth.entries,
                selected = profile.teamAuth,
                label = { teamAuthLabel(it) },
                onSelect = { onProfileChange(profile.copy(teamAuth = it)) },
                enabled = editable,
            )
        }
        GroupFooter(stringResource(R.string.team_auth_desc))
    }

    if (profile.teamAuth != TeamAuth.OFF) {
        settingsSection {
            // AUDIT F-3: the Access service token / client secret are typed and
            // stored here. Screenshot-, screen-record- and recents-blind while
            // this section is composed.
            SecureSurface()
            SettingsGroup {
                SettingsBlock {
                    LtrOutlinedTextField(
                        value = profile.team,
                        onValueChange = { onProfileChange(profile.copy(team = it)) },
                        enabled = editable,
                        singleLine = true,
                        label = { Text(stringResource(R.string.team_label)) },
                        placeholder = { Text(stringResource(R.string.team_hint)) },
                        supportingText = { Text(stringResource(R.string.team_help)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    when (profile.teamAuth) {
                        TeamAuth.SERVICE_TOKEN -> {
                            Spacer(Modifier.height(12.dp))
                            LtrOutlinedTextField(
                                value = profile.accessClientId,
                                onValueChange = { onProfileChange(profile.copy(accessClientId = it)) },
                                enabled = editable,
                                singleLine = true,
                                label = { Text(stringResource(R.string.access_id_label)) },
                                // 1.3.1: which of the three methods needs the user
                                // present, and which does not, was nowhere on this
                                // screen. This one does not.
                                supportingText = { Text(stringResource(R.string.team_auth_service_note)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(12.dp))
                            LtrOutlinedTextField(
                                value = profile.accessClientSecret,
                                onValueChange = { onProfileChange(profile.copy(accessClientSecret = it)) },
                                enabled = editable,
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                label = { Text(stringResource(R.string.access_secret_label)) },
                                supportingText = { Text(stringResource(R.string.access_secret_help)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        TeamAuth.EMAIL -> {
                            Spacer(Modifier.height(12.dp))
                            LtrOutlinedTextField(
                                value = profile.accessEmail,
                                onValueChange = { onProfileChange(profile.copy(accessEmail = it)) },
                                enabled = editable,
                                singleLine = true,
                                label = { Text(stringResource(R.string.access_email_label)) },
                                // 1.3.1, issue #12: say what actually happens. Since
                                // 1.4.0-r9 the user can sign in beforehand in the
                                // group below (ZeroTrustMembershipGroup); without
                                // that, the code is asked for DURING the connect, in
                                // a dialog (see LoginCodeDialog), and the engine
                                // waits five minutes for it.
                                supportingText = { Text(stringResource(R.string.team_auth_email_note)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        TeamAuth.TOKEN -> {
                            Spacer(Modifier.height(12.dp))
                            // 1.3.1: tell the user what the verdict on their paste
                            // is, next to the field, instead of letting a bad or
                            // expired token become a failed connect whose reason is
                            // one line in the diagnostics log. Same two checks the
                            // engine makes; see [AccessToken] for why this is not
                            // and cannot be a verification.
                            val verdict = AccessToken.inspect(profile.accessToken)
                            LtrOutlinedTextField(
                                value = profile.accessToken,
                                onValueChange = { onProfileChange(profile.copy(accessToken = it)) },
                                enabled = editable,
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                label = { Text(stringResource(R.string.access_token_label)) },
                                isError = verdict is AccessToken.Verdict.Malformed ||
                                    verdict is AccessToken.Verdict.Expired,
                                supportingText = {
                                    Text(
                                        when (verdict) {
                                            AccessToken.Verdict.Empty ->
                                                stringResource(R.string.access_token_how)
                                            AccessToken.Verdict.Malformed ->
                                                stringResource(R.string.access_token_bad)
                                            AccessToken.Verdict.Expired ->
                                                stringResource(R.string.access_token_expired)
                                            is AccessToken.Verdict.Usable -> when (val d = verdict.daysLeft) {
                                                null -> stringResource(R.string.access_token_nodate)
                                                0L -> stringResource(R.string.access_token_ok_soon)
                                                // See the note in LoginCodeDialog:
                                                // a count in front of a noun is a
                                                // <plurals>, not a format string.
                                                else -> pluralStringResource(
                                                    R.plurals.access_token_ok,
                                                    d.toInt(),
                                                    d,
                                                )
                                            }
                                        },
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        TeamAuth.OFF -> Unit
                    }
                }
                RowDivider(inset = false)
                SettingsSwitchRow(
                    title = stringResource(R.string.gateway_title),
                    summary = stringResource(R.string.gateway_desc),
                    checked = profile.gateway,
                    enabled = editable,
                    onCheckedChange = { onProfileChange(profile.copy(gateway = it)) },
                )
            }
        }
        // 1.4.0-r9 (issue #12): membership and "sign in first, then connect".
        // Its own group, below the fields it reads, so the status always sits
        // under the team and address it is about. See ZeroTrustMembership.kt.
        settingsSection {
            ZeroTrustMembershipGroup(profile, editable)
        }
    }
}

// ---------------------------------------------------------------- apps

@Composable
private fun AppsPage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showSplitPicker by remember { mutableStateOf(false) }
    var showBlockedPicker by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val copied = stringResource(R.string.share_copied)
    // The ports the bridge is ACTUALLY listening on, falling back to the standard
    // ones while it is not running (1.3.1).
    //
    // These two rows used to print the constants unconditionally, while the Share
    // card on the home screen showed the live values from the same object - so the
    // two screens could disagree, and this one is the one with a copy button. The
    // bridge binds a fixed port and retries it rather than moving, so today the
    // live value is either the constant or null; reading it anyway means this row
    // cannot start lying if that ever changes.
    val liveSocksPort by ShareBridge.socksPort.collectAsState()
    val liveHttpPort by ShareBridge.httpPort.collectAsState()
    val socks = "127.0.0.1:${liveSocksPort ?: ShareBridge.SOCKS_SHARE_PORT}"
    val http = "127.0.0.1:${liveHttpPort ?: ShareBridge.HTTP_SHARE_PORT}"

    SettingsScaffold(
    stringResource(R.string.cat_apps), onBack, modifier,
    icon = Icons.Rounded.Apps, accent = AetherBlue, subtitle = stringResource(R.string.cat_apps_desc),
) {
        settingsSection {
            GroupCaption(stringResource(R.string.section_routing))
            SettingsGroup {
                SettingsSwitchRow(
                    title = stringResource(R.string.proxy_mode_title),
                    summary = stringResource(R.string.proxy_mode_desc),
                    icon = Icons.Rounded.Link,
                    checked = profile.proxyMode,
                    enabled = editable,
                    onCheckedChange = { onProfileChange(profile.copy(proxyMode = it)) },
                )
                if (profile.proxyMode) {
                    RowDivider(inset = false)
                    // Fixed, standard ports: the same value every session, so
                    // what the user copies into another app keeps working.
                    SettingsValueRow(
                        title = stringResource(R.string.proxy_socks_label),
                        value = socks,
                    ) {
                        CopyButton {
                            clipboard.setText(AnnotatedString(socks))
                            Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                        }
                    }
                    RowDivider(inset = false)
                    SettingsValueRow(
                        title = stringResource(R.string.proxy_http_label),
                        value = http,
                    ) {
                        CopyButton {
                            clipboard.setText(AnnotatedString(http))
                            Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        settingsSection {
            GroupCaption(stringResource(R.string.split_mode))
            SettingsGroup {
                SettingsBlock {
                    SegmentedSelector(
                        options = SplitMode.entries,
                        selected = profile.splitMode,
                        onSelect = { onProfileChange(profile.copy(splitMode = it)) },
                        label = { splitLabel(it) },
                        enabled = editable,
                    )
                }
                if (profile.splitMode != SplitMode.OFF) {
                    RowDivider(inset = false)
                    SettingsActionRow(
                        title = stringResource(R.string.split_select_apps, profile.splitApps.size),
                        icon = Icons.Rounded.Apps,
                        enabled = editable,
                        onClick = { showSplitPicker = true },
                    )
                }
            }
        }

        settingsSection {
            SettingsGroup {
                SettingsActionRow(
                    title = stringResource(R.string.blocked_select_apps, profile.blockedApps.size),
                    icon = Icons.Rounded.Block,
                    enabled = editable,
                    onClick = { showBlockedPicker = true },
                )
            }
            GroupFooter(stringResource(R.string.blocked_apps_desc))
        }
    }

    if (showSplitPicker) {
        AppPickerDialog(
            selected = profile.splitApps,
            onDismiss = { showSplitPicker = false },
            onConfirm = {
                onProfileChange(profile.copy(splitApps = it))
                showSplitPicker = false
            },
        )
    }
    if (showBlockedPicker) {
        AppPickerDialog(
            selected = profile.blockedApps,
            onDismiss = { showBlockedPicker = false },
            onConfirm = {
                onProfileChange(profile.copy(blockedApps = it))
                showBlockedPicker = false
            },
        )
    }
}

@Composable
private fun CopyButton(onCopy: () -> Unit) {
    IconButton(onClick = onCopy) {
        Icon(
            imageVector = Icons.Rounded.ContentCopy,
            contentDescription = stringResource(R.string.share_copy),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
    }
}

// ---------------------------------------------------------------- security

@Composable
private fun SecurityPage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) = SettingsScaffold(
    stringResource(R.string.section_security), onBack, modifier,
    icon = Icons.Rounded.Lock, accent = AetherMint, subtitle = stringResource(R.string.cat_security_desc),
) {
    settingsSection {
        SettingsGroup {
            SettingsSwitchRow(
                title = stringResource(R.string.kill_switch_title),
                summary = stringResource(R.string.kill_switch_desc),
                icon = Icons.Rounded.Lock,
                checked = profile.killSwitch,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(killSwitch = it)) },
            )
            if (profile.killSwitch) {
                RowDivider()
                SettingsSwitchRow(
                    title = stringResource(R.string.strict_kill_switch_title),
                    summary = stringResource(R.string.strict_kill_switch_desc),
                    checked = profile.strictKillSwitch,
                    enabled = editable,
                    onCheckedChange = { onProfileChange(profile.copy(strictKillSwitch = it)) },
                )
            }
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.ipv6_leak_title),
                summary = stringResource(R.string.ipv6_leak_desc),
                checked = profile.ipv6LeakProtection,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(ipv6LeakProtection = it)) },
            )
        }
    }

    settingsSection {
        GroupCaption(stringResource(R.string.cat_group_recovery))
        SettingsGroup {
            SettingsSwitchRow(
                title = stringResource(R.string.reprovision_title),
                summary = stringResource(R.string.reprovision_desc),
                checked = profile.autoReprovision,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(autoReprovision = it)) },
            )
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.smart_reconnect_title),
                summary = stringResource(R.string.smart_reconnect_desc),
                checked = profile.smartReconnect,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(smartReconnect = it)) },
            )
            if (profile.smartReconnect) {
                RowDivider(inset = false)
                SettingsChoiceRow(
                    title = stringResource(R.string.reconnect_limit_label),
                    options = listOf(3, 5, 10, 15, 20),
                    selected = profile.reconnectRetryLimit,
                    label = { "$it" },
                    onSelect = { onProfileChange(profile.copy(reconnectRetryLimit = it)) },
                    enabled = editable,
                )
            }
        }
    }
}

// ---------------------------------------------------------------- engine

@Composable
private fun EnginePage(
    profile: ConnectionProfile,
    editable: Boolean,
    onProfileChange: (ConnectionProfile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) = SettingsScaffold(
    stringResource(R.string.section_engine_tuning), onBack, modifier,
    icon = Icons.Rounded.Tune, accent = AetherViolet, subtitle = stringResource(R.string.cat_engine_desc),
) {
    // Engine timings and safety switches. Fragment sizes, TLS fingerprints,
    // server names and NAT64 are not here: each lives on the page it belongs to
    // (Transport and Connection), so this page stays short.
    settingsSection {
        GroupCaption(stringResource(R.string.cat_group_tuning))
        SettingsGroup {
            SettingsBlock {
                LtrOutlinedTextField(
                    value = profile.tlsGroups,
                    onValueChange = { onProfileChange(profile.copy(tlsGroups = it)) },
                    enabled = editable,
                    singleLine = true,
                    label = { Text(stringResource(R.string.tls_groups_label)) },
                    placeholder = { Text(stringResource(R.string.tls_groups_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            RowDivider(inset = false)
            SettingsBlock {
                LtrOutlinedTextField(
                    value = if (profile.validateSecs == 0) "" else profile.validateSecs.toString(),
                    onValueChange = {
                        onProfileChange(
                            profile.copy(validateSecs = it.filter(Char::isDigit).take(4).toIntOrNull() ?: 0),
                        )
                    },
                    enabled = editable,
                    singleLine = true,
                    label = { Text(stringResource(R.string.validate_secs_label)) },
                    placeholder = { Text(stringResource(R.string.secs_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            RowDivider(inset = false)
            SettingsBlock {
                LtrOutlinedTextField(
                    value = if (profile.reconnectSecs == 0) "" else profile.reconnectSecs.toString(),
                    onValueChange = {
                        onProfileChange(
                            profile.copy(reconnectSecs = it.filter(Char::isDigit).take(4).toIntOrNull() ?: 0),
                        )
                    },
                    enabled = editable,
                    singleLine = true,
                    label = { Text(stringResource(R.string.reconnect_secs_label)) },
                    placeholder = { Text(stringResource(R.string.secs_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.no_data_check_title),
                summary = stringResource(R.string.no_data_check_desc),
                checked = profile.noDataCheck,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(noDataCheck = it)) },
            )
            RowDivider(inset = false)
            SettingsSwitchRow(
                title = stringResource(R.string.no_profile_retry_title),
                summary = stringResource(R.string.no_profile_retry_desc),
                checked = profile.noProfileRetry,
                enabled = editable,
                onCheckedChange = { onProfileChange(profile.copy(noProfileRetry = it)) },
            )
            RowDivider(inset = false)
            SettingsChoiceRow(
                title = stringResource(R.string.core_log_level_label),
                options = CoreLogLevel.entries,
                selected = profile.coreLogLevel,
                label = { it.name },
                onSelect = { onProfileChange(profile.copy(coreLogLevel = it)) },
                enabled = editable,
            )
        }
    }

    // Engine core 2.5.0: what goes ahead of the HTTP/3 handshake, and the helper
    // that carries that handshake. Both default to the engine's own behaviour.
    settingsSection {
        GroupCaption(stringResource(R.string.cat_group_handshake))
        SettingsGroup {
            SettingsChoiceRow(
                title = stringResource(R.string.opener_title),
                options = Opener.entries,
                selected = profile.opener,
                label = { openerLabel(it) },
                optionDescription = { openerDescription(it) },
                onSelect = { onProfileChange(profile.copy(opener = it)) },
                enabled = editable,
            )
            RowDivider(inset = false)
            SettingsBlock {
                LtrOutlinedTextField(
                    value = profile.handshakeVia,
                    onValueChange = { onProfileChange(profile.copy(handshakeVia = it.trim())) },
                    enabled = editable,
                    singleLine = true,
                    isError = profile.handshakeVia.isNotBlank() &&
                        profile.sanitizedHandshakeVia() == null,
                    label = { Text(stringResource(R.string.handshake_via_label)) },
                    placeholder = { Text(stringResource(R.string.handshake_via_hint)) },
                    supportingText = { Text(stringResource(R.string.handshake_via_help)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        GroupFooter(stringResource(R.string.handshake_group_footer))
    }
}

@Composable
private fun openerLabel(opener: Opener): String = when (opener) {
    Opener.AUTO -> stringResource(R.string.opener_auto)
    Opener.STUN -> stringResource(R.string.opener_stun)
    Opener.QUIC_V2 -> stringResource(R.string.opener_quic_v2)
    Opener.OFF -> stringResource(R.string.opener_off)
}

@Composable
private fun openerDescription(opener: Opener): String = when (opener) {
    Opener.AUTO -> stringResource(R.string.opener_auto_desc)
    Opener.STUN -> stringResource(R.string.opener_stun_desc)
    Opener.QUIC_V2 -> stringResource(R.string.opener_quic_v2_desc)
    Opener.OFF -> stringResource(R.string.opener_off_desc)
}

@Composable
private fun nat64ModeLabel(mode: Nat64Mode): String = when (mode) {
    Nat64Mode.AUTO -> stringResource(R.string.nat64_auto)
    Nat64Mode.OFF -> stringResource(R.string.nat64_off)
    Nat64Mode.COUNTRY -> stringResource(R.string.nat64_country)
    Nat64Mode.PREFIX -> stringResource(R.string.nat64_prefix)
}

@Composable
private fun nat64ModeDescription(mode: Nat64Mode): String = when (mode) {
    Nat64Mode.AUTO -> stringResource(R.string.nat64_auto_desc)
    Nat64Mode.OFF -> stringResource(R.string.nat64_off_desc)
    Nat64Mode.COUNTRY -> stringResource(R.string.nat64_country_desc)
    Nat64Mode.PREFIX -> stringResource(R.string.nat64_prefix_desc)
}

// ---------------------------------------------------------------- language

@Composable
private fun AppearancePage(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val current = LanguagePrefs.read(context)

    SettingsScaffold(
    stringResource(R.string.language_title), onBack, modifier,
    icon = Icons.Rounded.Language, accent = AetherBlue, subtitle = stringResource(R.string.cat_appearance_desc),
) {
        settingsSection {
            SettingsGroup {
                AppLanguage.entries.forEachIndexed { index, language ->
                    if (index > 0) RowDivider(inset = false)
                    SettingsRadioRow(
                        // Radio rows rather than a picker: the choice has to be
                        // readable in BOTH languages at the same time, so a user
                        // who cannot read the language the app is currently in
                        // can still find the row that says "English" or "فارسی".
                        title = languageLabel(language),
                        selected = language == current,
                        onSelect = {
                            if (language != current) {
                                LanguagePrefs.write(context, language)
                                // The locale lives in the Activity's base
                                // context, so it can only change by rebuilding
                                // the Activity. This is the same recreate() the
                                // system runs for a configuration change, so
                                // nothing is lost that a rotation would not also
                                // lose.
                                //
                                // findActivity, not `as? Activity`: LocalContext
                                // is not guaranteed to BE the activity, and this
                                // app deliberately wraps its contexts, so the
                                // plain cast could silently return null and turn
                                // the whole language switch into a no-op.
                                LanguagePrefs.findActivity(context)?.recreate()
                            }
                        },
                        icon = if (language == AppLanguage.SYSTEM) Icons.Rounded.Language else null,
                    )
                }
            }
            GroupFooter(stringResource(R.string.language_desc))
        }
    }
}

// ---------------------------------------------------------------- panel host

/** Hosts one of the existing self-contained cards on its own settings page. */
@Composable
private fun PanelPage(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) = SettingsScaffold(title, onBack, modifier) {
    item {
        Column(modifier = Modifier.fillMaxWidth()) { content() }
    }
}

// ---------------------------------------------------------------- labels

@Composable
private fun backendShortLabel(backend: TransportBackend): String = when (backend) {
    TransportBackend.AETHER -> "tvaVPN"
    TransportBackend.AETHER_PSIPHON -> "tvaVPN \u2192 Psiphon"
    TransportBackend.TOR -> "Tor"
    TransportBackend.AETHER_TOR -> "tvaVPN \u2192 Tor"
    TransportBackend.TOR_PSIPHON -> "Tor \u2192 Psiphon"
    TransportBackend.TOR_AETHER -> "Tor \u2192 tvaVPN"
    TransportBackend.LANTERN -> "Lantern"
    TransportBackend.LANTERN_PSIPHON -> "Lantern \u2192 Psiphon"
}

@Composable
private fun backendHelp(backend: TransportBackend): String = when (backend) {
    // Localised now. Both lines were hard-coded English in the old panel, so the
    // Persian UI explained its single most important setting in English.
    TransportBackend.AETHER -> stringResource(R.string.backend_help_aether)
    TransportBackend.AETHER_PSIPHON -> stringResource(R.string.backend_help_chained)
    TransportBackend.TOR -> stringResource(R.string.backend_help_tor)
    TransportBackend.AETHER_TOR -> stringResource(R.string.backend_help_aether_tor)
    TransportBackend.TOR_PSIPHON -> stringResource(R.string.backend_help_tor_psiphon)
    TransportBackend.TOR_AETHER -> stringResource(R.string.backend_help_tor_aether)
    TransportBackend.LANTERN -> stringResource(R.string.backend_help_lantern)
    TransportBackend.LANTERN_PSIPHON -> stringResource(R.string.backend_help_lantern_psiphon)
}

/** Bootstrap patience presets in seconds; 0 keeps the engine's own 75. */
private val TOR_DIRECT_PRESETS = listOf(0, 20, 45, 120, 240)

@Composable
private fun torCountryLabel(code: String): String =
    TorCountries.label(code, stringResource(R.string.tor_country_auto))

@Composable
private fun torDirectLabel(secs: Int): String = when (secs) {
    0 -> stringResource(R.string.tor_direct_auto)
    else -> stringResource(R.string.tor_direct_secs_value, secs)
}

@Composable
private fun torBridgesLabel(bridges: TorBridges): String = when (bridges) {
    TorBridges.AUTO -> stringResource(R.string.tor_bridges_auto)
    TorBridges.ALWAYS -> stringResource(R.string.tor_bridges_always)
    TorBridges.OFF -> stringResource(R.string.tor_bridges_off)
}

@Composable
private fun languageLabel(language: AppLanguage): String = when (language) {
    AppLanguage.SYSTEM -> stringResource(R.string.language_system)
    AppLanguage.ENGLISH -> stringResource(R.string.language_english)
    AppLanguage.PERSIAN -> stringResource(R.string.language_persian)
}

@Composable
private fun protocolLabel(protocol: Protocol): String = when (protocol) {
    Protocol.AUTO -> stringResource(R.string.protocol_auto)
    Protocol.MASQUE -> stringResource(R.string.protocol_masque)
    Protocol.WIREGUARD -> stringResource(R.string.protocol_wireguard)
    Protocol.GOOL -> stringResource(R.string.protocol_gool)
    Protocol.MIM -> stringResource(R.string.protocol_mim)
}

@Composable
private fun goolModeLabel(mode: GoolMode): String = when (mode) {
    GoolMode.MODERN -> stringResource(R.string.gool_mode_modern)
    GoolMode.CLASSIC -> stringResource(R.string.gool_mode_classic)
}

@Composable
private fun scanLabel(mode: ScanMode): String = when (mode) {
    ScanMode.TURBO -> stringResource(R.string.scan_turbo)
    ScanMode.BALANCED -> stringResource(R.string.scan_balanced)
    ScanMode.THOROUGH -> stringResource(R.string.scan_thorough)
    ScanMode.STEALTH -> stringResource(R.string.scan_stealth)
    ScanMode.IRONCLAD -> stringResource(R.string.scan_ironclad)
}

@Composable
private fun ipLabel(ip: IpVersion): String = when (ip) {
    IpVersion.V4 -> stringResource(R.string.ip_v4)
    IpVersion.V6 -> stringResource(R.string.ip_v6)
    IpVersion.BOTH -> stringResource(R.string.ip_both)
}

@Composable
private fun noizeLabel(n: Noize): String = when (n) {
    Noize.OFF -> stringResource(R.string.noize_off)
    Noize.LIGHT -> stringResource(R.string.noize_light)
    Noize.FIREWALL -> stringResource(R.string.noize_firewall)
    Noize.BALANCED -> stringResource(R.string.noize_balanced)
    Noize.GFW -> stringResource(R.string.noize_gfw)
    Noize.AGGRESSIVE -> stringResource(R.string.noize_aggressive)
}

@Composable
private fun endpointLabel(m: EndpointMode): String = when (m) {
    EndpointMode.AUTO -> stringResource(R.string.endpoint_auto)
    EndpointMode.MANUAL_PEER -> stringResource(R.string.endpoint_peer)
    EndpointMode.MANUAL_RANGE -> stringResource(R.string.endpoint_range)
}

@Composable
private fun teamAuthLabel(a: TeamAuth): String = when (a) {
    TeamAuth.OFF -> stringResource(R.string.team_auth_off)
    TeamAuth.SERVICE_TOKEN -> stringResource(R.string.team_auth_service)
    TeamAuth.EMAIL -> stringResource(R.string.team_auth_email)
    TeamAuth.TOKEN -> stringResource(R.string.team_auth_token)
}

@Composable
private fun splitLabel(m: SplitMode): String = when (m) {
    SplitMode.OFF -> stringResource(R.string.split_off)
    SplitMode.INCLUDE -> stringResource(R.string.split_include)
    SplitMode.EXCLUDE -> stringResource(R.string.split_exclude)
}

/**
 * The range syntax the engine accepts for `--fragment-size` / `--fragment-delay`,
 * kept identical to [ConnectionProfile.sanitizedRange] so the custom fragment
 * boxes can flag an entry the engine would have silently dropped.
 */
private val FRAGMENT_RANGE = Regex("^\\d{1,5}(-\\d{1,5})?$")

/** The (fragmentSize, fragmentDelay) pair each named [FragmentPreset] sets. [FragmentPreset.CUSTOM] has none - it is never set directly, only shown. */
val FRAGMENT_PRESET_VALUES: Map<FragmentPreset, Pair<String, String>> = mapOf(
    FragmentPreset.DEFAULT to ("" to ""),
    FragmentPreset.LIGHT to ("8-16" to "1-4"),
    FragmentPreset.BALANCED to ("16-32" to "2-10"),
    FragmentPreset.AGGRESSIVE to ("24-48" to "5-20"),
)

/** Which preset (if any) the current (size, delay) values match; [FragmentPreset.CUSTOM] when they match none. */
private fun fragmentPresetOf(size: String, delay: String): FragmentPreset =
    FRAGMENT_PRESET_VALUES.entries.firstOrNull { (_, v) -> v == (size.trim() to delay.trim()) }?.key
        ?: FragmentPreset.CUSTOM

@Composable
private fun fragmentPresetLabel(p: FragmentPreset): String = when (p) {
    FragmentPreset.DEFAULT -> stringResource(R.string.fragment_preset_default)
    FragmentPreset.LIGHT -> stringResource(R.string.fragment_preset_light)
    FragmentPreset.BALANCED -> stringResource(R.string.fragment_preset_balanced)
    FragmentPreset.AGGRESSIVE -> stringResource(R.string.fragment_preset_aggressive)
    FragmentPreset.CUSTOM -> stringResource(R.string.fragment_preset_custom)
}

@Composable
private fun fragmentPresetDescription(p: FragmentPreset): String = when (p) {
    FragmentPreset.DEFAULT -> stringResource(R.string.fragment_preset_default_desc)
    FragmentPreset.LIGHT -> stringResource(R.string.fragment_preset_light_desc)
    FragmentPreset.BALANCED -> stringResource(R.string.fragment_preset_balanced_desc)
    FragmentPreset.AGGRESSIVE -> stringResource(R.string.fragment_preset_aggressive_desc)
    FragmentPreset.CUSTOM -> stringResource(R.string.fragment_preset_custom_desc)
}

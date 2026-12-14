package studio.cluvex.aether

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.cluvex.aether.core.AetherController
import studio.cluvex.aether.core.AppLog
import studio.cluvex.aether.core.IpEndpoint
import studio.cluvex.aether.core.NetProbe
import studio.cluvex.aether.core.PortLease
import studio.cluvex.aether.core.RuntimeFlag
import studio.cluvex.aether.core.SignerIdentity
import studio.cluvex.aether.custom.ImportIntentBus
import studio.cluvex.aether.ui.TamperScreen
import studio.cluvex.aether.core.TunnelConfig
import studio.cluvex.aether.data.LanguagePrefs
import studio.cluvex.aether.data.OnboardingStore
import studio.cluvex.aether.data.ProfileStore
import studio.cluvex.aether.model.ConnectionProfile
import studio.cluvex.aether.model.ConnectionState
import studio.cluvex.aether.model.isBusy
import studio.cluvex.aether.model.isConnected
import studio.cluvex.aether.ui.HomeScreen
import studio.cluvex.aether.ui.LoginCodeDialog
import studio.cluvex.aether.ui.OnboardingScreen
import studio.cluvex.aether.ui.StartupUpdateDialog
import studio.cluvex.aether.ui.settings.isSettingsBackupFile
import studio.cluvex.aether.ui.theme.AetherTheme
import java.io.File

class MainActivity : ComponentActivity() {

    /**
     * Applies the in-app language before a single resource is read.
     *
     * This is why the choice lives in SharedPreferences rather than the DataStore
     * every other setting uses: `attachBaseContext` runs before `onCreate` and
     * cannot suspend, so an async read would paint the first frame in the old
     * language and then re-layout. See [LanguagePrefs].
     */
    override fun attachBaseContext(base: android.content.Context?) {
        super.attachBaseContext(base?.let { LanguagePrefs.wrap(it) } ?: base)
    }

    /**
     * Re-asserts the layout direction the language choice implies.
     *
     * `attachBaseContext` cannot do this on its own: the framework rewrites
     * `Locale.getDefault()` from the activity's own locale list after it runs, and
     * the decor view resolves its direction from exactly that. On an English phone
     * with the app set to Persian, that is what left the whole UI unmirrored. See
     * [LanguagePrefs] for the full chain.
     */
    private fun pinLayoutDirection() = LanguagePrefs.applyLayoutDirection(this)

    /**
     * EXTERNAL IMPORT (tvaVPN): the activity is already running (launchMode
     * "singleTask", see the manifest) and the user tapped another config
     * link/file, or shared another one in - a fresh VIEW/SEND intent arrives
     * here instead of a new onCreate. setIntent() keeps getIntent() consistent
     * for anything else that reads it later in this instance's lifetime.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AppLog.event(LOG_TAG, "onNewIntent: action=${intent.action}")
        handleIncomingIntent(intent)
    }

    /**
     * Turns the raw intent the system handed this activity into an
     * [ImportIntentBus.Payload], when it is one of the external-import cases
     * the manifest's VIEW/SEND filters declare. Everything after this is
     * CustomConfigsPage's (or, for a settings file, BackupPage's) job - see
     * ImportIntentBus - this only extracts the text or the file Uri, nothing
     * here parses or imports a config itself; [fileUriPayload] is the one
     * exception, a cheap peek just to tell the two JSON shapes apart.
     */
    private fun handleIncomingIntent(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { uri ->
                if (uri.scheme?.lowercase() in CONFIG_LINK_SCHEMES) {
                    // vmess:// / vless:// / npvt:// / ... - the URI itself is the
                    // config text, not a file to open.
                    AppLog.event(LOG_TAG, "VIEW intent: config link (scheme=${uri.scheme})")
                    ImportIntentBus.post(ImportIntentBus.Payload.Text(uri.toString()))
                } else {
                    // A content:// or file:// Uri from a file manager's "Open with".
                    AppLog.event(LOG_TAG, "VIEW intent: file Uri (scheme=${uri.scheme})")
                    postFileUriPayload(uri)
                }
            } ?: AppLog.event(LOG_TAG, "VIEW intent with no data Uri - ignored")
            Intent.ACTION_SEND -> {
                val type = intent.type.orEmpty()
                if (type.startsWith("text/")) {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
                    if (text != null) {
                        AppLog.event(LOG_TAG, "SEND intent: text/*, ${text.length} chars")
                        ImportIntentBus.post(ImportIntentBus.Payload.Text(text))
                    } else {
                        AppLog.event(LOG_TAG, "SEND intent: text/* with no usable EXTRA_TEXT - ignored")
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    }
                    if (uri != null) {
                        AppLog.event(LOG_TAG, "SEND intent: stream, type=$type")
                        postFileUriPayload(uri)
                    } else {
                        AppLog.event(LOG_TAG, "SEND intent: type=$type, no EXTRA_STREAM - ignored")
                    }
                }
            }
        }
    }

    /**
     * A `.json` file can be this app's own settings backup (see
     * [BackupPage.writeExport][studio.cluvex.aether.ui.settings.isSettingsBackupFile])
     * or a custom proxy config - both are plain JSON, so the file's own
     * content, not its name or MIME type, is what tells them apart. Without
     * this check a settings file opened from outside the app (tapped in a
     * file manager, shared in) always landed on CustomConfigsPage, which
     * rejected it as "the JSON has no proxy outbound" - a valid file,
     * misidentified.
     *
     * [isSettingsBackupFile] opens the Uri through the ContentResolver to peek
     * at it, which for some senders (a cloud-backed file app, some chat apps)
     * is a cross-process call that can stall. Doing that synchronously, still
     * on the main thread, inside onCreate/onNewIntent - before the window has
     * even drawn - risked losing that race on a cold start: ImportIntentBus
     * only ever holds one pending payload, so a slow or re-entrant call here
     * could post nothing, or post the wrong thing. Classifying off the main
     * thread and posting only once the answer is actually known avoids that.
     */
    private fun postFileUriPayload(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val isSettingsFile = isSettingsBackupFile(this@MainActivity, uri)
            val payload = if (isSettingsFile) {
                ImportIntentBus.Payload.SettingsFileUri(uri)
            } else {
                ImportIntentBus.Payload.FileUri(uri)
            }
            AppLog.event(LOG_TAG, "incoming file classified as ${if (isSettingsFile) "settings backup" else "proxy config"}")
            ImportIntentBus.post(payload)
        }
    }

    /**
     * `configChanges` keeps this activity alive across rotation, density and
     * uiMode changes, so nothing re-runs `onCreate` to re-apply the direction -
     * the framework's own re-application of the configuration, however, does run.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        pinLayoutDirection()
    }

    private lateinit var profileStore: ProfileStore

    /** Feature merge: first-run onboarding gate. */
    private lateinit var onboardingStore: OnboardingStore

    // Holds the profile to connect with once VPN consent is granted.
    private var pendingProfile: ConnectionProfile? = null

    // ------------------------------------------------------------------
    // SCRAMBLED-INPUT FIX (root cause): the UI used to render the settings —
    // including the ip:port / CIDR text fields — straight from the DataStore
    // flow while every keystroke was saved asynchronously. Fast typing raced
    // that disk round-trip: a keystroke was applied on top of a STALE value
    // that echoed back a moment later, so digits were dropped/reordered
    // ("127.0.0.1" -> "27.0.0.11") in EVERY locale, English and Persian alike.
    //
    // Fix: the UI owns a synchronous in-memory profile state updated
    // immediately on every change. DataStore is demoted to plain background
    // persistence: a single collector writes the LATEST snapshot (conflated),
    // so saves can never interleave or feed stale values back into the UI.
    // ------------------------------------------------------------------
    private val uiProfile = MutableStateFlow<ConnectionProfile?>(null)
    private val profileSaves = MutableSharedFlow<ConnectionProfile>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    // ------------------------------------------------------------------
    // VPN CONSENT FIX (1.7.0).
    //
    // When the system refuses the consent - another app is the Always-on VPN,
    // a work profile forbids VPN changes, or a screen overlay blocks the OK
    // button - the consent screen closes at once with RESULT_CANCELED. The old
    // callback ignored every result but RESULT_OK: nothing changed on screen.
    // Now a refusal is visible: an Error state, a diagnostics line, and a
    // dialog that says why and opens the VPN settings.
    // ------------------------------------------------------------------
    private var consentLaunchedAt = 0L

    /** null = hidden; true = refused without a dialog; false = dismissed / cancelled. */
    private var vpnConsentNotice by mutableStateOf<Boolean?>(null)

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val profile = pendingProfile ?: uiProfile.value
            val lostTap = pendingProfile == null
            pendingProfile = null
            var retry = false
            try {
                if (result.resultCode == RESULT_OK) {
                    if (profile != null) {
                        if (lostTap) {
                            AppLog.event(LOG_TAG, "VPN consent granted after activity recreation - connecting")
                        }
                        AetherController.connect(this, profile)
                    } else {
                        retry = true
                    }
                } else {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - consentLaunchedAt
                    val silent = consentLaunchedAt > 0L && elapsed in 0..CONSENT_SILENT_MS
                    AppLog.event(
                        LOG_TAG,
                        if (silent) "VPN consent refused by the system without a dialog after $elapsed ms"
                        else "VPN consent was not granted (dialog dismissed or its OK button blocked)",
                    )
                    AetherController.setState(ConnectionState.Error(getString(R.string.err_vpn_consent_denied)))
                    vpnConsentNotice = silent
                }
            } catch (e: Exception) {
                AppLog.event(LOG_TAG, "VPN consent callback failed: ${e.javaClass.simpleName}")
                AetherController.setState(ConnectionState.Error(getString(R.string.state_error)))
            } finally {
                consentLaunchedAt = 0L
            }
            if (retry) {
                // The profile was not loaded yet in this (recreated) activity:
                // run the normal path, which now finds the consent granted.
                toggleConnection(AetherController.state.value)
            }
        }

    /** Opens the system VPN list (Always-on VPN lives there), with safe fallbacks. */
    private fun openVpnSettings() {
        val candidates = listOf(
            android.provider.Settings.ACTION_VPN_SETTINGS,
            android.provider.Settings.ACTION_WIRELESS_SETTINGS,
            android.provider.Settings.ACTION_SETTINGS,
        )
        for (action in candidates) {
            try {
                startActivity(Intent(action))
                return
            } catch (_: android.content.ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        android.widget.Toast.makeText(this, getString(R.string.err_vpn_permission_unavailable), android.widget.Toast.LENGTH_LONG).show()
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            AppLog.event(LOG_TAG, "notification permission result: $granted")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.event(LOG_TAG, "onCreate (freshInstance=${savedInstanceState == null})")
        // Before the first frame: the window has to agree with the language, or
        // Compose inherits an LTR decor view and lays Persian out backwards.
        pinLayoutDirection()
        enableEdgeToEdge()

        // TAMPER BLOCK: a copy that is not signed with the official key (a
        // modified or re-signed APK from anywhere but the official releases) gets
        // an error screen and nothing else - no profile load, no IP lookups.
        if (SignerIdentity.isBlocked(this)) {
            AppLog.event(LOG_TAG, "signer check blocked this build - showing TamperScreen only")
            setContent {
                AetherTheme {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        TamperScreen(onExit = { finishAffinity() })
                    }
                }
            }
            return
        }

        profileStore = ProfileStore(applicationContext)
        onboardingStore = OnboardingStore(applicationContext)

        // Load the persisted profile ONCE as the initial UI state; from then
        // on the in-memory state is the single source of truth for the UI.
        // compareAndSet: if the user already changed something before the
        // initial load finished, never overwrite their edit.
        lifecycleScope.launch {
            uiProfile.compareAndSet(null, profileStore.profile.first())
        }

        // THE SCREEN MUST NOT CONTRADICT THE TUNNEL (1.8.4).
        //
        // AetherController's state lives in this process, but the tunnel does
        // not have to survive the same lifetime: MIUI/HyperOS can keep the VPN
        // running while the task - or the whole process - is torn down, and the
        // next launch of this Activity starts from the object's initial Idle.
        // That is the "the notification says connected, but when I open the app
        // it says disconnected" report. The service is the only authority on
        // whether a session exists, so ask it to publish the truth (and to
        // restore the saved session when there is nothing left to publish).
        if (AetherController.state.value is ConnectionState.Idle &&
            RuntimeFlag.wantConnected(applicationContext)
        ) {
            AppLog.event(LOG_TAG, "screen opened on a possibly live session - asking the service to sync")
            AetherController.syncState(applicationContext)
        }

        // Subscriptions (1.8.0): catch up on whichever ones are due, once per app
        // open. There is no background job for this - see SubscriptionStore's doc -
        // so this is the only place a subscription actually refreshes on its own.
        // Best-effort: a stale or unreachable network here must never block opening
        // the app, so any failure stays inside refreshDue (per-subscription) and
        // nothing here surfaces it further.
        lifecycleScope.launch {
            studio.cluvex.aether.custom.SubscriptionStore.refreshDue(applicationContext)
        }
        // Single background writer persisting the latest profile snapshot.
        //
        // UI-SPEED: `conflate()` alone still writes as fast as the collector can
        // drain, so holding a key down in a text field produced a DataStore
        // commit per keystroke - each one a serialise plus an fsync, on a device
        // that is often already busy bringing a tunnel up. A short debounce
        // collapses a burst of typing into ONE write of the final value, and
        // conflate keeps only the newest snapshot in the meantime, so no
        // intermediate value is ever written and nothing can be lost: the UI
        // already owns the authoritative state in memory (see uiProfile).
        lifecycleScope.launch {
            profileSaves
                .conflate()
                .debounce(PROFILE_SAVE_DEBOUNCE_MS)
                .collect { snapshot -> profileStore.save(snapshot) }
        }

        maybeRequestNotificationPermission()

        // EXTERNAL IMPORT: the intent that actually started this onCreate (a
        // plain launcher tap has no VIEW/SEND action, so this is a no-op then).
        handleIncomingIntent(intent)

        // Feature merge: a previous run died with an uncaught JVM
        // exception — open the saved crash report once so the user can see and
        // copy it. The report file deletes itself on dismiss.
        if (savedInstanceState == null && File(filesDir, AetherApp.CRASH_FILE).exists()) {
            AppLog.event(LOG_TAG, "previous run left a crash report - opening CrashReportActivity")
            startActivity(Intent(this, CrashReportActivity::class.java))
        }

        // Launched from the Quick Settings tile while VPN consent was still
        // missing: run the normal connect flow, which shows the system's VPN
        // consent dialog and then connects.
        if (intent?.getBooleanExtra(EXTRA_CONNECT_ON_LAUNCH, false) == true) {
            intent.removeExtra(EXTRA_CONNECT_ON_LAUNCH)
            AppLog.event(LOG_TAG, "launched from Quick Settings tile with CONNECT_ON_LAUNCH")
            lifecycleScope.launch {
                val current = AetherController.state.value
                if (!current.isConnected && !current.isBusy) {
                    toggleConnection(current)
                }
            }
        }

        setContent {
            AetherTheme {
                // Feature merge: first-run onboarding gate. initial =
                // true so upgrading users never see a flash of the pager; a
                // fresh install flips to the pager as soon as the (fast)
                // DataStore read lands.
                val onboardingDone by onboardingStore.completed.collectAsState(initial = true)
                val state by AetherController.state.collectAsState()
                // Synchronous UI profile state (see uiProfile above); null
                // only until the one-time initial load completes.
                val profile by uiProfile.collectAsState()
                val connectedSince by AetherController.connectedSince.collectAsState()
                val ipInfo by AetherController.ipInfo.collectAsState()
                val ipLoading by AetherController.ipLoading.collectAsState()

                // Refresh the shown IP whenever the connection phase flips:
                //  - connected  -> exit server IP (through the SOCKS proxy) + flag
                //  - idle       -> the user's real operator IP (direct)
                // NOTE: any resting, non-busy state (Idle OR Error/failed
                // connect) must show the real IP — previously Error fell into
                // "busy" and the operator IP was never fetched after a failure.
                val phase = when {
                    state.isConnected -> "connected"
                    state.isBusy -> "busy"
                    else -> "idle"
                }
                LaunchedEffect(phase) {
                    when (phase) {
                        "connected" -> {
                            // FLAG-FLICKER FIX: the automatic self-test
                            // (Diagnostics) is the single owner of the exit-IP
                            // lookup. This block used to fire its OWN parallel
                            // lookup; whichever finished last overwrote the
                            // badge, and because geo providers can disagree
                            // about the exit country, the flag flickered or
                            // suddenly changed. Now we only WAIT for the
                            // self-test's result and fetch ourselves purely as
                            // a last-resort fallback (guarded by
                            // offerTunnelIpInfo, so it can never overwrite).
                            AetherController.setIpLoading(true)
                            // 1.2.2 CPU FIX: this used to busy-poll a StateFlow
                            // every 250 ms for up to 100 s — as many as 400
                            // pointless wake-ups on the UI dispatcher right
                            // after connecting, exactly when the device is
                            // already busy. StateFlow is observable, so we now
                            // SUSPEND until the value we are waiting for
                            // actually arrives (zero wake-ups in between) and
                            // simply bound that wait with a timeout.
                            withTimeoutOrNull(100_000L) {
                                AetherController.ipInfo.first { it?.viaTunnel == true }
                            }
                            if (AetherController.ipInfo.value?.viaTunnel != true) {
                                val info = withContext(Dispatchers.IO) {
                                    NetProbe.fetchIpInfoViaSocksWithRetry(
                                        TunnelConfig.SOCKS_HOST,
                                        PortLease.socks,
                                    )
                                }
                                if (info != null) {
                                    AetherController.offerTunnelIpInfo(
                                        IpEndpoint(info.ip, info.countryCode, true),
                                    )
                                }
                            }
                            AetherController.setIpLoading(false)
                        }
                        "idle" -> {
                            AetherController.setIpInfo(null)
                            AetherController.setIpLoading(true)
                            val info = withContext(Dispatchers.IO) { NetProbe.fetchIpInfoDirectWithRetry() }
                            AetherController.setIpInfo(info?.let { IpEndpoint(it.ip, it.countryCode, false) })
                            AetherController.setIpLoading(false)
                        }
                        else -> {
                            // Connecting, reconnecting or disconnecting: no address
                            // is known yet, so say "checking" instead of
                            // "unavailable" until the next state settles.
                            AetherController.setIpInfo(null)
                            AetherController.setIpLoading(true)
                        }
                    }
                }

                Surface(modifier = Modifier.fillMaxSize()) {
                    // ZERO TRUST (1.3.1, issue #12): the engine may stop mid-connect
                    // and wait on stdin for the one-time code the organization just
                    // e-mailed. Placed here rather than inside a screen because the
                    // request can arrive while the user is anywhere in the app, and
                    // a prompt that only exists on one screen is one they miss.
                    // Renders nothing unless a request is outstanding.
                    LoginCodeDialog()
                    // Startup update check: once per process, after onboarding so a
                    // first-run user sees the intro pager before anything else.
                    if (onboardingDone) {
                        StartupUpdateDialog()
                    }
                    if (!onboardingDone) {
                        OnboardingScreen(
                            onFinished = {
                                AppLog.event(LOG_TAG, "onboarding finished")
                                lifecycleScope.launch { onboardingStore.markCompleted() }
                            },
                        )
                    } else {
                        HomeScreen(
                            state = state,
                            profile = profile ?: ConnectionProfile(),
                            connectedSince = connectedSince,
                            ipInfo = ipInfo,
                            ipLoading = ipLoading,
                            onProfileChange = { updated ->
                                // Update the UI synchronously — keystrokes must
                                // never wait for disk I/O — then persist in the
                                // background.
                                uiProfile.value = updated
                                profileSaves.tryEmit(updated)
                            },
                            onToggleConnection = { toggleConnection(state) },
                        )
                    }

                    // 1.7.0 VPN CONSENT FIX: a refusal the system never showed a
                    // dialog for is explained here, with a way to fix it.
                    vpnConsentNotice?.let { silent ->
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { vpnConsentNotice = null },
                            title = { androidx.compose.material3.Text(getString(R.string.vpn_consent_title)) },
                            text = {
                                androidx.compose.material3.Text(
                                    getString(
                                        if (silent) R.string.vpn_consent_body_silent
                                        else R.string.vpn_consent_body_cancelled,
                                    ),
                                )
                            },
                            confirmButton = {
                                androidx.compose.material3.TextButton(onClick = {
                                    vpnConsentNotice = null
                                    openVpnSettings()
                                }) { androidx.compose.material3.Text(getString(R.string.vpn_consent_open_settings)) }
                            },
                            dismissButton = {
                                androidx.compose.material3.TextButton(onClick = { vpnConsentNotice = null }) {
                                    androidx.compose.material3.Text(getString(R.string.vpn_consent_close))
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    private fun toggleConnection(state: ConnectionState) {
        if (state.isConnected || state.isBusy) {
            // Ride the CURRENT in-memory profile along with Disconnect (see the
            // comment on AetherController.disconnect): without it, a Strict Kill
            // Switch toggle flipped after connecting never reaches the service,
            // and disconnecting just drops the internet for a moment instead of
            // staying locked down as the switch now says it will.
            AetherController.disconnect(this, uiProfile.value)
            return
        }
        lifecycleScope.launch {
            val profile = uiProfile.value ?: profileStore.profile.first()
            val consent = AetherController.prepare(this@MainActivity)
            if (consent != null) {
                pendingProfile = profile
                consentLaunchedAt = android.os.SystemClock.elapsedRealtime()
                vpnPermissionLauncher.launch(consent)
            } else {
                AetherController.connect(this@MainActivity, profile)
            }
        }
    }

    /**
     * Flushes the pending settings snapshot when the activity leaves the
     * foreground.
     *
     * The debounce above is a batching window, not a place to lose data: if the
     * user changes a setting and immediately leaves, the coroutine that would
     * have written it 300ms later is cancelled with the lifecycle scope. Saving
     * here closes that window. `lifecycleScope` is already cancelled by the time
     * `onDestroy` runs, so this uses the store's own scope via a plain launch on
     * the process scope instead.
     */
    override fun onStop() {
        super.onStop()
        val pending = uiProfile.value ?: return
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            runCatching { profileStore.save(pending) }
                .onFailure { AppLog.event(LOG_TAG, "onStop: saving pending profile failed: ${it.javaClass.simpleName}") }
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    companion object {
        /** [AppLog] tag for everything logged from this activity. */
        private const val LOG_TAG = "main-activity"

        /** Set by the Quick Settings tile when it needs the consent dialog. */
        const val EXTRA_CONNECT_ON_LAUNCH = "studio.cluvex.aether.CONNECT_ON_LAUNCH"

        /**
         * How long a settings change waits before it is written to disk.
         *
         * Long enough to swallow a burst of typing, short enough that the value
         * is durable well before the user can leave the screen - and irrelevant
         * to correctness either way, because a connect reads the in-memory
         * profile, not the stored one.
         */
        private const val PROFILE_SAVE_DEBOUNCE_MS = 300L

        /** A refusal faster than this never showed a dialog (1.7.0 consent fix). */
        private const val CONSENT_SILENT_MS = 800L

        /**
         * Schemes ConfigParser parses as a bare link on their own (see
         * ConfigParser.LINK_SCHEMES) that also have a VIEW intent-filter in the
         * manifest. socks:// / socks5:// / wireguard:// / wg:// are left out of
         * both: those schemes are claimed by other, unrelated apps too broadly to
         * register tvaVPN for system-wide, so those still only import by paste.
         */
        private val CONFIG_LINK_SCHEMES = setOf(
            "vmess", "vless", "trojan", "ss", "hysteria2", "hy2", "hysteria", "hy", "npvt", "npvs",
        )
    }
}

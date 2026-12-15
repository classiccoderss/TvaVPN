package studio.cluvex.aether.vpn

import android.app.PendingIntent
import android.app.AlarmManager
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import studio.cluvex.aether.AetherApp
import studio.cluvex.aether.MainActivity
import studio.cluvex.aether.R
import studio.cluvex.aether.core.AetherController
import studio.cluvex.aether.core.AetherProcess
import studio.cluvex.aether.core.Diagnostics
import studio.cluvex.aether.core.IdentityVault
import studio.cluvex.aether.core.DpiBrain
import studio.cluvex.aether.core.EngineReadiness
import studio.cluvex.aether.core.LiveDataProof
import studio.cluvex.aether.core.DiagnosticsLog
import studio.cluvex.aether.core.EngineMeta
import studio.cluvex.aether.core.GuardianPrefs
import studio.cluvex.aether.core.LanternProcess
import studio.cluvex.aether.core.MasqueSniRotation
import studio.cluvex.aether.core.NetProbe
import studio.cluvex.aether.core.HandshakeSentinel
import studio.cluvex.aether.core.AutoCandidate
import studio.cluvex.aether.core.NetworkIdentity
import studio.cluvex.aether.core.OemBackground
import studio.cluvex.aether.core.ConnectionQuality
import studio.cluvex.aether.core.PingMonitor
import studio.cluvex.aether.core.PortLease
import studio.cluvex.aether.core.PortProbe
import studio.cluvex.aether.core.TorBootstrap
import studio.cluvex.aether.core.ProfileCodec
import studio.cluvex.aether.core.RuntimeFlag
import studio.cluvex.aether.data.ProfileStore
import kotlinx.coroutines.flow.first
import studio.cluvex.aether.core.HevTunnel
import studio.cluvex.aether.core.RoutingEngine
import studio.cluvex.aether.core.ShareBridge
import studio.cluvex.aether.core.SmartAuto
import studio.cluvex.aether.core.SmartPlusMemory
import studio.cluvex.aether.core.SmartPlusPlan
import studio.cluvex.aether.core.SocksTunBridge
import studio.cluvex.aether.core.TunnelConfig
import studio.cluvex.aether.core.TeamMembership
import studio.cluvex.aether.core.TeamSignInHandoff
import studio.cluvex.aether.data.TeamSignInStore
import studio.cluvex.aether.data.LanguagePrefs
import studio.cluvex.aether.data.SecretStore
import studio.cluvex.aether.data.ShareCredentials
import studio.cluvex.aether.model.ConnectionProfile
import studio.cluvex.aether.model.ConnectionState
import studio.cluvex.aether.model.Noize
import studio.cluvex.aether.model.ScanMode
import studio.cluvex.aether.model.EndpointMode
import studio.cluvex.aether.model.Protocol
import studio.cluvex.aether.model.SplitMode
import studio.cluvex.aether.model.TeamAuth
import studio.cluvex.aether.model.TorMode
import studio.cluvex.aether.model.TorBridges
import studio.cluvex.aether.model.TransportBackend
import studio.cluvex.aether.transport.ExternalTransport
import studio.cluvex.aether.transport.ExternalTransportFactory
import studio.cluvex.aether.transport.PsiphonRegionFallback
import studio.cluvex.aether.core.PsiphonEngine
import studio.cluvex.aether.core.PsiphonBootstrap
import studio.cluvex.aether.transport.TorSocksFront
import studio.cluvex.aether.widget.AetherWidgetProvider
import studio.cluvex.aether.custom.ChainBase
import studio.cluvex.aether.custom.ChainPlacement
import studio.cluvex.aether.custom.ConfigProtocol
import studio.cluvex.aether.custom.CustomConfig
import studio.cluvex.aether.custom.CustomConfigStore
import studio.cluvex.aether.custom.CustomSelection
import studio.cluvex.aether.custom.CustomSession
import studio.cluvex.aether.custom.HysteriaProcess
import studio.cluvex.aether.custom.HysteriaSettings
import studio.cluvex.aether.custom.XrayConfigBuilder
import studio.cluvex.aether.custom.XrayProcess
import studio.cluvex.aether.transport.PsiphonSocksFront
import studio.cluvex.aether.transport.PsiphonTransport
import java.io.File

/**
 * The heart of the app. On connect it:
 *   1. launches the bundled `aether` engine (opens SOCKS5 on 127.0.0.1:1819),
 *   2. waits until that port is actually reachable (ground-truth check),
 *   3. builds the VPN TUN interface,
 *   4. starts the embedded hev-socks5-tunnel core (libhev-socks5-tunnel.so) to forward all
 *      traffic through the proxy — replacing the need for v2rayNG entirely,
 *   5. supervises both processes and auto-reconnects on failure.
 */
class AetherVpnService : VpnService() {

    /**
     * The notification this service posts is user-visible text, so it has to obey
     * the in-app language choice exactly like the UI does. Without this the
     * status text would follow the phone's locale while the app showed another
     * language.
     */
    override fun attachBaseContext(base: android.content.Context?) {
        super.attachBaseContext(base?.let { LanguagePrefs.wrap(it) } ?: base)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tun: ParcelFileDescriptor? = null
    private var engine: AetherProcess? = null

    /**
     * Engines belonging to a Smart Plus race, for as long as one is alive.
     *
     * Separate from [engine] on purpose: [engine] is the SESSION's engine, the one
     * the supervisor watches and the one teardown stops. A racing engine is a probe
     * that is always killed inside [runRace]; keeping the two apart means a lane
     * can never be mistaken for the session, and that teardown of a session cannot
     * be confused by a probe that no longer exists.
     *
     * Synchronised because lanes add and remove from several coroutines.
     */
    private val raceEngines: MutableList<AetherProcess> =
        java.util.Collections.synchronizedList(mutableListOf())
    private var externalTransport: ExternalTransport? = null
    private var tunnelStarted: Boolean = false
    private var runJob: Job? = null

    /**
     * The teardown coroutine of the PREVIOUS session, if one is still
     * finishing. A new connect waits for it instead of racing it (1.2.2
     * protocol-switch fix).
     */
    private var stopJob: Job? = null

    /**
     * The `startId` of the MOST RECENT start request delivered to
     * [onStartCommand], and the lock that makes the decision at the end of
     * [stopEverything] atomic with it.
     *
     * ROOT CAUSE of "Apply and reconnect" closing the app (1.3.0-r2's fix was
     * incomplete). The AI page disconnects, waits for [ConnectionState.Idle]
     * and immediately connects again. Idle is published by the teardown
     * coroutine BEFORE that coroutine drops the foreground notification and
     * calls `stopSelf()`, so the new CONNECT request can land while the old
     * teardown is still running -- and the teardown then stopped the service
     * out from under a start request the framework was already tracking. That
     * request's `onStartCommand` never ran (its service was gone), so nothing
     * ever called `startForeground()` for it and the framework killed the
     * process ~10 s later with
     * RemoteServiceException$ForegroundServiceDidNotStartInTimeException.
     *
     * `stopSelf()` with no argument stops the service no matter how many newer
     * start requests are pending; `stopSelf(startId)` only stops it when that
     * request is still the newest. Teardown now uses the latter and does
     * nothing at all when a newer request owns the service.
     */
    @Volatile
    private var latestStartId: Int = 0
    private val startIdLock = Any()

    /** Active userspace filter bridge (only when per-app blocking is on). */
    private var tunBridge: SocksTunBridge? = null

    /** Last profile the service ran with (kill-switch decisions). */
    private var lastProfile: ConnectionProfile? = null

    /**
     * Extra connects auto-select is allowed to try for the CURRENT user-initiated
     * connect, after the active custom config fails (1.8.0). Reset where a real
     * ACTION_CONNECT is handled in onStartCommand, so it never carries over from an
     * earlier attempt; the internal retries this field gates do not go through
     * onStartCommand at all, so they cannot reset it themselves. See
     * attemptCustomFailover.
     */
    private var failoverAttempts = 0

    /** True while the kill-switch blackhole TUN is up. */
    @Volatile
    private var lockdownTunActive = false

    /** Consecutive failed watchdog probes (1.2.4 stability watchdog). */
    private var probeFailures = 0

    /** Consecutive severe-latency samples while the data path is otherwise idle. */
    private var poorQualityCycles = 0

    /** One-shot guard for [registerSelfProbes]. */
    private var selfProbesRegistered = false

    /** True between [promoteToForeground] and [stopForegroundCompat]. */
    @Volatile
    private var foregroundActive = false

    /** Text of the notification currently posted, for the crash-handler rescue. */
    @Volatile
    private var lastNotifText: String? = null

    /**
     * Data-path byte total as it read at the previous watchdog decision, so a
     * failed probe can be checked against whether anything is actually moving.
     * See [dataPathBytes] and DATA_PATH_ALIVE_BYTES.
     */
    private var lastDataPathBytes = -1L

    // ---- 1.5.0 custom configs ---------------------------------------------
    /** The custom chain this session runs, or null for an ordinary session. */
    @Volatile
    private var customSelection: CustomSelection? = null

    /** The running Xray hop of a custom chain, and the watchdog that restarts it. */
    @Volatile
    private var xray: XrayProcess? = null
    private var hysteria: HysteriaProcess? = null
    private var xrayWatch: Job? = null
    private val xrayLock = Any()
    private var xrayGeneration = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        live = this
        // A start the FRAMEWORK makes for its own reasons is NOT a user connect.
        //
        // ROOT CAUSE of "closing the app (or opening it again) reconnects from the
        // beginning": Android re-establishes/rebinds a running VPN by starting the
        // service with action `android.net.VpnService` (VpnService.SERVICE_INTERFACE),
        // always WITHOUT our profile extra. That intent is neither null nor
        // action-less, so it fell through to the connect branch below, decoded an
        // EMPTY profile and called startTunnel() on it - which takes ownership by
        // cancelling the running session and killing its engine first. A perfectly
        // healthy tunnel was therefore torn down and re-dialled from scratch (with
        // default settings) every time the system touched the service, which on
        // this phone happens when the task is swiped away and when the app is
        // opened again. Treat it exactly like the action-less restart it is: a
        // restore request, which never re-dials a live session.
        val action = intent?.action
        val isSystemStart = action == null || action == VpnService.SERVICE_INTERFACE
        // Record which start request is the current owner BEFORE anything that
        // can take time (see [latestStartId]): a teardown that is finishing
        // must be able to tell that this request arrived and leave the service
        // to it instead of stopping it.
        synchronized(startIdLock) { latestStartId = startId }
        // FIRST STATEMENT, EVERY ACTION, NO EXCEPTIONS (1.3.0-r2 crash fix).
        //
        // ROOT CAUSE of "the app just closes" (ForegroundServiceDidNotStartInTime
        // Exception in AetherVpnService): every caller reaches this service through
        // ContextCompat.startForegroundService() -- AetherController.connect() AND
        // .disconnect(), the notification's Disconnect action, the tile and the
        // widget. Android's contract is per START REQUEST: each one must be
        // answered with startForeground() within 10 seconds or the framework kills
        // the process. The old code answered it only in the connect branch, so the
        // DISCONNECT branch returned without ever promoting the service and the
        // system killed the app about ten seconds later -- with the tunnel possibly
        // still up. Tapping Disconnect (or Cancel while it was verifying) was
        // therefore a guaranteed crash, not a rare race.
        //
        // Promoting first is also correct for the strict kill switch: that path
        // deliberately KEEPS the service alive with a blackhole TUN, so it needs a
        // foreground notification anyway. And it must never itself throw: a failure
        // to post the notification may not take the disconnect down with it.
        val foregroundOk = promoteToForeground(
            when (action) {
                ACTION_DISCONNECT -> getString(R.string.state_disconnecting)
                // A SYSTEM START IS NOT A NEW CONNECT, so it must not relabel a
                // running tunnel's notification as "starting the core". That
                // text used to stick forever, because this branch returns
                // without ever reaching the connect path that would repaint it:
                // the shade then said "starting" over a session that was up.
                null, VpnService.SERVICE_INTERFACE, ACTION_SYNC_STATE ->
                    lastNotifText ?: getString(R.string.state_launching)
                else -> getString(R.string.state_launching)
            },
        )
        // 1.5.1 crash fix: every action BUT disconnect is about to either launch the
        // engine or sit waiting for one, so it needs the foreground promotion above
        // to have actually succeeded - without it, the framework kills this process
        // in ~10s with ForegroundServiceDidNotStartInTimeException no matter what we
        // do next (see the comment on promoteToForeground for how this is reached,
        // e.g. the AI settings page's "Apply and reconnect now"). Bail out now,
        // instantly and on purpose, instead of letting the system do it later: no
        // engine ever starts, nothing leaks, and the user gets a clear error state
        // next time they open the app instead of the app just vanishing.
        // ACTION_DISCONNECT is exempt because it is handled below and already stops
        // the service quickly either way, which cancels the same pending deadline.
        // 1.4.0 smart routing is attached after the promotion, not before it: the
        // framework's ten seconds are already running when this method is
        // entered, so nothing that touches disk may run ahead of
        // startForeground().
        studio.cluvex.aether.core.SmartLists.attach(applicationContext)
        if (!foregroundOk && intent?.action != ACTION_DISCONNECT) {
            DiagnosticsLog.e(
                TAG,
                "Aborting ${intent?.action ?: "restart"}: startForeground was refused " +
                    "(the service was not in an eligible state to show it right now).",
            )
            // XIAOMI/MIUI FIX (recents swipe): a start the SYSTEM asked for - the
            // task-removal recovery alarm, or a START_STICKY restart after an OEM
            // kill - must not be turned into a permanent failure.
            //
            // Both of those arrive from the BACKGROUND, which is exactly the state
            // where Android 12+ is allowed to refuse startForeground(). The old
            // code answered that one refusal by clearing the user's "stay
            // connected" wish and stopping, so a single unlucky retry was enough
            // to lose the tunnel for good - on MIUI that is every swipe of the
            // task. Keep the wish, arm the next (bounded) attempt, and stop
            // quietly instead: the user never asked to disconnect.
            //
            // A start with NO ACTION - any caller that only asks for the service,
            // such as a keep-alive request - is a system start, not a user connect:
            // it must not be answered by clearing the "stay connected" wish.
            if (isSystemStart || action == ACTION_RESTORE_AFTER_TASK_REMOVED || action == ACTION_SYNC_STATE) {
                DiagnosticsLog.w(
                    TAG,
                    "This start came from recovery, not from a user connect - keeping the " +
                        "\"stay connected\" wish and arming the next recovery attempt.",
                )
                scheduleTaskRemovalRecovery()
                // A LIVE SESSION IS NEVER WHAT RECOVERY STOPS (1.8.2).
                //
                // ROOT CAUSE of "closing it drops the VPN for a moment and then
                // it connects again": stopSelf() below destroys the service that
                // owns a working tunnel, i.e. a start the user never made - a
                // system re-bind or a recovery alarm that could not post its
                // notification - took a healthy session down, and the next
                // recovery start had to dial it from scratch. There is nothing
                // left to promote here, so the session (and its foreground
                // record) is simply left alone.
                if (sessionIsRunning()) {
                    DiagnosticsLog.w(
                        TAG,
                        "A live session owns this service; keeping it instead of stopping the " +
                            "service over a notification that could not be posted.",
                    )
                    return START_STICKY
                }
                stopSelf()
                return START_NOT_STICKY
            }
            AetherController.setState(ConnectionState.Error(getString(R.string.fgs_start_blocked)))
            RuntimeFlag.setWantConnected(applicationContext, false)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                cancelTaskRemovalRecovery()
                // The user asked for the tunnel to go down: a later system restart
                // of this service must not bring it back.
                RuntimeFlag.setWantConnected(applicationContext, false)
                // STRICT KILL SWITCH (1.2.4): a manual disconnect must not
                // open a leak window. With strict mode on, the first
                // disconnect engages lockdown instead; disconnecting FROM
                // lockdown lifts it.
                //
                // 1.5.1: lockdown ONLY when the notification above actually posted.
                // enterLockdown() keeps this service alive indefinitely on a
                // blackhole TUN, which needs a confirmed foreground promotion just
                // as much as a real session does (see the comment on
                // promoteToForeground). Without one, staying alive is a guaranteed
                // delayed kill -- and losing the process while "in lockdown" tears
                // the blackhole TUN down too, which is the one thing strict mode
                // must never do. Falling back to a clean stopEverything() loses the
                // kill-switch guarantee for this disconnect, but a VPN interface
                // that closes itself on purpose is still safer than one the system
                // rips away mid-crash.
                // STALE-FLAG FIX: lastProfile is whatever was captured at the
                // last startTunnel() call, so a Strict Kill Switch toggle
                // flipped in Settings AFTER connecting never reached it -
                // only disk (ProfileStore) changed. AetherController.disconnect()
                // now rides the UI's live ConnectionProfile along on this same
                // Intent; decode it when present and let it win over the stale
                // in-memory copy so this check always sees what the switch is
                // set to RIGHT NOW. Falls back to lastProfile (old behavior)
                // when no live profile was sent, e.g. a system restart.
                val liveProfile = intent.getStringExtra(EXTRA_PROFILE)?.let { ProfileCodec.decode(it) }
                val last = liveProfile ?: lastProfile
                when {
                    lockdownTunActive -> stopEverything(startId)
                    last != null && last.strictKillSwitch && foregroundOk -> enterLockdown(last)
                    else -> {
                        if (last != null && last.strictKillSwitch && !foregroundOk) {
                            DiagnosticsLog.e(
                                TAG,
                                "Skipping kill-switch lockdown: the foreground notification did not " +
                                    "post, so staying alive would only be killed later anyway.",
                            )
                        }
                        stopEverything(startId)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_RESTORE_AFTER_TASK_REMOVED -> {
                if (!RuntimeFlag.wantConnected(applicationContext)) {
                    cancelTaskRemovalRecovery()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                // This branch is only reached when the PHONE allowed the app to
                // start itself from the background, which is exactly what the
                // MIUI/HyperOS "Autostart" switch controls - real evidence that
                // the permission is on, so Settings can stop asking for it (see
                // OemBackground.needsAutostartStep).
                OemBackground.markAutostartConfirmed(applicationContext)
                // The chain can land on a session that is perfectly healthy: the
                // swipe arms it, and when MIUI does NOT kill this process the first
                // alarm still fires 1.5 s later, on the very service it was armed
                // from. Dialling again from there is what made a swipe look like
                // "it reconnects from scratch" (a second engine on top of a live
                // tunnel, or a teardown followed by a fresh one), and re-arming an
                // ATTEMPT here spent the retry budget on a session that was never
                // lost. Leave a live session completely alone.
                if (sessionIsRunning()) {
                    DiagnosticsLog.i(
                        TAG,
                        "Task-swipe recovery alarm fired while a session is already up or " +
                            "starting; leaving it alone (watchdog re-armed, no attempt spent).",
                    )
                    // A session that is still COMING UP is watched again: a kill
                    // inside those seconds would otherwise leave nothing armed.
                    // A session that is already Connected only needs the cheap
                    // watchdog - without it a later OEM kill (the cleaner that
                    // runs minutes after the swipe) would have nothing armed and
                    // the tunnel would stay down until the app was opened.
                    if (AetherController.state.value !is ConnectionState.Connected) {
                        scheduleTaskRemovalRecovery()
                    } else {
                        armTaskRemovalRecovery(TASK_REMOVAL_WATCHDOG_DELAY_MS, attempt = 0)
                    }
                    return START_STICKY
                }
                DiagnosticsLog.w(TAG, "OEM task-swipe recovery alarm fired; restoring the saved VPN session.")
                scope.launch {
                    val saved = runCatching {
                        ProfileStore(applicationContext).profile.first()
                    }.getOrNull()
                    if (saved != null && RuntimeFlag.wantConnected(applicationContext)) {
                        // Arm the NEXT attempt BEFORE dialling: MIUI can kill this
                        // fresh process again while the tunnel is still coming up,
                        // and nothing else would ever restart it. The alarm is
                        // cancelled the moment the session reports Connected.
                        scheduleTaskRemovalRecovery()
                        startTunnel(saved)
                    } else {
                        cancelTaskRemovalRecovery()
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
                return START_STICKY
            }
            ACTION_SYNC_STATE -> {
                // The screen just opened and asked which of the two is right: what
                // it remembered, or what is actually running (see
                // AetherController.syncState). This is the one place that can answer.
                if (sessionIsRunning()) {
                    republishLiveState()
                    return START_STICKY
                }
                if (!RuntimeFlag.wantConnected(applicationContext)) {
                    // Nothing is running and the user does not want it to be.
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                // The tunnel really is gone although the user still wants it (an
                // OEM kill that took the engine down with the process). The stale
                // notification may still claim "connected": restore now, while
                // the screen is in the foreground, instead of leaving that lie up.
                DiagnosticsLog.w(TAG, "State sync found no live session; restoring the saved VPN session.")
                scope.launch {
                    val saved = runCatching {
                        ProfileStore(applicationContext).profile.first()
                    }.getOrNull()
                    if (saved != null && RuntimeFlag.wantConnected(applicationContext)) {
                        scheduleTaskRemovalRecovery()
                        startTunnel(saved)
                    } else {
                        cancelTaskRemovalRecovery()
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
                return START_STICKY
            }
            else -> {
                // TAMPER BLOCK: the tile, widget and boot paths reach the service
                // without going through MainActivity, so the signature is checked
                // here too. A copy not signed with the official key never connects.
                if (studio.cluvex.aether.core.SignerIdentity.isBlocked(applicationContext)) {
                    AetherController.setState(
                        ConnectionState.Error(getString(R.string.tamper_short)),
                    )
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (isSystemStart) {
                    // The system restarted this service after destroying it (a swipe
                    // in the recent-apps list on some phones, memory pressure). It
                    // comes back with no intent - or, from some callers, with an
                    // Intent whose action is null - so the old code connected with a
                    // DEFAULT profile. Every real connect carries ACTION_CONNECT
                    // (AetherController.connect), which is what makes this safe: a
                    // bare start can never be mistaken for one, so it can never dial
                    // an empty profile over a live tunnel again. Bring the tunnel
                    // back with the user's saved settings, but only if they had it on.
                    if (!RuntimeFlag.wantConnected(applicationContext)) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    // A no-intent start also arrives while THIS process is serving
                    // a live session: the keep-alive start in [onTaskRemoved], or a
                    // redelivered START_STICKY. Reconnecting on top of a running
                    // tunnel would tear it down and dial a new one - the "it came
                    // back from scratch" report. Nothing to restore if it is up.
                    if (sessionIsRunning()) {
                        DiagnosticsLog.i(
                            TAG,
                            "Service started without an intent while a session is live; nothing to restore.",
                        )
                        // ... but the SCREEN may not know that. A restarted
                        // process starts at Idle, so opening the app over a
                        // live tunnel would show "not connected" while the
                        // network is up. Publish what this service can prove.
                        republishLiveState()
                        return START_STICKY
                    }
                    DiagnosticsLog.i(TAG, "Service restarted by the system - reconnecting with the saved settings.")
                    scope.launch {
                        val saved = runCatching {
                            ProfileStore(applicationContext).profile.first()
                        }.getOrNull()
                        if (saved != null) {
                            // Same watchdog as the alarm path: a system restart is
                            // often an OEM kill, and an OEM that killed us once can
                            // do it again before the tunnel is up.
                            scheduleTaskRemovalRecovery()
                            startTunnel(saved)
                        } else {
                            stopForegroundCompat()
                            stopSelf()
                        }
                    }
                    return START_STICKY
                }
                val profile = ProfileCodec.decode(intent.getStringExtra(EXTRA_PROFILE))
                failoverAttempts = 0
                // A real connect (button, tile, widget, AI page): the retry budget
                // of any earlier outage starts over.
                RuntimeFlag.resetRecoveryAttempts(applicationContext)
                // 1.9 FIELD FIX (slow gateway): the shipped engine binary is the
                // official build and does not carry the quick-reconnect RTT budget
                // patch, so AETHER_QUICK_RECONNECT_MAX_*_MS is ignored by it and a
                // cached gateway would be reused no matter how slow it is. Drop
                // the cache on every user-initiated connect so the race/scan picks
                // the fastest edge instead of inheriting a slow one.
                runCatching { IdentityVault.forgetGateways(filesDir) }
                startTunnel(profile)
            }
        }
        return START_STICKY
    }

    /**
     * Answers the current start request with [startForeground], swallowing any
     * failure.
     *
     * Idempotent by design: calling it when the service is already foreground just
     * refreshes the notification, which is exactly what a repeat start request
     * needs. Also used by [AetherApp]'s crash handler as a last-ditch rescue.
     */
    fun promoteToForeground(text: String): Boolean {
        lastNotifText = text
        try {
            startForeground(NOTIF_ID, buildNotification(text))
            foregroundActive = true
        } catch (t: Throwable) {
            // Anything here (a denied notification channel, an OEM restriction, a
            // start-not-allowed on Android 12+) must not turn into a second crash
            // on top of the first problem -- so this never rethrows.
            //
            // BUT swallowing it is not enough on its own (1.5.1 crash fix): when
            // startForeground() is refused -- most commonly
            // ForegroundServiceStartNotAllowedException, thrown when the OS decides
            // this call did not happen from an eligible foreground/recent-interaction
            // state (exactly what the AI "Apply and reconnect now" flow can hit: it
            // calls connect() from a coroutine after awaiting up to 45s for the
            // disconnect to finish, by which point the app may no longer be in an
            // exempt state) -- the start request the framework is tracking is STILL
            // unanswered. If the caller just carries on as if nothing happened, the
            // engine runs for up to 10 more seconds and the framework then kills the
            // process with ForegroundServiceDidNotStartInTimeException anyway - a
            // worse, delayed crash instead of this one being handled immediately.
            // Callers MUST check the return value and stop themselves instead of
            // proceeding when it is false.
            DiagnosticsLog.e(TAG, "startForeground failed: ${t.javaClass.simpleName}: ${t.message}")
            foregroundActive = false
        }
        return foregroundActive
    }

    /**
     * Puts the Zero Trust secrets back on the profile the Intent delivered.
     *
     * They are the two values [ProfileCodec] deliberately does not carry: an
     * organization credential must not travel inside an Intent extra. The
     * service reads them straight from the hardware-backed store instead, which
     * is also what makes the Zero Trust section work at all - before 1.2.7 the
     * enrolment fields never reached the engine in any form.
     */
    private fun hydrateSecrets(profile: ConnectionProfile): ConnectionProfile {
        if (profile.teamAuth == TeamAuth.OFF) return profile
        val secrets = SecretStore(applicationContext)
        return profile.copy(
            accessClientSecret = secrets.read(SecretStore.ACCESS_SECRET),
            accessToken = secrets.read(SecretStore.ACCESS_TOKEN),
            accessSignInToken = signInTokenFor(profile),
        )
    }

    /**
     * 1.4.0-r9 (issue #12): the token from "Sign in" under Settings -> Zero Trust,
     * or "" when this connect must not use one.
     *
     * Read here, by the service, from the sealed store - never from the Intent -
     * for the same reason as the two secrets above. [TeamSignInHandoff] makes the
     * decision (the Settings screen asks it the same question, so what the screen
     * promised is what happens); this only acts on it and says so in the log,
     * without the token.
     *
     * "" is always safe: the e-mail method then does exactly what it did before a
     * sign-in existed, i.e. the engine mails a code during the connect and
     * [studio.cluvex.aether.core.LoginCodePrompt] asks for it.
     */
    private fun signInTokenFor(profile: ConnectionProfile): String {
        if (profile.teamAuth != TeamAuth.EMAIL || !profile.hasTeam) return ""
        val store = TeamSignInStore(applicationContext)
        val decision = TeamSignInHandoff.decide(
            record = store.load(),
            rawTeam = profile.team,
            rawEmail = profile.accessEmail,
            isEnrolled = { team -> TeamMembership.isEnrolled(filesDir, team) },
        )
        return when (decision) {
            is TeamSignInHandoff.Decision.Use -> {
                DiagnosticsLog.i(
                    ZT_TAG,
                    "Using the sign-in made in Settings for team ${decision.record.team} " +
                        "(${decision.record.email}); no code will be asked for during this connect.",
                )
                decision.token
            }
            TeamSignInHandoff.Decision.NoSignIn -> ""
            TeamSignInHandoff.Decision.OtherProfile -> {
                DiagnosticsLog.w(
                    ZT_TAG,
                    "The saved Zero Trust sign-in is for another team or address and is not used; " +
                        "a code will be asked for during the connect.",
                )
                ""
            }
            TeamSignInHandoff.Decision.AlreadyEnrolled -> {
                store.clear()
                DiagnosticsLog.i(
                    ZT_TAG,
                    "This device is already enrolled in this team, so the saved sign-in is no " +
                        "longer needed and was removed.",
                )
                ""
            }
            TeamSignInHandoff.Decision.Unusable -> {
                store.clear()
                DiagnosticsLog.w(
                    ZT_TAG,
                    "The saved Zero Trust sign-in has expired and was removed; a code will be " +
                        "asked for during the connect. Sign in again in Settings to avoid that.",
                )
                ""
            }
        }
    }

    private fun startTunnel(rawProfile: ConnectionProfile) {
        val profile = hydrateSecrets(rawProfile)
        lastProfile = profile
        RuntimeFlag.setWantConnected(applicationContext, true)
        // 1.2.2 PROTOCOL-SWITCH FIX: this used to bail out silently whenever a
        // previous run coroutine was still winding down ("if active, return"),
        // so a connect tapped right after a disconnect — or right after
        // switching protocol — was simply DROPPED. The user then waited,
        // tapped again, and the app looked like it took forever to start.
        // Now the new session takes ownership: it waits for the old one to
        // finish, tears its natives down, and only then launches the engine.
        val previousRun = runJob
        val previousStop = stopJob
        runJob = scope.launch {
            if (previousRun != null) {
                // Same ordering rule as the disconnect path: cancel, kill the
                // natives (which unblocks the old session immediately), and
                // only then wait for it to finish. Joining first would stall
                // the new connect for as long as the old session's engine wait
                // still had to run.
                previousRun.cancel()
                cleanupNativeOnly()
                stopCustom()
                previousRun.join()
            }
            previousStop?.join()
            try {
                connectFlow(profile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attemptCustomFailover(e)) return@launch
                // 1.8.0 (#151): this attempt did not carry. The next launch uses
                // the next name of the list.
                runCatching { MasqueSniRotation.failed(lastProfile?.masqueSni) }
                // A connect that failed for good is not a tunnel the user still
                // wants: do not let a system restart retry it by itself.
                RuntimeFlag.setWantConnected(applicationContext, false)
                AetherController.setState(
                    ConnectionState.Error(e.message ?: getString(R.string.state_error)),
                )
                updateNotification(getString(R.string.state_error))
                cleanupNativeOnly()
                stopCustom()
            }
        }
    }

    /**
     * Automatic failover (1.8.0): when a custom-config connect fails for good and
     * auto-select is on, try the next-best config instead of reporting an error.
     * Capped at [MAX_FAILOVERS] extra tries per user-initiated connect ([failoverAttempts]
     * is reset in onStartCommand) so a run of genuinely broken configs still ends in a
     * normal error instead of looping forever.
     *
     * Returns true when another attempt was started - the caller must not also report
     * an error for this failure when that happens.
     */
    private fun attemptCustomFailover(e: Exception): Boolean {
        val failed = CustomConfigStore.state.value.selection?.config ?: return false
        if (!CustomConfigStore.state.value.autoSelect) return false
        if (failoverAttempts >= MAX_FAILOVERS) return false
        CustomConfigStore.markFailed(failed.id)
        val before = CustomConfigStore.state.value.activeId
        CustomConfigStore.promoteBest(applicationContext)
        val after = CustomConfigStore.state.value.activeId
        if (after == null || after == before) return false
        failoverAttempts++
        DiagnosticsLog.w(
            TAG,
            "\"${failed.name}\" failed (${e.message}) - auto-select is trying the next config " +
                "($failoverAttempts/$MAX_FAILOVERS).",
        )
        val profile = lastProfile ?: return false
        startTunnel(profile)
        return true
    }

    private suspend fun connectFlow(profile: ConnectionProfile) {
        DiagnosticsLog.clear()
        // 1.3.1, issues #27 and #52: decide this session's loopback ports BEFORE
        // anything reads them. The preferred numbers when they are free, which is
        // every normal install; the next free ones when another Aether instance in
        // a different Android profile already holds them. After DiagnosticsLog.clear
        // so the chosen set is recorded in THIS session's log, and before
        // resetChecks below, which asks for the exposed port.
        PortLease.acquire()
        // 1.8.0 (#151): build the MASQUE server-name order for this network
        // (chatgpt.com first). Never throws and never takes longer than a few
        // seconds; WireGuard, Tor-only and Lantern ignore it.
        runCatching { MasqueSniRotation.prepare(this@AetherVpnService, profile) }
        // STALE-CIRCLES ROOT-CAUSE FIX: the self-test circles were only
        // reset inside Diagnostics.run(), which starts AFTER the engine has
        // launched AND finished its endpoint scan — so on a reconnect the
        // previous session's green circles sat on screen for the entire scan
        // and appeared to "reset late". Reset them the INSTANT a new connect
        // starts, so the panel always reflects the current attempt on time.
        // The circles must describe the port the FINISHED pipeline exposes: in a
        // chained session that is the second stage's listener, not the engine's.
        Diagnostics.resetChecks(SOCKS_HOST, effectiveSocksPort(profile))
        EngineMeta.reset()
        DiagnosticsLog.i(
            TAG,
            "Connect requested: backend=${profile.backend.pipelineLabel} " +
                "protocol=${profile.protocol} exit=${profile.exitRegion.ifBlank { "auto" }}",
        )

        // 1.5.0 CUSTOM CONFIGS. Only when the user switched a custom config on in
        // Settings -> Custom configs; otherwise customSelection is null, every
        // hook below is a no-op and the session runs exactly as it always has.
        val custom = runCatching { CustomConfigStore.selection(applicationContext) }.getOrNull()
        customSelection = custom
        CustomSession.set(null)
        if (custom != null) {
            connectCustom(profile, custom)
            return
        }
        // 1.8.0: Lantern and Lantern -> Psiphon. Lantern's own core runs as a
        // separate process and brings its own servers; no setting is needed.
        if (profile.backend.usesLantern) {
            connectLantern(profile)
            return
        }
        connectEngineFlow(profile)
    }

    /**
     * The engine part of every session: the six [TransportBackend] modes. This is
     * the body [connectFlow] always had; a custom chain runs it unchanged, with
     * the custom config in front of it (the engine's upstream) or behind its exit
     * (see [customExit]).
     */
    private suspend fun connectEngineFlow(profile: ConnectionProfile) {
        if (profile.backend.usesExternal) {
            connectExternal(profile)
            return
        }

        // The two modes whose device traffic leaves through Tor. They cannot take
        // the plain path below for one reason that is a property of the protocol
        // rather than of this app: Tor carries TCP only, and hev sends every UDP
        // flow - so every DNS query - as SOCKS5 UDP ASSOCIATE. See connectTor.
        if (profile.backend.needsTorFront) {
            connectTor(profile)
            return
        }

        // The reverse chain needs no front and no second stage: what it exposes on
        // the usual port is a full WARP tunnel that happens to have been dialled
        // through Tor, so it carries UDP and DNS like any other tunnel. It takes the
        // plain path below - only the connect budget and the transport differ, and
        // both of those are decided in connectAetherStage's plan.
        if (profile.backend.torMode == TorMode.REVERSE) {
            AetherController.setState(ConnectionState.Connecting)
            updateNotification(getString(R.string.state_tor_bootstrap))
        }

        val resolved: ConnectionProfile =
            if (profile.backend.torMode == TorMode.REVERSE) {
                // ------------------------------------------------------------------
                // Tor -> Aether NEVER CONNECTED, in 1.3.0 and 1.3.1. This is the fix.
                //
                // The comment above claims the budget and transport for the reverse
                // chain "are decided in connectAetherStage's plan" - and that plan
                // does contain exactly the right rung. But connectAetherStage is only
                // ever called from connectExternal, i.e. the CHAINED Psiphon path,
                // which this backend is not. With protocol=AUTO the reverse chain
                // therefore fell into connectSmartAuto below and got the ordinary
                // four-rung endpoint-scan ladder. The field log shows what that costs:
                //
                //   Strategy ladder for OPEN (4 steps)
                //   Attempt 1/4 -> WIREGUARD ... ranges[188.114.97.0/24, ...]
                //   [+] tor is ready; the tunnel goes out through 127.0.0.1:1820
                //   [*] scan mode=turbo candidates=896 ports=[443,500,1701,4500,...]
                //       concurrency=20 per_probe=6s budget=45s
                //   [+] dialling out through the socks5 proxy at 127.0.0.1:1820
                //   [-] scan deadline reached with no gateway
                //
                // Tor bootstrapped perfectly every time - 100%, "the way out is
                // open". What cannot work is the SCAN: 896 candidates across seven
                // ports, twenty at a time, in 45 seconds, with every probe a fresh
                // Tor circuit. Tor exit policies do not even permit most of those
                // ports, and the /24 ranges came from a DPI fingerprint measured on
                // the DIRECT path, so they say nothing about what a Tor exit can
                // reach. Three rungs, three bootstraps, no gateway, and the engine's
                // SOCKS5 port never opened.
                //
                // Through Tor there is nothing to scan for: the engine dials one
                // endpoint out through the SOCKS proxy. So this mode gets ONE
                // candidate on the only carrier core 2.0.0 accepts here - MASQUE over
                // HTTP/2, because Tor is TCP-only and WARP's WireGuard endpoints are
                // UDP-only - with a budget sized for a Tor bootstrap rather than for
                // an endpoint scan, and with the scan narrowed to the quickest mode
                // so the engine stops hunting and commits.
                //
                // Same rung connectAetherStage already builds; it just has to be
                // reachable from the unchained path too.
                AetherController.setState(ConnectionState.Connecting)
                updateNotification(getString(R.string.state_tor_bootstrap))
                runLadder(reversePlan(profile), getString(R.string.err_protocol_failed))
            } else if (profile.protocol == Protocol.AUTO) {
                // ONE automatic mode, two implementations, chosen by what the
                // backend allows. The race needs two engine processes with two
                // identity files and two ports of its own, which only the plain
                // Aether backend can give it - see SmartPlusPlan.eligible. Every
                // other backend gets the ladder, which is what it always got.
                //
                // 1.3.1-r4: this used to be a second entry in the protocol
                // selector ("Smart Plus"). It was removed because the split was
                // invisible where it mattered - the selector offered a mode that
                // silently behaved like Smart on every chained backend - and
                // because a hand-picked-protocol path was resolving AUTO_PLUS as
                // if it were a concrete protocol, which produced an engine command
                // line with no protocol flag at all and a chained session that
                // could not connect.
                if (SmartPlusPlan.eligible(profile)) {
                    connectSmartPlus(profile)
                } else {
                    connectSmartAuto(profile)
                }
            } else {
                // An explicitly chosen protocol keeps that protocol; the
                // engine still selects its own endpoint (see [directPlan]).
                AetherController.setState(ConnectionState.Launching)
                runLadder(directPlan(profile), getString(R.string.err_protocol_failed))
            }

        // Desktop-parity info row (1.2.4): publish the protocol that actually
        // won (Smart Auto resolves AUTO to a concrete protocol). The endpoint
        // arrives through EngineMeta's engine-log parser; for a pinned peer we
        // already know it here (no selection line is logged).
        EngineMeta.setProtocol(resolved.protocol.name)
        if (resolved.manualPeer.isNotBlank()) EngineMeta.setEndpoint(resolved.manualPeer)

        AetherController.setState(ConnectionState.Connected("$SOCKS_HOST:$SOCKS_PORT"))
        // 1.8.0 (#151): real traffic crossed - remember this name for this network.
        runCatching { MasqueSniRotation.verified(this@AetherVpnService, resolved.masqueSni) }
        updateNotification(getString(R.string.state_connected))
        DiagnosticsLog.i(TAG, "All checks passed — tunnel is ready.")

        superviseEngine(resolved)
    }

    /**
     * Drives a CHAINED session (`Aether -> Psiphon`), then reuses Aether's
     * existing TUN/hev path. The order is the whole point:
     *
     * ```
     *   stage 1  Aether engine     -> SOCKS5 127.0.0.1:1819   (no TUN yet!)
     *   stage 2  Psiphon           -> SOCKS5 127.0.0.1:1827, dialling via 1819
     *   front    PsiphonSocksFront -> SOCKS5 127.0.0.1:1825
     *   then     TUN + tun2socks   -> 1825                    (exit = Psiphon)
     * ```
     *
     * Stage 1 must NOT build the TUN, because stage 2 has to reach the engine
     * over loopback while the engine itself still reaches the internet over the
     * phone's real network. That works because the TUN, once built, excludes this
     * package (see [applyAppFilter]).
     *
     * The FRONT is what tun2socks is handed, never the transport's own listener:
     * the front is the only listener here that answers SOCKS5 `UDP ASSOCIATE`,
     * and without that the device resolves no names at all. The transport reports
     * its front's port from `start()`, so this method just follows it.
     *
     * There is no longer an unchained branch: the single-hop PSIPHON and TOR
     * backends were removed in 1.2.7 because they could not get their own first
     * hop past the networks this app exists for, and Tor was dropped altogether
     * in the same release, so Psiphon is the only external stage left.
     */
    private suspend fun connectExternal(profile: ConnectionProfile) {
        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        cleanupNativeOnly()

        // 1.4.0-r1: the engine's Psiphon needs a CA bundle and its embedded server
        // list on disk BEFORE stage 1 launches the engine that spawns it. See
        // PsiphonBootstrap for the field log this answers.
        withContext(Dispatchers.IO) { PsiphonBootstrap.prepare(this@AetherVpnService) }

        // A custom resolver list is NOT handed to the engine in this mode. Device
        // DNS is answered by the Psiphon front, so the only names the engine
        // resolves are Psiphon's own dials - and a list that does not answer from
        // inside the tunnel (a pasted "DNS shekan" block, a carrier resolver)
        // fails every one of them with `general SOCKS server failure`, which is
        // the "the chain never connects" report. See [ConnectionProfile.tunnelDns].
        if (profile.backend.usesWarp && profile.sanitizedDns().isNotEmpty()) {
            DiagnosticsLog.w(
                TAG,
                "Custom DNS is set but not used for ${profile.backend.pipelineLabel}: the engine " +
                    "keeps its own public resolvers, because only those can be reached from inside " +
                    "the tunnel and Psiphon's own dials depend on them.",
            )
        }

        val stageProfile: ConnectionProfile = connectAetherStage(profile)

        val transport = ExternalTransportFactory.create(this, profile) { engine?.isAlive() == true }
        externalTransport = transport

        // 1.4.0 smart routing (#66): in this mode the engine only ever sees
        // Psiphon's own server connections, so the block/direct rules - the
        // user's plus the built-in lists, direct ones dropped while sharing - are
        // applied by the Psiphon front, the one place the destination is visible.
        // Installed before the front starts; the front clears them on stop.
        val frontRoutes = withContext(Dispatchers.IO) {
            studio.cluvex.aether.core.SmartLists.frontRules(profile)
        }
        studio.cluvex.aether.transport.PsiphonSocksFront.setRoutes(frontRoutes)

        // Never let the new listener race a dying one. The single-hop path used
        // to skip this and Psiphon would silently bind a random port because
        // 1819 was still held by the previous session -- which the old
        // `check(port == SOCKS_PORT)` then turned into a hard failure.
        val wantedPort = effectiveSocksPort(profile)
        if (!PortProbe.awaitClosed(SOCKS_HOST, wantedPort, PORT_RELEASE_WAIT_MS)) {
            DiagnosticsLog.w(
                TAG,
                "Local port $wantedPort is still busy after ${PORT_RELEASE_WAIT_MS / 1000}s - starting anyway.",
            )
        }

        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        // The transport reports the port it ACTUALLY bound. Following it instead
        // of demanding one is what makes a chained session possible at all, and
        // it turns a port clash from a failed connection into a logged warning.
        val enginePort = try {
            transport.start()
        } catch (e: PsiphonRegionFallback) {
            // 1.4.0: the engine's Psiphon treats the exit country as a HARD
            // filter. Rebuild the chain once with an automatic exit instead of
            // leaving the user on "Connecting" (same promise as before 1.4.0).
            DiagnosticsLog.w(TAG, e.message ?: "Psiphon could not serve the chosen exit - retrying automatically.")
            runCatching { transport.stop() }
            externalTransport = null
            cleanupNativeOnly()
            connectExternal(profile.copy(exitRegion = ""))
            return
        }
        if (enginePort != wantedPort) {
            DiagnosticsLog.w(TAG, "${profile.backend.pipelineLabel} exposed SOCKS5 on $enginePort (expected $wantedPort).")
        }
        // 1.5.0: a `... -> Config` chain puts the custom config behind this exit.
        val port = customExit(enginePort)

        // 1.2.9-r3 (F-5): the LAN listeners authenticate remote clients, so the
        // credential has to be loaded BEFORE they bind. Synchronous on purpose -
        // one keystore-backed decrypt on a background coroutine - because the
        // bridge otherwise falls back to an ephemeral password the user cannot see.
        if (profile.lanShare) runCatching { ShareCredentials.ensure(this) }

        if (profile.proxyMode) {
            check(ShareBridge.startSync(localOnly = !profile.lanShare, upstreamPort = port)) {
                getString(R.string.err_proxy_ports)
            }
        } else {
            establishTun(profile)
            startTun2Socks(profile, port)
            if (profile.lanShare) ShareBridge.start(localOnly = false, upstreamPort = port)
        }

        AetherController.setState(ConnectionState.Verifying)
        updateNotification(getString(R.string.state_verifying))
        val diagPort = if (profile.proxyMode) ShareBridge.socksPort.value ?: port else port
        val healthy = runCatching {
            Diagnostics.run(port = diagPort, graceMs = Diagnostics.EXTERNAL_GRACE_MS)
        }.getOrDefault(false)
        check(healthy) { getString(R.string.err_selftest) }

        // 1.3.1-r2 LABEL FIX: the ENGINE's transport only, never the pipeline.
        //
        // This used to publish "WIREGUARD \u2192 PSIPHON" - the whole chain - because
        // before 1.3.1 the info row printed this value raw and had no other way to
        // say that a second hop existed. Since 1.3.1 the row asks
        // [TransportBackend.pipelineLabel] for the path and puts THIS value in the
        // brackets, so the old string produced
        // "Aether(WIREGUARD \u2192 PSIPHON) \u2192 Psiphon": the arrow and the exit named
        // twice, once inside the brackets where only the transport belongs.
        EngineMeta.setProtocol(stageProfile.protocol.name)
        // The latency badge must measure the port the WHOLE pipeline exposes. In a
        // chained session that is the front (stage 2's exit), not the engine's own
        // listener - probing 1819 there measured stage 1 alone and reported a
        // number that had nothing to do with what the user was browsing through.
        PingMonitor.setTunnelPort(port)
        // The warm probe session belongs to the OLD pipeline; a retarget or a
        // server rotation invalidates it. Dropping it here costs one dial and
        // stops the badge reporting a dead connection's timeout as latency.
        PingMonitor.reset()
        ConnectionQuality.reset()
        HandshakeSentinel.reset()
        AetherController.setState(ConnectionState.Connected("$SOCKS_HOST:$port"))
        updateNotification(getString(R.string.state_connected))
        DiagnosticsLog.i(
            TAG,
            "${profile.backend.pipelineLabel} tunnel ready, exit=${profile.exitRegion.ifBlank { "automatic" }}",
        )

        // Supervise BOTH hops. A chained session is only as alive as its weakest
        // stage, and a dead stage 1 would leave stage 2 holding a proxy that
        // cannot dial -- "connected" with nothing moving.
        //
        // 1.2.7 STABILITY: the transport is required to read dead on
        // TRANSPORT_DEAD_CONFIRMATIONS CONSECUTIVE checks before the session is
        // torn down. A single false reading used to be enough, and the external
        // stage briefly reports not-alive on purpose while it moves itself onto a
        // different exit server -- so the app tore a perfectly recoverable
        // session down mid-rotation and the user saw a sudden disconnect.
        // PsiphonTransport already masks its own rotation window; this is the
        // second, dumber net underneath it, and it costs one extra second of
        // patience in the case that really is dead.
        // 1.2.8 MEDIA-STALL FIX: liveness is not health. Everything above only
        // ever asked "is the Psiphon library still running?", and it always was
        // -- the stall the user reported (fine for a minute, then a video pins
        // the ping at ~2000 ms and the session carries nothing at all, while
        // both stages and every port stay up) is invisible to that question. So
        // a chained session now ALSO gets the end-to-end probe, aimed at the
        // pipeline's own listener, which is the exact path the user's traffic
        // takes. Two consecutive dead readings rebuild the session instead of
        // leaving the user to toggle the switch by hand.
        var transportDead = 0
        var pipelineDead = 0
        var nextPipelineProbe = SystemClock.elapsedRealtime() + PIPELINE_PROBE_INTERVAL_MS
        while (currentScopeActive() && engine?.isAlive() == true) {
            if (transport.isAlive()) {
                transportDead = 0
            } else if (++transportDead >= TRANSPORT_DEAD_CONFIRMATIONS) {
                break
            } else {
                DiagnosticsLog.i(
                    TAG,
                    "${profile.backend.pipelineLabel} stage 2 is not answering " +
                        "($transportDead/$TRANSPORT_DEAD_CONFIRMATIONS) - giving it a moment " +
                        "before rebuilding the session.",
                )
            }

            if (SystemClock.elapsedRealtime() >= nextPipelineProbe) {
                // Sampled on EVERY probe decision so the delta always covers the
                // interval since the last one, success or failure.
                val dataPathMoving = dataPathIsMoving()
                if (newConnectionsStarved()) {
                    // 1.8.3: see [newConnectionsStarved]. The chained path is
                    // rebuilt by leaving this loop; its caller already redials
                    // the whole chain with the existing retry/backoff rules.
                    DiagnosticsLog.w(
                        TAG,
                        "Handshake Sentinel: established " + profile.backend.pipelineLabel +
                            " flows are still moving but every NEW connection is failing - " +
                            "rebuilding the session.",
                    )
                    break
                }
                // QUALITY SUPERVISION (1.5.11), carried over from the solo WARP
                // watchdog's own copy of this exact check below: this chained
                // session's ConnectionQuality badge was only ever reset at
                // connect time and never updated again, so the UI's quality
                // indicator went stale the moment the tunnel came up. And
                // pipelineDead above only catches a pipeline that stopped
                // answering probes at all - not one that is up, answering, and
                // just consistently very slow, which never tripped a rebuild
                // for a chained session the way it already did for the solo
                // engine path. Same rule as there: only acts while the data
                // path is idle, so an active transfer's own queueing latency
                // is never mistaken for a dead route.
                val freshPing = PingMonitor.pingOnce(viaTunnel = true)
                if (freshPing) ConnectionQuality.record(PingMonitor.state.value)
                if (freshPing && !dataPathMoving && GuardianPrefs.isMonitoringEnabled(applicationContext)) {
                    val latency = PingMonitor.state.value.ms
                    if (latency >= QUALITY_BAD_LATENCY_MS) {
                        poorQualityCycles++
                        DiagnosticsLog.w(
                            TAG,
                            "Quality monitor: severe ${profile.backend.pipelineLabel} latency " +
                                "$latency ms ($poorQualityCycles/$QUALITY_BAD_CYCLES).",
                        )
                        if (poorQualityCycles >= QUALITY_BAD_CYCLES) {
                            poorQualityCycles = 0
                            if (GuardianPrefs.isQualityRecoveryEnabled(applicationContext)) {
                                DiagnosticsLog.w(
                                    TAG,
                                    "Connection Guardian: sustained critical latency; rebuilding " +
                                        "the ${profile.backend.pipelineLabel} session to recover the route.",
                                )
                                break
                            } else {
                                DiagnosticsLog.w(TAG, "Connection Guardian: critical latency detected; automatic quality recovery is disabled.")
                            }
                        }
                    } else if (latency >= 0L) {
                        if (poorQualityCycles > 0) {
                            DiagnosticsLog.i(TAG, "Quality monitor: ${profile.backend.pipelineLabel} latency recovered to $latency ms.")
                        }
                        poorQualityCycles = 0
                    }
                } else if (dataPathMoving) {
                    poorQualityCycles = 0
                }
                if (probeTunnelCycle(port)) {
                    if (pipelineDead > 0) {
                        DiagnosticsLog.i(
                            TAG,
                            "${profile.backend.pipelineLabel} is carrying traffic again.",
                        )
                    }
                    pipelineDead = 0
                    nextPipelineProbe = SystemClock.elapsedRealtime() + PIPELINE_PROBE_INTERVAL_MS
                } else if (dataPathMoving) {
                    // 1.2.8-r3: A PROBE IS AN OPINION, THE METER IS A FACT.
                    //
                    // The r2 log shows the old code tearing down a session that
                    // was moving hundreds of kilobytes (Psiphon's own
                    // TotalBytesTransferred: received 703150, sent 385706)
                    // because one probe destination timed out. A path carrying
                    // traffic is not wedged, by definition, so the verdict is
                    // now gated on the tunnel core's byte counters and a probe
                    // failure alone can never rebuild anything.
                    if (pipelineDead > 0) pipelineDead = 0
                    DiagnosticsLog.i(
                        TAG,
                        "${profile.backend.pipelineLabel} probe did not answer but the data " +
                            "path is still carrying traffic - not a wedge, leaving the session " +
                            "alone.",
                    )
                    nextPipelineProbe = SystemClock.elapsedRealtime() + PIPELINE_PROBE_INTERVAL_MS
                } else {
                    pipelineDead++
                    DiagnosticsLog.w(
                        TAG,
                        "${profile.backend.pipelineLabel} is up but carries nothing " +
                            "($pipelineDead/$PIPELINE_DEAD_CONFIRMATIONS).",
                    )
                    if (pipelineDead >= PIPELINE_DEAD_CONFIRMATIONS) {
                        DiagnosticsLog.w(TAG, "Rebuilding the session: the data path is wedged.")
                        break
                    }
                    // Re-check sooner while it looks broken.
                    nextPipelineProbe =
                        SystemClock.elapsedRealtime() + PIPELINE_PROBE_RETRY_MS
                }
            }

            delay(1_000L)
        }
        if (currentScopeActive()) {
            if (engine?.isAlive() != true) {
                throw IllegalStateException(getString(R.string.err_engine_died))
            }
            throw IllegalStateException("${profile.backend.pipelineLabel} transport stopped")
        }
    }

    /**
     * Drives a session whose exit is Tor: `Tor` and `Aether -> Tor`.
     *
     * ```
     *   Tor              engine --tor-only  -> SOCKS5 127.0.0.1:1819 IS Tor
     *   Aether -> Tor    engine --tor       -> 1819 stays WARP, Tor on 1820
     *   both             TorSocksFront      -> SOCKS5 127.0.0.1:1821
     *   then             TUN + tun2socks    -> 1821                 (exit = Tor)
     * ```
     *
     * The front is not optional and it is not a nicety. hev-socks5-tunnel carries
     * UDP over SOCKS5 `UDP ASSOCIATE`, a Tor proxy answers `CONNECT` only, and
     * every DNS query on Android is UDP - so handing tun2socks a Tor listener
     * directly produces a session that establishes, verifies, reports a Tor exit
     * and opens nothing at all. That is the failure the 1.2.7 Tor backend shipped,
     * and [TorSocksFront] is where it is answered.
     *
     * `Aether -> Tor` is the mode to use on a network that blocks Tor: the guards
     * are dialled through the tunnel, so the operator never sees Tor traffic and
     * the bootstrap runs at tunnel speed. Plain `Tor` has to reach the network by
     * itself and turns to bridges when it cannot (see [ConnectionProfile.torBridges]).
     */
    private suspend fun connectTor(profile: ConnectionProfile) {
        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        cleanupNativeOnly()

        val engineProfile = connectAetherStage(profile)

        // Where the engine put Tor. In --tor-only mode this is the engine's only
        // listener and the stage gate above already proved it carries TCP; with
        // Tor inside the tunnel it is a second listener that appears once Tor has
        // bootstrapped THROUGH the tunnel, which is why it is waited for
        // separately and with a budget measured in minutes rather than seconds.
        val torPort = profile.backend.torSocksPort
            ?: error("${profile.backend} has no Tor listener")
        if (torPort != SOCKS_PORT) {
            AetherController.setState(ConnectionState.Verifying)
            updateNotification(getString(R.string.state_tor_bootstrap))
            DiagnosticsLog.i(
                TAG,
                "Waiting for Tor on $SOCKS_HOST:$torPort - the first bootstrap downloads " +
                    "the directory and can take a few minutes.",
            )
            val up = PortProbe.awaitOpen(SOCKS_HOST, torPort, TOR_BOOTSTRAP_TIMEOUT_MS) {
                engine?.isAlive() == true
            }
            if (!up) {
                DiagnosticsLog.e(TAG, "Tor never opened its listener on $torPort.")
                throw IllegalStateException(getString(R.string.err_tor_bootstrap))
            }
            DiagnosticsLog.i(TAG, "Tor is up on $SOCKS_HOST:$torPort.")
        }

        if (!PortProbe.awaitClosed(SOCKS_HOST, TOR_FRONT_PORT, PORT_RELEASE_WAIT_MS)) {
            DiagnosticsLog.w(
                TAG,
                "Local port $TOR_FRONT_PORT is still busy after ${PORT_RELEASE_WAIT_MS / 1000}s - " +
                    "starting anyway.",
            )
        }
        // 1.5.0: a `... -> Config` chain puts the custom config behind this exit.
        val frontPort = customExit(TorSocksFront.start(TOR_FRONT_PORT, SOCKS_HOST, torPort))

        if (profile.lanShare) runCatching { ShareCredentials.ensure(this) }

        if (profile.proxyMode) {
            check(ShareBridge.startSync(localOnly = !profile.lanShare, upstreamPort = frontPort)) {
                getString(R.string.err_proxy_ports)
            }
        } else {
            establishTun(profile)
            startTun2Socks(profile, frontPort)
            if (profile.lanShare) ShareBridge.start(localOnly = false, upstreamPort = frontPort)
        }

        AetherController.setState(ConnectionState.Verifying)
        updateNotification(getString(R.string.state_verifying))
        val diagPort = if (profile.proxyMode) ShareBridge.socksPort.value ?: frontPort else frontPort
        // The same grace an external stage gets. A Tor circuit is built lazily per
        // stream, so the first request through a freshly bootstrapped Tor is slow
        // in a way that says nothing about whether the session works.
        val healthy = runCatching {
            Diagnostics.run(port = diagPort, graceMs = Diagnostics.EXTERNAL_GRACE_MS)
        }.getOrDefault(false)
        check(healthy) { getString(R.string.err_selftest) }

        // Same fix as in the external-chain path above: the transport alone.
        // `usesWarp` decides whether there is an Aether hop to name at all, and
        // [TransportBackend.pipelineLabel] already consults it - a `--tor-only`
        // mode renders as "Tor" / "Tor \u2192 Psiphon" with nothing in brackets, so
        // the value published here is simply unused there.
        EngineMeta.setProtocol(engineProfile.protocol.name)
        PingMonitor.setTunnelPort(frontPort)
        PingMonitor.reset()
        ConnectionQuality.reset()
        HandshakeSentinel.reset()
        AetherController.setState(ConnectionState.Connected("$SOCKS_HOST:$frontPort"))
        updateNotification(getString(R.string.state_connected))
        DiagnosticsLog.i(TAG, "${profile.backend.pipelineLabel} tunnel ready (exit = a Tor exit node).")
        TorSocksFront.dropSummary()?.let { DiagnosticsLog.i(TAG, it) }

        superviseEngine(engineProfile)
    }

    /**
     * Chained stage 1: run the Aether engine until its local SOCKS5 port is
     * genuinely carrying TCP, and stop there.
     *
     * Reuses the existing Smart Auto / hand-picked ladders unchanged, so a
     * chained session gets exactly the same DPI fingerprinting, protocol
     * hardening and retry behaviour as a plain Aether one. Returns the strategy
     * that won.
     */
    private suspend fun connectAetherStage(profile: ConnectionProfile): ConnectionProfile {
        DiagnosticsLog.i(
            TAG,
            "Stage 1 = engine on $SOCKS_HOST:$SOCKS_PORT" +
                (profile.backend.torMode?.let { " (Tor: $it)" } ?: "") +
                ", stage 2 = ${profile.backend.externalKind?.name ?: "TorSocksFront"} behind its " +
                "UDP-capable front on $SOCKS_HOST:${profile.backend.exposedSocksPort}",
        )
        // Stage 1 owns neither the TUN nor the share bridge: those belong to the
        // finished chain, and letting stage 1 build them would capture the
        // engine's own traffic and deadlock the tunnel inside itself.
        // Which engine mode stage 1 runs in. Overwriting this with plain AETHER -
        // which is what a chained Psiphon session needs - would strip `--tor` or
        // `--tor-only` from the engine's argv and silently produce a session with
        // no Tor in it at all, i.e. the right exit type replaced by the wrong one
        // with nothing in the log to say so.
        val stageBackend = when (profile.backend.torMode) {
            null -> TransportBackend.AETHER
            TorMode.CHAIN -> TransportBackend.AETHER_TOR
            TorMode.ONLY -> TransportBackend.TOR
            TorMode.REVERSE -> TransportBackend.TOR_AETHER
        }
        val stage = profile.copy(
            backend = stageBackend,
            proxyMode = false,
            lanShare = false,
            // 1.4.0-r5 zero-leak sharing: stage 1 is the engine the finished
            // chain's share traffic ultimately rides on, so when the session
            // shares to the LAN it must carry no direct (bypass) rules either.
            // (lanShare = false above would otherwise let toArgs() pass them.)
            //
            // 1.4.0 smart routing (#66 follow-up): in a Psiphon mode stage 1 only
            // ever carries Psiphon's own server connections - the user's rules are
            // applied by PsiphonSocksFront (see connectExternal). Handing them to
            // stage 1 as well could only misfire there: a direct rule covering a
            // Psiphon server address would send Psiphon out WITHOUT Aether, and a
            // block rule could cut Psiphon off. So in that mode stage 1 gets none
            // (the built-in lists are already withheld via enginePsiphon, see
            // SmartLists.engineRoutesFile). Tor modes keep them: there the engine
            // does see the device's destinations.
            routeBlock = if (profile.backend.usesExternal) "" else profile.routeBlock,
            routeDirect = if (profile.lanShare || profile.backend.usesExternal) "" else profile.routeDirect,
            // A chained session pays this hop's latency on every packet and then
            // again inside Psiphon's own hop, so the cached-endpoint budget is
            // tighter here than for a plain Aether session. See
            // ConnectionProfile.chainedStage.
            chainedStage = true,
            // 1.4.0: Psiphon runs inside the engine, so stage 1 is started with it.
            enginePsiphon = profile.backend.usesExternal,
        )
        val plan = when {
            // --tor-only brings up no tunnel, so there is no endpoint to scan, no
            // transport to obfuscate and nothing for a protocol ladder to try:
            // every rung would be the same engine invocation. One attempt, with a
            // budget sized for a Tor bootstrap instead of an endpoint scan.
            !stage.backend.usesWarp -> listOf(
                AutoCandidate(stage, torBudget(stage), "Tor \u00b7 direct or via bridges"),
            )
            // The reverse chain: one attempt, on the only transport it can use, with
            // a Tor-sized budget. A protocol ladder here would be actively harmful -
            // the engine refuses --wg and --gool in this mode, so the rungs that try
            // them would fail instantly and burn the budget Tor needs to bootstrap.
            stage.backend.torMode == TorMode.REVERSE -> listOf(
                AutoCandidate(
                    stage.copy(protocol = Protocol.MASQUE, masqueHttp2 = true),
                    torBudget(stage),
                    "MASQUE \u00b7 h2 \u00b7 through Tor",
                ),
            )
            stage.protocol == Protocol.AUTO -> {
                AetherController.setState(ConnectionState.Launching)
                updateNotification(getString(R.string.state_analyzing))
                SmartAuto.buildPlan(stage, SmartAuto.fingerprint(this))
            }
            else -> directPlan(stage)
        }
        val resolved = runLadder(plan, getString(R.string.err_protocol_failed), stageOnly = true)
        DiagnosticsLog.i(TAG, "Stage 1 up (${resolved.protocol.name}) - handing the exit to stage 2.")
        return resolved
    }

    /**
     * Time budget for one tor-fronted attempt: long enough for the engine's own
     * bridge fallback when bridges are permitted, the plain bootstrap budget when
     * they are not. Paired with the stall detector in [connectAttempt], which is
     * what keeps the long budget from turning into a long silence.
     */
    private fun torBudget(stage: ConnectionProfile): Long =
        if (stage.torBridges != TorBridges.OFF) TOR_BRIDGE_BUDGET_MS else TOR_BOOTSTRAP_TIMEOUT_MS

    /**
     * The one and only connect attempt for `Tor -> Aether` (`--tor-reverse`).
     *
     * Not a ladder, on purpose. See the long note at the call site in
     * [connectFlow] for the field log this answers; the short version is that the
     * endpoint SCAN is what fails in this mode, not Tor, and no number of rungs
     * fixes a scan that cannot work.
     *
     * Three things are pinned here:
     *
     *  * **MASQUE over HTTP/2.** The only carrier core 2.0.0 accepts in the reverse
     *    chain: Tor is TCP-only and WARP's WireGuard endpoints are UDP-only, so
     *    `--wg` and `--gool` are refused outright. The engine is spawned with
     *    `--masque` regardless of what the user picked; sending their WireGuard
     *    choice anyway is what made the log say `Attempt 1/4 -> WIREGUARD` while the
     *    command line said `--masque`.
     *  * **TURBO scan.** The shortest scan the engine has: 45 s, first answer
     *    wins, Cloudflare's known gateways (MASQUE_SEEDS) probed first, every probe
     *    carried over h2 through Tor. It is still a scan, not a single forced peer
     *    (r8: the old wording here said otherwise); what fixed the field log is the
     *    Tor-sized budget below and the engine waiting for Tor before it starts.
     *  * **No manual ranges.** `endpointMode` and `manualRange` are cleared. Those
     *    ranges come from a DPI fingerprint measured on the DIRECT path; what this
     *    phone can reach has no bearing on what a Tor exit can reach, and feeding
     *    them in is what narrowed the scan onto two /24s that the exit could not
     *    get to.
     *
     * The budget is [torBudget] - minutes, sized for a directory fetch and a circuit
     * build - because the 60 s scan timeout the ordinary ladder uses expires while
     * Tor is still bootstrapping.
     */
    private fun reversePlan(profile: ConnectionProfile): List<AutoCandidate> = listOf(
        AutoCandidate(
            profile.copy(
                protocol = Protocol.MASQUE,
                masqueHttp2 = true,
                scanMode = ScanMode.TURBO,
                endpointMode = EndpointMode.AUTO,
                manualRange = "",
            ),
            torBudget(profile),
            "MASQUE \u00b7 h2 \u00b7 through Tor",
        ),
    )

    /**
     * SMART PLUS: remember what worked here, and race what is left.
     *
     * The mode the protocol selector offers next to Smart. [SmartPlusPlan] decides
     * WHAT to try; this decides HOW, and the two design rules that matter are both
     * about not disturbing anything that already works:
     *
     * **1. A race only SELECTS a strategy; it never becomes the session.** Each
     * lane brings up a throwaway engine on a port of its own, proves it carries
     * real outbound TCP, and is then killed - winner included. The session the user
     * ends up with is established afterwards by [connectAttempt], the same call
     * Smart and a hand-picked protocol go through, on the ordinary ports. So the
     * TUN, the LAN bridge, the self-test, the supervisor and the notification
     * behave identically in all three modes, and nothing in this method can leave
     * the app in a state the other modes do not already handle.
     *
     * The cost of that decision is one extra engine start for the winner. It is
     * small in practice and by construction: the winning engine saved its gateway
     * to the engine's own `lastconn` file while it was proving itself, so the
     * confirming connect takes the cached path (`[+] cached gateway ... still
     * works; skipping scan`) rather than scanning again.
     *
     * **2. It can be slower than Smart, never worse.** If the race finds nothing,
     * this hands over to the Smart ladder instead of failing. Smart Plus can
     * therefore only ever add outcomes, which is what makes it safe to put a new
     * button next to Smart for it.
     */
    private suspend fun connectSmartPlus(userProfile: ConnectionProfile): ConnectionProfile {
        if (!SmartPlusPlan.eligible(userProfile)) {
            DiagnosticsLog.i(
                TAG,
                "Smart race is not available for this profile (" +
                    "endpoint=${userProfile.endpointMode}, backend=${userProfile.backend.name}, " +
                    "zero-trust=${userProfile.teamAuth.name}) - using the Smart ladder instead.",
            )
            return connectSmartAuto(userProfile)
        }

        AetherController.setState(ConnectionState.Launching)
        updateNotification(getString(R.string.state_analyzing))
        val fingerprint = SmartAuto.fingerprint(this)
        val networkKey = NetworkIdentity.key(this)
        val onMobileData = NetworkIdentity.onMobileData(this)
        // 1.7.0 (same version) SMART BRAIN: evidence of THIS network first; on a
        // network seen for the first time, what worked on the same operator.
        val operatorKey = DpiBrain.operatorKey(fingerprint.operatorName, fingerprint.iranSim)
        val networkMemory = SmartPlusMemory.recall(this, networkKey)
        val memory = networkMemory?.takeIf { it.isProvenAt(System.currentTimeMillis()) }
            ?: operatorKey?.let { SmartPlusMemory.recall(this, it) }?.takeIf { it.isProvenAt(System.currentTimeMillis()) }
                ?.let { op -> op.copy(failedAtMs = networkMemory?.failedAtMs.orEmpty()) }
            ?: networkMemory
        if (memory != null && memory !== networkMemory) {
            DiagnosticsLog.i(TAG, "Smart brain: new network of a known operator - starting with '${memory.tacticId}', which worked there.")
        }
        val brain = DpiBrain.Board(DpiBrain.initialKnowledge(fingerprint))
        val lanes = SmartPlusPlan.plan(
            dpi = fingerprint.dpiClass,
            onMobileData = onMobileData,
            memory = memory,
            nowMs = System.currentTimeMillis(),
            quicReachable = fingerprint.quicReachable,
            goolClassic = SmartPlusPlan.goolClassic(userProfile),
            preferTcp = fingerprint.iranSim,
        )
        DiagnosticsLog.i(
            TAG,
            "Smart on network $networkKey (${fingerprint.dpiClass}, " +
                "${if (onMobileData) "mobile data" else "local link"}, quic=${fingerprint.quicReachable}, " +
                "iranSim=${fingerprint.iranSim}): " +
                "fair race[" + lanes.joinToString(" | ") { lane ->
                    lane.tactics.joinToString(",") { it.id } + "@+${lane.startAfterMs / 1000}s"
                } + "]",
        )

        // 1.9 NOTE (ping), tried and REVERTED on the same day: narrowing the WARP
        // scan to the fastest ranges the fingerprint measured (8.6.112.0/24 was
        // 51 ms there) made the tunnel WORSE. Field log 2026-12-14 12:43:38 shows
        // 176-196 ms pings on that range, against 112-145 ms on the full scan. A
        // 51 ms TCP answer from the EDGE says nothing about the WARP EXIT behind
        // it: that range carried the session through a far exit ("via GYD, 303 ms
        // to cloudflare"). The full scan is therefore left alone.
        val ranked = runRace(userProfile, lanes, networkKey, brain)
        for ((index, tactic) in ranked.withIndex()) {
            currentCoroutineContext().ensureActive()
            DiagnosticsLog.i(
                TAG,
                "Smart: confirming ${tactic.id} as the session (choice ${index + 1}/${ranked.size}).",
            )
            updateNotification(getString(R.string.state_connecting))
            // The user's own scan mode for the session (the supervisor restarts it
            // with this profile); the lane's cached gateway makes the confirming
            // connect take the quick path.
            //
            // AETHER-APP-PATCH smart-plus-confirm-turbo (field log 2026-12-15):
            // ROOT CAUSE this fixes - BALANCED (the unconfigured default
            // `ConnectionProfile.scanMode`, see `Profile.kt`) is also what
            // `forgetGateways` below forces the confirming connect to scan with,
            // from scratch, every single Smart Plus connect. Its own strategy
            // (`WgScanMode::Balanced` in `wg_prober.rs`) is deliberately more
            // thorough than the race's lanes ever used - concurrency 8 instead of
            // turbo's 12, and critically `quiet_after_first: 12s`/`target_successes: 5`
            // instead of turbo's `0s`/`1`, so it keeps scanning for new, possibly
            // better endpoints long after the first good one answers. A field log
            // from this exact build measured that cost directly: the race itself
            // (turbo lanes) picked a winner in ~8s, then this confirming scan alone
            // ran for a further ~22s (candidates=2532, concurrency=8) before
            // finalizing - the dominant share of a ~33s total connect.
            //
            // The race already proved, under turbo's own parameters, that a turbo
            // scan on this network finds a gateway fast AND that it clears
            // turbo's RTT quality gate (`AETHER-APP-PATCH scan-rtt-quality-gate`,
            // `wg_prober.rs`/`prober.rs` - unconditional on every scan result,
            // regardless of mode, so this is not reintroducing the "no speed bar"
            // bug `forgetGateways` was written for). So when the user has not
            // deliberately asked for more assurance than the default - BALANCED is
            // that default, never a choice made for this specific connect -
            // the confirming scan uses TURBO instead: same "always do a genuine,
            // from-scratch scan" guarantee `forgetGateways` exists for, just with
            // the parameters the race itself already validated as fast enough on
            // this network, rather than the slower default nobody asked for here.
            // THOROUGH / STEALTH (verified) / IRONCLAD are left completely alone:
            // those can only be reached by the user explicitly choosing more
            // scrutiny than the default in Settings, and that choice is honoured
            // for Smart Plus exactly as it already was before this patch.
            val confirmScanMode = if (userProfile.scanMode == ScanMode.BALANCED) {
                ScanMode.TURBO
            } else {
                userProfile.scanMode
            }
            val profile = tactic.applyTo(userProfile).copy(scanMode = confirmScanMode)
            // 1.9 FIELD FIX (slow gateway): forget cached gateways again AFTER the
            // race, so the confirming connect scans instead of reusing the race's
            // (possibly slow) remembered endpoint.
            runCatching { IdentityVault.forgetGateways(filesDir) }
            val ok = runCatching {
                connectAttempt(profile, profile.connectTimeoutMs().coerceAtMost(CONFIRM_MAX_MS))
                true
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                DiagnosticsLog.w(
                    TAG,
                    "Smart: ${tactic.id} proved itself in the race but the session did not come up " +
                        "(${e.message}) - trying the next proven route.",
                )
                SmartPlusMemory.noteFailure(this, networkKey, tactic.id)
                cleanupNativeOnly()
                Diagnostics.resetChecks()
                false
            }
            if (ok) {
                SmartPlusMemory.remember(this, networkKey, tactic.id)
                operatorKey?.let { SmartPlusMemory.remember(this, it, tactic.id) }
                return profile
            }
        }

        DiagnosticsLog.w(
            TAG,
            "Smart: no route proved itself in the race (${brain.now.describe()}) - running the deep last-resort scan.",
        )
        return connectSmartAuto(userProfile, fingerprint, lastResortOnly = true, brain = brain)
    }

    /** A route that carried real traffic in the race, with the lane engine still holding it. */
    private data class ProvenRoute(
        val tactic: SmartPlusPlan.Tactic,
        val port: Int,
        val laneNumber: Int,
        val provenAfterMs: Long,
    )

    /**
     * Runs the lanes side by side and returns every route that carried traffic,
     * best first (empty if none did).
     *
     * ## Fairness
     *
     * Both lanes start at the same instant; every tactic has a fixed budget that
     * depends only on its weight (light / hardened / two-hop), never on its family.
     * The race does not end with the first answer: it runs on for
     * [SmartPlusPlan.QUALITY_WINDOW_MS] so that a slightly slower but better route
     * can still prove itself, and the proven routes are then measured one after
     * another under the same conditions.
     *
     * ## Why no lane is ever leaked
     *
     * A lane owns one [AetherProcess] and one port and kills its engine in
     * `finally` - on failure, on cancellation, and after a win (a proven lane holds
     * its engine only until the measurement is done). `coroutineScope` does not
     * return before every lane's `finally` has run, and [raceEngines] is swept
     * once more on the way out.
     */
    private suspend fun runRace(
        userProfile: ConnectionProfile,
        lanes: List<SmartPlusPlan.Lane>,
        networkKey: String,
        brain: DpiBrain.Board = DpiBrain.Board(),
    ): List<SmartPlusPlan.Tactic> {
        if (lanes.isEmpty()) return emptyList()
        val ports = PortLease.leaseRacePorts(lanes.size)
        if (ports.isEmpty()) {
            DiagnosticsLog.w(TAG, "Smart: no free local port for a lane - not racing.")
            return emptyList()
        }
        val running = lanes.take(ports.size)
        if (running.size < lanes.size) {
            DiagnosticsLog.w(
                TAG,
                "Smart: only ${ports.size} free local port(s), racing ${running.size} of ${lanes.size} lanes.",
            )
        }
        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_smart_plus_racing))

        val proven = java.util.Collections.synchronizedList(mutableListOf<ProvenRoute>())
        val searching = java.util.concurrent.atomic.AtomicInteger(running.size)
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            coroutineScope {
                val laneJobs = running.mapIndexed { index, lane ->
                    launch {
                        if (lane.startAfterMs > 0) delay(lane.startAfterMs)
                        runLane(userProfile, lane, ports[index], index + 1, startedAt, networkKey, searching, brain) {
                            proven += it
                        }
                    }
                }
                val ceiling = startedAt + SmartPlusPlan.RACE_CEILING_MS
                // Phase 1: until a route proves itself, or every lane is out of tactics.
                while (proven.isEmpty() && searching.get() > 0 && SystemClock.elapsedRealtime() < ceiling) {
                    delay(RACE_POLL_MS)
                }
                // Phase 2: the quality window - let the other lane prove a route too.
                if (proven.isNotEmpty() && searching.get() > 0) {
                    val windowEnd = minOf(SystemClock.elapsedRealtime() + SmartPlusPlan.QUALITY_WINDOW_MS, ceiling)
                    while (searching.get() > 0 && SystemClock.elapsedRealtime() < windowEnd) delay(RACE_POLL_MS)
                }
                val routes = synchronized(proven) { proven.toList() }
                // Lanes still searching are stopped NOW: they must not compete for
                // the link while the proven routes are measured.
                laneJobs.forEachIndexed { index, job ->
                    if (routes.none { it.laneNumber == index + 1 }) job.cancel()
                }
                if (routes.isEmpty() && SystemClock.elapsedRealtime() >= ceiling) {
                    DiagnosticsLog.w(TAG, "Smart: race ceiling reached with no route that carries traffic.")
                }
                val ranked = rankRoutes(routes)
                // Ends every lane, including the proven ones holding their engine;
                // coroutineScope then waits for their `finally` blocks.
                coroutineContext.cancelChildren()
                ranked
            }
        } finally {
            raceEngines.forEach { runCatching { it.stop() } }
            raceEngines.clear()
        }
    }

    /** Measures every proven route through its own lane port and ranks them. */
    private suspend fun rankRoutes(routes: List<ProvenRoute>): List<SmartPlusPlan.Tactic> {
        if (routes.size <= 1) {
            routes.firstOrNull()?.let {
                DiagnosticsLog.i(TAG, "Smart: ${it.tactic.id} is the only route that carries traffic here.")
            }
            return routes.map { it.tactic }
        }
        updateNotification(getString(R.string.state_smart_comparing))
        val measured = routes.map { route ->
            val quality = withContext(Dispatchers.IO) {
                runCatching {
                    studio.cluvex.aether.core.NetProbe.measureTunnelQuality(
                        SOCKS_HOST,
                        route.port,
                        SmartPlusPlan.MEASURE_MS,
                    )
                }.getOrNull()
            }
            DiagnosticsLog.i(
                TAG,
                "Smart: ${route.tactic.id} proved after ${route.provenAfterMs / 1000.0}s - " +
                    (quality?.let { q ->
                        "rtt=${q.rttMs}ms down=${q.downKbps}kbps up=${q.upKbps}kbps " +
                            "overhead=${route.tactic.overhead} score=" +
                            String.format(java.util.Locale.US, "%.0f", SmartPlusPlan.score(q, route.tactic.overhead))
                    } ?: "could not be measured"),
            )
            route.tactic to quality
        }
        val ranked = SmartPlusPlan.rank(measured)
        DiagnosticsLog.i(TAG, "Smart: ranking by latency, speed and overhead -> ${ranked.joinToString(" > ") { it.id }}")
        return ranked
    }

    /**
     * One lane: its tactics on one port, until one carries traffic or the lane runs
     * out. A proven tactic keeps its engine alive (for the measurement) until the
     * race cancels the lane.
     *
     * 1.7.0 (same version) SMART BRAIN: the order is no longer fixed. After every
     * failed tactic the engine's own output is diagnosed ([DpiBrain.diagnose]) and
     * what both lanes learned ([brain]) re-plans the rest of this lane
     * ([DpiBrain.adapt]): UDP carriers move behind TCP ones once UDP is known to
     * be dropped, TCP carriers get TLS fragmentation once TLS is interfered with,
     * a hopeless UDP rung is abandoned early, and a damaged identity is healed and
     * the same tactic retried once. A route counts as proven only when real data
     * crossed it ([LiveDataProof]), never on a bare SOCKS5 reply.
     */
    private suspend fun runLane(
        userProfile: ConnectionProfile,
        lane: SmartPlusPlan.Lane,
        port: Int,
        laneNumber: Int,
        startedAt: Long,
        networkKey: String,
        searching: java.util.concurrent.atomic.AtomicInteger,
        brain: DpiBrain.Board,
        onProven: (ProvenRoute) -> Unit,
    ) {
        var provenHere = false
        val queue = ArrayDeque(lane.tactics)
        val tried = mutableSetOf<String>()
        var healed = false
        var healNext = false
        try {
            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                if (healNext) {
                    healNext = false
                    IdentityVault.healCorrupt(filesDir)
                }
                // Re-plan what is left with everything learned so far (both lanes).
                val planned = DpiBrain.adapt(queue.toList(), brain.now)
                queue.clear()
                queue.addAll(planned)
                val tactic = queue.removeFirst()
                if (!tried.add(DpiBrain.signature(tactic))) continue
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                if (elapsed + tactic.budgetMs > SmartPlusPlan.RACE_CEILING_MS) {
                    DiagnosticsLog.d(TAG, "Smart lane $laneNumber: no room left for ${tactic.id}.")
                    break
                }
                val profile = studio.cluvex.aether.core.MasqueSniRotation.applyTo(
                    tactic.applyTo(userProfile, bindPort = port),
                )
                val laneSni = profile.masqueSni.takeIf { studio.cluvex.aether.core.MasqueSniRotation.relevant(profile) }
                DiagnosticsLog.i(TAG, "Smart lane $laneNumber on :$port -> ${tactic.label}" + (laneSni?.let { " sni=$it" } ?: ""))
                val engine = AetherProcess(applicationInfo.nativeLibraryDir, filesDir)
                raceEngines.add(engine)
                try {
                    engine.start(profile)
                    val t0 = SystemClock.elapsedRealtime()
                    var abandoned = false
                    val opened = PortProbe.awaitOpen(SOCKS_HOST, port, tactic.budgetMs) { engine.isAlive() }
                    val verdict: String? = if (!opened) {
                        if (engine.isAlive()) "never bound :$port" else "engine exited (${engine.fatalLine ?: "no reason given"})"
                    } else {
                        val left = (tactic.budgetMs - (SystemClock.elapsedRealtime() - t0)).coerceAtLeast(3_000L)
                        val outcome = EngineReadiness.await(
                            engine,
                            SOCKS_HOST,
                            port,
                            left,
                            "lane $laneNumber ${tactic.id}",
                            abort = {
                                DpiBrain.shouldAbandon(
                                    tactic,
                                    brain.now,
                                    SystemClock.elapsedRealtime() - t0,
                                    engine.isServing,
                                ).also { if (it) abandoned = true }
                            },
                        )
                        when (outcome) {
                            EngineReadiness.Outcome.READY -> {
                                // Serving is not carrying: prove that real data crosses it.
                                val proof = LiveDataProof.prove(
                                    SOCKS_HOST,
                                    port,
                                    LANE_TCP_GRACE_MS,
                                    alive = { engine.isAlive() },
                                    label = "lane $laneNumber ${tactic.id}",
                                    updateChecks = false,
                                )
                                if (proof.ok) null else "served SOCKS5 but carried no data"
                            }
                            EngineReadiness.Outcome.DIED -> "engine exited (${engine.fatalLine ?: "no reason given"})"
                            EngineReadiness.Outcome.TIMEOUT ->
                                if (abandoned) "abandoned early - UDP is dropped on this network"
                                else "no working gateway within ${tactic.budgetMs / 1000}s"
                        }
                    }
                    if (verdict != null) {
                        val died = !engine.isAlive()
                        val diagnosis = DpiBrain.diagnose(
                            engine.dpiSignals,
                            died,
                            SystemClock.elapsedRealtime() - t0,
                            DpiBrain.ridesUdp(tactic),
                            engine.fatalLine,
                        )
                        // An attempt the brain abandoned itself is not new evidence: counting
                        // it as another UDP strike would let one verdict reinforce itself.
                        val knowledge = if (abandoned) brain.now else brain.learn(diagnosis)
                        DiagnosticsLog.w(TAG, "Smart lane $laneNumber: ${tactic.id} - $verdict.")
                        studio.cluvex.aether.core.MasqueSniRotation.failed(laneSni)
                        DiagnosticsLog.i(TAG, "Smart brain: ${tactic.id} -> $diagnosis | ${knowledge.describe()}")
                        if (diagnosis == DpiBrain.Verdict.IDENTITY_DAMAGED && !healed) {
                            // Not the network's fault: heal the identity (after this
                            // engine is reaped, see `healNext`) and run the SAME tactic again.
                            healed = true
                            healNext = true
                            tried.remove(DpiBrain.signature(tactic))
                            queue.addFirst(tactic)
                            DiagnosticsLog.w(TAG, "Smart brain: the engine's identity is damaged - healing it and retrying ${tactic.id}.")
                        } else {
                            SmartPlusMemory.noteFailure(this, networkKey, tactic.id)
                        }
                        continue
                    }
                    val after = SystemClock.elapsedRealtime() - startedAt
                    DiagnosticsLog.i(TAG, "Smart lane $laneNumber: ${tactic.id} carries traffic after ${after / 1000.0}s.")
                    provenHere = true
                    studio.cluvex.aether.core.MasqueSniRotation.verified(this@AetherVpnService, laneSni)
                    searching.decrementAndGet()
                    onProven(ProvenRoute(tactic, port, laneNumber, after))
                    // Hold the engine for the measurement; the race cancels us.
                    kotlinx.coroutines.awaitCancellation()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DiagnosticsLog.w(TAG, "Smart lane $laneNumber: ${tactic.id} failed (${e.message}).")
                    SmartPlusMemory.noteFailure(this, networkKey, tactic.id)
                } finally {
                    runCatching { engine.stop() }
                    raceEngines.remove(engine)
                }
            }
            if (!provenHere) DiagnosticsLog.d(TAG, "Smart lane $laneNumber: out of tactics.")
        } finally {
            if (!provenHere) searching.decrementAndGet()
        }
    }

    /**
     * SOCKS5 port the finished pipeline exposes for [profile].
     *
     * For an external backend that is always the second stage's FRONT, because
     * every external backend is chained now and the front is the listener that
     * speaks UDP.
     */
    private fun effectiveSocksPort(profile: ConnectionProfile): Int =
        profile.backend.exposedSocksPort

    /**
     * SMART AUTO (root-cause rework of the broken Auto protocol): fingerprint
     * the network's DPI first (see [SmartAuto]), then walk an ordered ladder
     * of concrete strategies — protocol + obfuscation + the IP ranges that
     * actually answered on THIS network — until one passes the full 5-step
     * self-test. Returns the strategy that won so the supervisor restarts the
     * engine with the SAME working configuration.
     */
    private suspend fun connectSmartAuto(
        userProfile: ConnectionProfile,
        knownFingerprint: studio.cluvex.aether.core.NetworkFingerprint? = null,
        /** 1.7.0: after a fair race found nothing, only the deep full-range rungs are left to try. */
        lastResortOnly: Boolean = false,
        /** 1.7.0 (same version): what the Smart brain already learned (the race), or a fresh one. */
        brain: DpiBrain.Board? = null,
    ): ConnectionProfile {
        AetherController.setState(ConnectionState.Launching)
        updateNotification(getString(R.string.state_analyzing))
        val fingerprint = knownFingerprint ?: SmartAuto.fingerprint(this)
        val networkKey = NetworkIdentity.key(this)
        val operatorKey = DpiBrain.operatorKey(fingerprint.operatorName, fingerprint.iranSim)
        val now = System.currentTimeMillis()
        val networkMemory = SmartPlusMemory.recall(this, networkKey)
        val memory = networkMemory?.takeIf { it.isProvenAt(now) }
            ?: operatorKey?.let { SmartPlusMemory.recall(this, it) }?.takeIf { it.isProvenAt(now) }
            ?: networkMemory
        val board = brain ?: DpiBrain.Board(DpiBrain.initialKnowledge(fingerprint))
        val full = SmartAuto.buildPlan(
            userProfile,
            fingerprint,
            onMobileData = NetworkIdentity.onMobileData(this),
            memory = memory,
        )
        val base = if (lastResortOnly) full.filter { it.lastResort }.ifEmpty { full } else full
        // The serial ladder starts already adapted to what the race learned.
        val plan = DpiBrain.adaptLadder(base, board.now)
        val won = runLadder(plan, getString(R.string.err_auto_failed), brain = board)
        val wonId = lastLadderWinner?.tacticId ?: plan.firstOrNull { it.profile == won }?.tacticId
        wonId?.let { id ->
            SmartPlusMemory.remember(this, networkKey, id)
            operatorKey?.let { SmartPlusMemory.remember(this, it, id) }
        }
        return won
    }

    /** 1.7.0 (same version): the rung [runLadder] connected with (it may have been adapted on the way). */
    @Volatile
    private var lastLadderWinner: AutoCandidate? = null

    /**
     * Two-pass plan for a protocol the user picked by hand (MASQUE, WireGuard
     * or Gool).
     *
     * 1.2.2 "MASQUE hangs forever" FIX: a hand-picked protocol used to get ONE
     * attempt with the full scan budget of the selected scan mode — up to 150 s
     * on Balanced and 300 s on Thorough — with no second chance. On a network
     * where QUIC/UDP is throttled that means the user stares at "Connecting"
     * for minutes and then just fails, while Smart mode (which walks a ladder
     * of shorter, hardened attempts) connects in seconds. So the chosen
     * protocol now gets:
     *   1. a first pass exactly as configured, on a capped budget,
     *   2. (MASQUE over HTTP/3 only, 1.7.0) the same protocol over HTTP/2 - the
     *      TCP carrier that passes where QUIC is filtered, and
     *   3. the SAME protocol again with anti-DPI hardening (obfuscation on, plus
     *      HTTP/2 + TLS fragmentation for MASQUE) on the full budget. ECH is never
     *      forced (1.7.0): without a fetchable key it stops the engine at start.
     * The protocol the user chose is never swapped for another one.
     */
    private fun directPlan(profile: ConnectionProfile): List<AutoCandidate> {
        val fullBudget = profile.connectTimeoutMs()
        val hardenedNoize = if (profile.noize == Noize.OFF) Noize.FIREWALL else profile.noize
        val masque = profile.protocol == Protocol.MASQUE
        // 1.7.0 (Tehran field log, manual MASQUE): the anti-DPI pass used to turn ECH
        // on by itself. Where no ECH key can be fetched the engine refuses to start
        // ("ECH is on but there is no ECH key to offer ... stopping rather than send
        // the server name in the clear") and died 0.4 s into its 150 s budget, so
        // the "hardened" pass could never work. ECH stays exactly what the user set.
        val candidates = mutableListOf(
            AutoCandidate(
                profile,
                fullBudget.coerceAtMost(FIRST_PASS_MAX_MS),
                "${profile.protocol.name} · as configured",
            ),
        )
        if (masque && !profile.masqueHttp2) {
            // MASQUE over HTTP/2 (TCP): the carrier that passes where QUIC/UDP is
            // filtered - which is what made MASQUE work in Tehran when it worked.
            candidates += AutoCandidate(
                profile.copy(masqueHttp2 = true),
                fullBudget.coerceAtMost(QUICK_PASS_MAX_MS),
                "MASQUE · h2 (TCP carrier)",
            )
        }
        val hardened = profile.copy(
            noize = hardenedNoize,
            masqueHttp2 = profile.masqueHttp2 || masque,
            fragment = profile.fragment || masque,
        )
        candidates += AutoCandidate(
            hardened,
            fullBudget,
            "${profile.protocol.name} · noize=${hardenedNoize.name.lowercase()}" +
                (if (masque) " · h2 · fragment" else "") + " (anti-DPI pass)",
        )
        return candidates.distinctBy { it.profile }
    }

    /**
     * Walks a ladder of strategies until one comes up and passes the smart data
     * gate. Each failed rung is torn down before the next is tried.
     *
     * 1.7.0 (same version): with a [brain] the ladder is adaptive - every failed
     * rung is diagnosed from the engine's own output and the rungs still to come
     * are re-planned ([DpiBrain.adaptLadder]). Without one (a hand-picked protocol)
     * it still heals a damaged engine identity once and retries the same rung,
     * instead of failing every rung on the same broken file.
     */
    private suspend fun runLadder(
        plan: List<AutoCandidate>,
        failureMessage: String,
        /** Chained stage 1: bring the engine up as a proxy only, no TUN, no exit check. */
        stageOnly: Boolean = false,
        brain: DpiBrain.Board? = null,
    ): ConnectionProfile {
        var lastError: Exception? = null
        lastLadderWinner = null
        val queue = ArrayDeque(plan)
        val total = plan.size
        var index = 0
        var healed = false
        var lastFault: Pair<String, Protocol>? = null

        while (queue.isNotEmpty()) {
            // A cancelled session must not climb to the next rung: starting an
            // engine here is what left an unsupervised libaether.so running after
            // the user pressed Disconnect. See [probeOrFalse].
            currentCoroutineContext().ensureActive()
            val candidate = queue.removeFirst()
            index++
            DiagnosticsLog.i(TAG, "Attempt $index/${maxOf(total, index)} → ${candidate.label}")
            try {
                connectAttempt(candidate.profile, candidate.timeoutMs, stageOnly)
                DiagnosticsLog.i(TAG, "Connected using ${candidate.label}")
                lastLadderWinner = candidate
                return candidate.profile
            } catch (e: CancellationException) {
                // 1.6.0: the one exit that used to leave no trace at all. Field log
                // 2026-10-15 ended exactly like this - engine and Xray closed 75 s
                // in, inside a 180 s wait, with no verdict line.
                DiagnosticsLog.w(
                    TAG,
                    "Chain: ladder-cancelled candidate=$index/${maxOf(total, index)} " +
                        "label=${candidate.label} (cancelled from outside this attempt)",
                )
                throw e
            } catch (e: Exception) {
                lastError = e
                DiagnosticsLog.w(
                    TAG,
                    "Chain: ladder-fail candidate=$index/${maxOf(total, index)} " +
                        "label=${candidate.label} error=${e.message}",
                )
                // Read the failed engine's own account BEFORE it is cleaned up.
                val failed = engine
                val signals = failed?.dpiSignals ?: 0
                val fatal = failed?.fatalLine
                val died = failed?.isAlive() != true
                val aliveMs = failed?.let { SystemClock.elapsedRealtime() - it.startedAtMs } ?: 0L
                val diagnosis = DpiBrain.diagnose(signals, died, aliveMs, DpiBrain.ridesUdp(candidate.profile), fatal)
                DiagnosticsLog.w(
                    TAG,
                    "${candidate.label} failed (${e.message}) — moving to the next strategy.",
                )
                cleanupNativeOnly()
                Diagnostics.resetChecks()
                if (diagnosis == DpiBrain.Verdict.IDENTITY_DAMAGED && !healed) {
                    healed = true
                    IdentityVault.healCorrupt(filesDir)
                    DiagnosticsLog.w(TAG, "Smart brain: the engine's identity was damaged - healed, retrying the same strategy.")
                    queue.addFirst(candidate)
                    continue
                }
                val previousFault = lastFault
                if (diagnosis == DpiBrain.Verdict.ENGINE_FAULT && fatal != null && healed && previousFault != null &&
                    previousFault.first == fatal && previousFault.second != candidate.profile.protocol
                ) {
                    // The same start-up fault on two different strategies, after a
                    // heal: nothing on the network side can fix it, so stop here
                    // instead of failing every remaining rung the same way.
                    DiagnosticsLog.e(TAG, "Smart brain: the engine fails to start the same way on every strategy ($fatal).")
                    throw IllegalStateException(failureMessage, lastError)
                }
                if (diagnosis == DpiBrain.Verdict.ENGINE_FAULT && !healed) {
                    // A start-up fault can be a damaged identity the engine did not
                    // name; one heal costs nothing when everything is fine.
                    healed = IdentityVault.healCorrupt(filesDir) > 0 || healed
                }
                lastFault = if (diagnosis == DpiBrain.Verdict.ENGINE_FAULT && fatal != null) {
                    fatal to candidate.profile.protocol
                } else {
                    null
                }
                if (brain != null) {
                    val knowledge = brain.learn(diagnosis)
                    DiagnosticsLog.i(TAG, "Smart brain: ${candidate.label} -> $diagnosis | ${knowledge.describe()}")
                    val adapted = DpiBrain.adaptLadder(queue.toList(), knowledge)
                    queue.clear()
                    queue.addAll(adapted)
                }
            }
        }

        throw IllegalStateException(failureMessage, lastError)
    }

    /**
     * One full connect attempt with a CONCRETE protocol: launch engine, wait
     * for SOCKS5, bring up TUN/proxy, and gate on the 5-step self-test.
     * Throws on any failure; the caller decides whether to retry differently.
     */
    private suspend fun connectAttempt(
        profile: ConnectionProfile,
        timeoutMs: Long,
        stageOnly: Boolean = false,
    ) {
        AetherController.setState(ConnectionState.Launching)
        updateNotification(getString(R.string.state_launching))
        // 1.2.2 PROTOCOL-SWITCH FIX: never start an engine on top of a dying
        // one. Tear the previous natives down and wait for the local SOCKS5
        // port to be released first, otherwise the probe below can "see" the
        // old listener and the whole attempt is verified against a socket that
        // is about to disappear.
        // Leaving lockdown (if any): the blackhole TUN is torn down here.
        lockdownTunActive = false
        cleanupNativeOnly()
        if (!PortProbe.awaitClosed(SOCKS_HOST, SOCKS_PORT, PORT_RELEASE_WAIT_MS)) {
            DiagnosticsLog.w(
                TAG,
                "Local port $SOCKS_PORT is still busy after ${PORT_RELEASE_WAIT_MS / 1000}s — starting anyway.",
            )
        }
        DiagnosticsLog.i(TAG, "Launching engine (libaether.so)…")
        val launchedAt = SystemClock.elapsedRealtime()
        engine = AetherProcess(applicationInfo.nativeLibraryDir, filesDir).also { it.start(profile) }

        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        // Timeout comes from the caller: the profile's scan-mode budget for a
        // direct connect, or the per-candidate budget in the Smart Auto ladder.
        DiagnosticsLog.i(
            TAG,
            "Waiting for SOCKS5 on $SOCKS_HOST:$SOCKS_PORT… (scan=${profile.scanMode}, timeout=${timeoutMs / 1000}s)",
        )
        val opened = PortProbe.awaitOpen(SOCKS_HOST, SOCKS_PORT, timeoutMs) { engine?.isAlive() == true }
        if (!opened) {
            val engineDied = engine?.isAlive() != true
            if (engineDied) {
                DiagnosticsLog.e(TAG, "Engine exited before it opened the SOCKS5 port.")
                throw IllegalStateException(getString(R.string.err_engine_died))
            }
            DiagnosticsLog.e(TAG, "Engine still scanning after ${timeoutMs / 1000}s — SOCKS5 port never opened.")
            throw IllegalStateException(getString(R.string.err_engine_timeout))
        }
        DiagnosticsLog.i(TAG, "SOCKS5 port is up.")

        // 1.7.0 ROOT-CAUSE FIX: a bound port is NOT a ready engine. The engine
        // binds at start-up and serves only once a tunnel is validated, so wait
        // for it to really serve, for the rest of THIS attempt's budget, and end
        // at once if it exits. Tor-fronted stages keep their bootstrap-aware wait.
        if (profile.backend.torMode != TorMode.ONLY && profile.backend.torMode != TorMode.REVERSE) {
            val session = engine ?: throw IllegalStateException(getString(R.string.err_engine_died))
            val remaining = (timeoutMs - (SystemClock.elapsedRealtime() - launchedAt)).coerceAtLeast(MIN_SERVE_WAIT_MS)
            when (EngineReadiness.await(session, SOCKS_HOST, SOCKS_PORT, remaining, "engine")) {
                EngineReadiness.Outcome.READY ->
                    DiagnosticsLog.i(TAG, "Engine is serving SOCKS5 after ${SystemClock.elapsedRealtime() - launchedAt} ms.")
                EngineReadiness.Outcome.DIED -> {
                    val reason = session.fatalLine
                    DiagnosticsLog.e(TAG, "Engine exited before it could serve SOCKS5" + (reason?.let { ": $it" } ?: "."))
                    throw IllegalStateException(getString(R.string.err_engine_died))
                }
                EngineReadiness.Outcome.TIMEOUT ->
                    DiagnosticsLog.w(TAG, "Engine did not start serving within ${remaining / 1000}s - continuing to the stage check.")
            }
        }

        if (stageOnly) {
            // CHAINED STAGE 1. An open port is not a working proxy: the engine's
            // inner tunnel can still be building, and handing a half-ready proxy
            // to Psiphon makes stage 2 fail for a reason that looks like
            // stage 2's fault. Gate on real outbound TCP, then stop -- no TUN,
            // no DNS/geo lookup, because the exit belongs to stage 2.
            AetherController.setState(ConnectionState.Verifying)
            updateNotification(getString(R.string.state_verifying))
            // 1.3.0 FIELD FIX. When stage 1 IS Tor (`Tor`, `Tor -> Psiphon`, and
            // the reverse chain), the listener exists from the first millisecond
            // but cannot answer until the bootstrap has reached the network. The
            // handshake therefore gets the rest of THIS attempt's budget instead
            // of a single 4-second window -- the budget that was computed for the
            // bootstrap in the first place and that the open port used to skip
            // straight past.
            val torFronted = profile.backend.torMode.let {
                it == TorMode.ONLY || it == TorMode.REVERSE
            }
            // 1.7.4 FIELD FIX. "Every other stage keeps the old single-shot gate"
            // above was wrong: it assumed a non-Tor stage 1 answers the instant its
            // port is open. The native engine does not -- `run_wireguard_tunnel`
            // deliberately holds SOCKS5 closed until it has handshaked AND proven
            // the data plane end-to-end ("validating WireGuard tunnel ... before
            // exposing socks5", up to AETHER_WG_VALIDATE_SECS, 10s by default), and
            // on the RTTs this app actually sees that alone can run past the single
            // ~1.5s handshake attempt the old gate allowed. The port-open log line
            // fires the moment the listener exists, not the moment it is wired to a
            // live tunnel, so that single attempt was reading "not yet validated" as
            // "not SOCKS5" and discarding a strategy that would have come up a few
            // seconds later. Every stage now gets the rest of this attempt's budget,
            // the same way the Tor case always did; only the stall/abort behaviour
            // below stays Tor-specific, because there is no bootstrap ticker to read
            // for anything else.
            val handshakeGrace =
                (timeoutMs - (SystemClock.elapsedRealtime() - launchedAt)).coerceAtLeast(0L)
            // Waiting minutes is only acceptable while something is happening. A
            // bootstrap that stops moving is what a network filtering Tor looks
            // like, and the user gets told that instead of watching a spinner.
            // With bridges configured the engine has its own, slower fallback to
            // work through, so the app's patience for a silent gap grows too.
            val stallMs = if (profile.torBridges != TorBridges.OFF) {
                TOR_STALL_BRIDGED_MS
            } else {
                TOR_STALL_DIRECT_MS
            }
            val ticker = if (torFronted) {
                launchBootstrapTicker(profile.torBridges != TorBridges.OFF)
            } else {
                null
            }
            val stageOk = try {
                probeOrFalse {
                    Diagnostics.runProxyStage(
                        SOCKS_HOST,
                        SOCKS_PORT,
                        handshakeGraceMs = handshakeGrace,
                        alive = { engine?.isAlive() == true },
                        abort = { torFronted && TorBootstrap.stalled(stallMs) },
                    )
                }
            } finally {
                ticker?.cancel()
            }
            if (!stageOk) {
                DiagnosticsLog.e(TAG, "Stage 1 cannot open outbound connections - trying the next strategy.")
                throw IllegalStateException(stageFailureMessage(torFronted))
            }
            return
        }

        // 1.5.0: a `... -> Config` chain puts the custom config behind the
        // engine's listener; for every other session this is SOCKS_PORT itself.
        val exitPort = customExit(SOCKS_PORT)

        if (profile.proxyMode) {
            // Proxy mode: DON'T capture the whole device through a system TUN.
            // Instead expose the engine's SOCKS5 + an HTTP proxy so individual
            // apps (or the Wi-Fi proxy setting) can opt in. This is ideal when
            // only one app (e.g. Telegram) needs the tunnel. LAN exposure only
            // happens when the user explicitly turned sharing on.
            //
            // startSync is ground truth: in proxy mode these listeners ARE the
            // product, so a bind failure must fail the connection loudly
            // instead of claiming "Local proxy ready" over dead ports (the old
            // fire-and-forget start swallowed EADDRINUSE and still reported
            // 1080/8118 as ready — external apps then couldn't connect).
            if (profile.lanShare) runCatching { ShareCredentials.ensure(this) }
            val shareReady =
                ShareBridge.startSync(localOnly = !profile.lanShare, upstreamPort = exitPort)
            if (!shareReady) {
                DiagnosticsLog.e(TAG, "Proxy mode: the fixed local proxy ports could not be opened (see errors above).")
                throw IllegalStateException(getString(R.string.err_proxy_ports))
            }
            // Ports are FIXED (v2rayNG-style standard) — the same values are
            // shown as copyable rows under the Proxy-mode toggle in the UI.
            DiagnosticsLog.i(
                TAG,
                "Proxy mode: system TUN skipped. Local proxy ready — " +
                    "SOCKS5 127.0.0.1:${ShareBridge.SOCKS_SHARE_PORT}, HTTP 127.0.0.1:${ShareBridge.HTTP_SHARE_PORT}",
            )
        } else {
            establishTun(profile)
            startTun2Socks(profile, exitPort)
            // LAN sharing: if the user enabled it, expose the tunnel to other
            // devices on the same Wi-Fi/hotspot (HTTP + SOCKS5 bridge). Remote
            // clients must authenticate (1.2.9-r3, F-5), so load the credential
            // first.
            if (profile.lanShare) {
                runCatching { ShareCredentials.ensure(this) }
                ShareBridge.start(localOnly = false, upstreamPort = exitPort)
            }
        }

        // GATING FIX: the app used to report Connected the moment the TUN /
        // proxy was up while the 5-step self-test still ran in the background —
        // users saw "Connected" long before the tunnel could actually carry
        // traffic (and before the IP + flag appeared). The state is now held at
        // Verifying, and Connected is reported ONLY after all four checks pass,
        // so Connected == genuinely ready to browse.
        AetherController.setState(ConnectionState.Verifying)
        updateNotification(getString(R.string.state_verifying))
        DiagnosticsLog.i(
            TAG,
            if (profile.proxyMode) "Proxy started. Verifying end-to-end connectivity…"
            else "TUN + hev tunnel started. Verifying end-to-end connectivity…",
        )

        // In proxy mode, test THROUGH the shared SOCKS5 listener — the exact
        // endpoint external apps connect to — so a dead bridge can no longer
        // hide behind a passing engine-port (1819) self-test.
        val diagPort =
            if (profile.proxyMode) ShareBridge.socksPort.value ?: exitPort
            else exitPort
        val healthy = probeOrFalse { Diagnostics.run(port = diagPort) }
        if (!healthy) {
            DiagnosticsLog.e(TAG, "Self-test failed — refusing to report Connected.")
            throw IllegalStateException(getString(R.string.err_selftest))
        }

        // Informational only: report where the tunnel actually came out.
        // WARP edges are anycast, so the exit location is decided by the
        // engine's endpoint selection and the operator's routing, not by the
        // app. Nothing here can reject or override that choice.
        val exit = AetherController.ipInfo.value?.takeIf { it.viaTunnel }
        if (exit != null) {
            DiagnosticsLog.i(
                TAG,
                "Exit verified through the tunnel: ${exit.ip} (${exit.countryCode ?: "??"})",
            )
        }
    }

    /** Keeps the engine alive; retries with backoff if it dies. */
    private suspend fun superviseEngine(profile: ConnectionProfile) {
        var attempt = 0
        while (currentScopeActive()) {
            if (engine?.isAlive() == true) {
                attempt = 0
                // 1.2.2 CPU FIX: the supervisor used to wake up every 2 s for
                // the ENTIRE lifetime of the tunnel just to ask "is the engine
                // still alive?" — 1,800 wake-ups per hour of a healthy,
                // otherwise idle connection, each one preventing the CPU from
                // settling into a deep idle state and quietly draining the
                // battery. Instead we now BLOCK on the process itself: the OS
                // wakes us the instant the engine exits and never before, so a
                // healthy tunnel costs exactly zero polling.
                engine?.awaitExit(WATCHDOG_INTERVAL_MS)
                // STABILITY WATCHDOG (1.2.4, hardened): the engine process can
                // stay alive while its session silently dies -- the classic
                // "connected, but after a minute or two no site opens"
                // symptom. Probe end-to-end THROUGH the local SOCKS5 port and
                // restart the engine only on SUSTAINED failure; see
                // probeTunnelCycle() for why the bar is deliberately high.
                if (engine?.isAlive() == true) {
                    // Sample the real tunnel path on this existing watchdog wake-up.
                    // The result is informational; Guardian's separate recovery policy remains intact.
                    //
                    // BUG FIX: PingMonitor is shared with the UI's own refresh timer, and
                    // pingOnce() returns false (measuring nothing) when that refresh wins
                    // the race. Skip this cycle's quality bookkeeping entirely then -
                    // re-reading PingMonitor.state.value here would record the SAME old
                    // sample again, double-counting one bad reading toward
                    // poorQualityCycles across several cycles and triggering a restart
                    // the tunnel's actual quality never earned. See PingMonitor.pingOnce.
                    val freshPing = PingMonitor.pingOnce(viaTunnel = true)
                    if (freshPing) ConnectionQuality.record(PingMonitor.state.value)
                    val dataPathMoving = dataPathIsMoving()
                    if (newConnectionsStarved()) {
                        // 1.8.3: the one case the idle-only quality rule above
                        // cannot see - see [newConnectionsStarved]. Nothing is
                        // reset here: stop() takes the engine down and the loop
                        // below redials with the usual backoff.
                        probeFailures = 0
                        poorQualityCycles = 0
                        DiagnosticsLog.w(
                            TAG,
                            "Handshake Sentinel: existing flows are still moving but every " +
                                "NEW connection is failing - restarting the engine to get a " +
                                "working path back.",
                        )
                        engine?.stop()
                        continue
                    }
                    if (probeTunnelCycle()) {
                        probeFailures = 0
                        // Continuous quality supervision: sample the real tunnel
                        // path, not the device's direct network. A single spike is
                        // ignored; recovery is attempted only after sustained,
                        // extreme latency while the data path is idle. Restarting
                        // during active transfers would make congestion worse.
                        if (!freshPing) {
                            // No new sample this cycle (lost the race to the UI's own
                            // refresh) - PingMonitor.state.value is leftover from an
                            // earlier cycle. Leave poorQualityCycles untouched rather
                            // than counting that old reading again; see the BUG FIX
                            // note above.
                        } else if (!dataPathMoving && GuardianPrefs.isMonitoringEnabled(applicationContext)) {
                            val latency = PingMonitor.state.value.ms
                            if (latency >= QUALITY_BAD_LATENCY_MS) {
                                poorQualityCycles++
                                DiagnosticsLog.w(
                                    TAG,
                                    "Quality monitor: severe tunnel latency ${latency} ms " +
                                        "($poorQualityCycles/$QUALITY_BAD_CYCLES).",
                                )
                                if (poorQualityCycles >= QUALITY_BAD_CYCLES) {
                                    if (GuardianPrefs.isQualityRecoveryEnabled(applicationContext)) {
                                        DiagnosticsLog.w(
                                            TAG,
                                            "Connection Guardian: sustained critical latency; restarting the engine to recover the route.",
                                        )
                                        engine?.stop()
                                    } else {
                                        DiagnosticsLog.w(TAG, "Connection Guardian: critical latency detected; automatic quality recovery is disabled.")
                                    }
                                    poorQualityCycles = 0
                                }
                            } else if (latency >= 0L) {
                                if (poorQualityCycles > 0) {
                                    DiagnosticsLog.i(TAG, "Quality monitor: tunnel latency recovered to ${latency} ms.")
                                }
                                poorQualityCycles = 0
                            }
                        } else {
                            // Traffic is flowing: do not disrupt an active transfer
                            // just because its queue temporarily raises measured RTT.
                            poorQualityCycles = 0
                        }
                    } else if (dataPathMoving) {
                        // Same rule as the chained watchdog: see the comment
                        // there. A tunnel that is moving bytes is not dead, and
                        // restarting the engine under a live stream is exactly
                        // the "it disconnects and comes back over and over"
                        // symptom this watchdog was blamed for.
                        probeFailures = 0
                        DiagnosticsLog.i(
                            TAG,
                            "Watchdog: probe did not answer but the tunnel is still carrying " +
                                "traffic - leaving the engine alone.",
                        )
                    } else if (++probeFailures >= WATCHDOG_FAIL_CYCLES) {
                        DiagnosticsLog.w(
                            TAG,
                            "Watchdog: tunnel dead across $WATCHDOG_FAIL_CYCLES consecutive checks -- restarting the engine.",
                        )
                        probeFailures = 0
                        engine?.stop()
                    }
                }
                continue
            }

            if (attempt >= maxRetries(profile)) {
                // KILL SWITCH (1.2.4): instead of tearing the VPN down and
                // leaking direct, engage the blackhole lockdown.
                if (profile.killSwitch || profile.strictKillSwitch) {
                    enterLockdown(profile)
                    return
                }
                throw IllegalStateException(getString(R.string.err_engine_died))
            }
            val backoff = BACKOFF[attempt.coerceAtMost(BACKOFF.size - 1)]
            attempt++
            AetherController.setState(ConnectionState.Reconnecting(attempt, maxRetries(profile)))
            updateNotification(getString(R.string.state_reconnecting))
            delay(backoff)

            engine = AetherProcess(applicationInfo.nativeLibraryDir, filesDir).also { it.start(profile) }
            if (PortProbe.awaitOpen(SOCKS_HOST, SOCKS_PORT, profile.connectTimeoutMs()) { engine?.isAlive() == true }) {
                engine?.let {
                    EngineReadiness.await(
                        it,
                        SOCKS_HOST,
                        SOCKS_PORT,
                        MIN_SERVE_WAIT_MS,
                        "restarted engine",
                    )
                }
                // Same gate as the initial connect: never claim Connected after
                // a silent engine restart until traffic really flows again.
                AetherController.setState(ConnectionState.Verifying)
                updateNotification(getString(R.string.state_verifying))
                if (runCatching { Diagnostics.run() }.getOrDefault(false)) {
                    attempt = 0
                    AetherController.setState(ConnectionState.Connected("$SOCKS_HOST:$SOCKS_PORT"))
                    updateNotification(getString(R.string.state_connected))
                } else {
                    DiagnosticsLog.w(TAG, "Self-test failed after engine restart — retrying.")
                    engine?.stop()
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // 1.5.0 CUSTOM CONFIGS
    //
    // A custom config is run by a bundled Xray core (libxray.so) as a local
    // SOCKS5 listener. Three placements:
    //
    //   SOLO   xray (direct)                                  -> TUN
    //   FIRST  xray (direct)  <- engine --upstream xray       -> TUN  (Config -> ...)
    //   LAST   engine pipeline -> xray dialerProxy=engine     -> TUN  (... -> Config)
    //
    // Xray is a child process of this app, so - like the engine - it sits
    // outside the VPN (applyAppFilter excludes this package) and never loops
    // back into its own tunnel.
    // ------------------------------------------------------------------------

    private suspend fun connectCustom(profile: ConnectionProfile, selection: CustomSelection) {
        val cfg = selection.config
        val mode = selection.mode
        if (cfg.isExpired()) throw IllegalStateException(getString(R.string.cc_err_expired))
        if (cfg.mobileOnly && !onMobileData()) {
            throw IllegalStateException(getString(R.string.cc_err_mobile_only))
        }
        if (cfg.protocol == ConfigProtocol.HYSTERIA) {
            // Xray has no Hysteria outbound: its own client runs this one.
            connectHysteria(profile, selection)
            return
        }
        val runner = XrayProcess(applicationInfo.nativeLibraryDir, filesDir)
        if (!runner.available()) {
            DiagnosticsLog.e(TAG, XrayProcess.MISSING)
            throw IllegalStateException(getString(R.string.cc_err_no_core))
        }
        xray = runner
        CustomSession.set(CustomSession.Info(cfg.chainLabel, mode))
        DiagnosticsLog.i(
            TAG,
            "Custom config: ${cfg.protocol.short} (${cfg.format.name.lowercase()}) - chain " +
                mode.label(cfg.chainLabel),
        )
        val base = mode.base
        when (mode.placement) {
            ChainPlacement.SOLO -> connectCustomSolo(profile, runner, cfg)
            ChainPlacement.FIRST -> {
                AetherController.setState(ConnectionState.Connecting)
                updateNotification(getString(R.string.state_connecting))
                cleanupNativeOnly()
                val port = startXray(runner, cfg, dialVia = null)
                val reachable = probeOrFalse {
                    Diagnostics.runProxyStage(SOCKS_HOST, port, alive = { runner.isAlive() })
                }
                if (!reachable) {
                    DiagnosticsLog.e(TAG, "The custom config opens no outbound connection.")
                    throw IllegalStateException(getString(R.string.cc_err_unreachable))
                }
                DiagnosticsLog.i(TAG, "Custom config is up on $SOCKS_HOST:$port - the engine dials through it.")
                val chained = profile.copy(upstreamProxy = "socks5://$SOCKS_HOST:$port")
                if (base == null || base == ChainBase.PSIPHON) {
                    connectPsiphonOnly(chained)
                } else {
                    connectEngineFlow(chained.copy(backend = base.backend ?: TransportBackend.AETHER))
                }
            }
            ChainPlacement.LAST -> {
                if (base == null || base == ChainBase.PSIPHON) {
                    connectPsiphonOnly(profile)
                } else {
                    connectEngineFlow(profile.copy(backend = base.backend ?: TransportBackend.AETHER))
                }
            }
        }
    }

    /** The custom config alone: no engine at all. */
    private suspend fun connectCustomSolo(
        profile: ConnectionProfile,
        runner: XrayProcess,
        cfg: CustomConfig,
    ) {
        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        cleanupNativeOnly()
        lockdownTunActive = false
        val port = startXray(runner, cfg, dialVia = null)
        val reachable = probeOrFalse {
            Diagnostics.runProxyStage(SOCKS_HOST, port, alive = { runner.isAlive() })
        }
        if (!reachable) {
            DiagnosticsLog.e(TAG, "The custom config opens no outbound connection.")
            throw IllegalStateException(getString(R.string.cc_err_unreachable))
        }
        finishCustom(profile, port, graceMs = null) { runner.isAlive() }
    }

    /**
     * `Config -> Psiphon` and `Psiphon -> Config`: the engine as plain Psiphon
     * (`--psiphon-only`), behind the usual UDP-capable Psiphon front.
     */
    /** 1.8.0: Lantern's process in the two Lantern modes; null in every other session. */
    private var lantern: LanternProcess? = null

    /**
     * 1.8.0: LANTERN and LANTERN_PSIPHON.
     *
     * Lantern is started first and must report READY; it registers an anonymous
     * free user on first start, which can take a while on a filtered network.
     * LANTERN then goes straight to the TUN ([finishCustom]); LANTERN_PSIPHON runs
     * the engine as plain Psiphon dialled through Lantern's listener.
     */
    private suspend fun connectLantern(profile: ConnectionProfile) {
        val runner = LanternProcess(applicationInfo.nativeLibraryDir, filesDir)
        if (!runner.available()) {
            DiagnosticsLog.e(TAG, LanternProcess.MISSING)
            throw IllegalStateException(getString(R.string.lantern_err_no_core))
        }
        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        cleanupNativeOnly()
        runCatching { lantern?.stop() }
        lockdownTunActive = false
        // The CA bundle and the resolvers PsiphonBootstrap exports serve Lantern
        // too: both are static Go binaries, on a system with no /etc/ssl and no
        // /etc/resolv.conf.
        withContext(Dispatchers.IO) { PsiphonBootstrap.prepare(this@AetherVpnService) }
        val env = PsiphonBootstrap.env(filesDir).filterKeys { it.startsWith("SSL_CERT") }
        val resolvers = PsiphonBootstrap.resolvers(this)
        val avoid = setOf(
            PortLease.socks, PortLease.torSocks, PortLease.torFront, PortLease.chain,
            PortLease.psiphon, ShareBridge.SOCKS_SHARE_PORT, ShareBridge.HTTP_SHARE_PORT,
        )
        val port = withContext(Dispatchers.IO) { LanternProcess.pickPort(avoid) }
        lantern = runner
        DiagnosticsLog.i(TAG, "Starting Lantern on $SOCKS_HOST:$port (${profile.backend.pipelineLabel})")
        withContext(Dispatchers.IO) { runner.start(port, env, resolvers) }
        val ready = withContext(Dispatchers.IO) {
            runner.awaitReady(LanternProcess.START_TIMEOUT_MS) { !currentScopeActive() }
        }
        if (!ready) {
            DiagnosticsLog.e(TAG, "Lantern did not become ready on $SOCKS_HOST:$port (see the lantern lines above).")
            runCatching { runner.stop() }
            lantern = null
            throw IllegalStateException(getString(R.string.lantern_err_not_ready))
        }
        val speaksSocks = withContext(Dispatchers.IO) {
            NetProbe.checkSocksHandshake(SOCKS_HOST, port, 2_000)
        }
        if (!speaksSocks) {
            DiagnosticsLog.e(TAG, "Lantern reported ready but $SOCKS_HOST:$port does not speak SOCKS5.")
            runCatching { runner.stop() }
            lantern = null
            throw IllegalStateException(getString(R.string.lantern_err_not_ready))
        }
        if (profile.backend == TransportBackend.LANTERN_PSIPHON) {
            DiagnosticsLog.i(TAG, "Lantern is up - starting Psiphon through it.")
            connectPsiphonOnly(profile.copy(upstreamProxy = "socks5://$SOCKS_HOST:$port"))
        } else {
            finishCustom(profile, port, graceMs = Diagnostics.EXTERNAL_GRACE_MS) { runner.isAlive() }
        }
    }

    private suspend fun connectPsiphonOnly(profile: ConnectionProfile) {
        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        cleanupNativeOnly()
        lockdownTunActive = false
        withContext(Dispatchers.IO) { PsiphonBootstrap.prepare(this@AetherVpnService) }

        val stage = profile.copy(
            backend = TransportBackend.AETHER,
            proxyMode = false,
            lanShare = false,
            routeBlock = "",
            routeDirect = "",
            chainedStage = true,
            enginePsiphon = true,
            enginePsiphonOnly = true,
        )
        if (!PortProbe.awaitClosed(SOCKS_HOST, SOCKS_PORT, PORT_RELEASE_WAIT_MS)) {
            DiagnosticsLog.w(TAG, "Local port $SOCKS_PORT is still busy - starting anyway.")
        }
        DiagnosticsLog.i(TAG, "Launching engine as plain Psiphon on $SOCKS_HOST:$SOCKS_PORT")
        engine = AetherProcess(applicationInfo.nativeLibraryDir, filesDir).also { it.start(stage) }

        val transport = PsiphonTransport(
            service = this,
            region = profile.exitRegion,
            engineAlive = { engine?.isAlive() == true },
            localSocksPort = SOCKS_PORT,
            frontPort = PortLease.chain,
        )
        externalTransport = transport
        val frontRoutes = withContext(Dispatchers.IO) {
            studio.cluvex.aether.core.SmartLists.frontRules(profile)
        }
        PsiphonSocksFront.setRoutes(frontRoutes)

        val front = try {
            transport.start()
        } catch (e: PsiphonRegionFallback) {
            DiagnosticsLog.w(TAG, e.message ?: "Psiphon could not serve the chosen exit - retrying automatically.")
            cleanupNativeOnly()
            connectPsiphonOnly(profile.copy(exitRegion = ""))
            return
        } catch (e: CancellationException) {
            // CancellationException IS an IllegalStateException. Without this
            // clause a Disconnect pressed while Psiphon was still connecting was
            // caught below, logged as "Psiphon could not reach its network
            // directly: StandaloneCoroutine was cancelled" and re-thrown as an
            // ordinary error, which broke structured cancellation of the session.
            throw e
        } catch (e: IllegalStateException) {
            // `Psiphon -> Config` is the only chain in which Psiphon has to reach
            // its own network with nothing underneath it. When that is what failed,
            // say so and name the chain that does work on this network, instead of
            // reporting the generic "the engine exited" the user cannot act on.
            if (customSelection?.mode?.placement == ChainPlacement.LAST) {
                DiagnosticsLog.e(TAG, "Psiphon could not reach its network directly: ${e.message}")
                throw IllegalStateException(getString(R.string.cc_err_psiphon_direct))
            }
            throw e
        }
        val port = customExit(front)
        val runner = xray
        finishCustom(profile, port, graceMs = Diagnostics.EXTERNAL_GRACE_MS) {
            engine?.isAlive() == true && transport.isAlive() && (runner?.isAlive() ?: true)
        }
    }

    /**
     * For a chain whose LAST hop is the custom config: starts Xray dialling
     * through [enginePort] and returns Xray's port, which is then what tun2socks
     * and the self-test use. Any other session gets [enginePort] back unchanged.
     */
    private suspend fun customExit(enginePort: Int): Int {
        val selection = customSelection ?: return enginePort
        if (selection.mode.placement != ChainPlacement.LAST) return enginePort
        val runner = xray ?: throw IllegalStateException(getString(R.string.cc_err_no_core))
        val port = startXray(runner, selection.config, dialVia = enginePort)
        val reachable = probeOrFalse {
            Diagnostics.runProxyStage(SOCKS_HOST, port, alive = { runner.isAlive() })
        }
        if (!reachable) {
            DiagnosticsLog.e(TAG, "The custom config answers nothing through $SOCKS_HOST:$enginePort.")
            throw IllegalStateException(getString(R.string.cc_err_unreachable))
        }
        DiagnosticsLog.i(TAG, "Custom config is the exit: $SOCKS_HOST:$port -> $SOCKS_HOST:$enginePort")
        PingMonitor.setTunnelPort(port)
        return port
    }

    /**
     * True when the hop the config is dialled through is an onion/obfuscated one
     * (Tor or Psiphon), i.e. a hop where opening a new connection is expensive.
     */
    private fun slowChainBehindEngine(): Boolean {
        val mode = customSelection?.mode ?: return false
        if (mode.placement != ChainPlacement.LAST) return false
        return when (mode.base) {
            null -> false
            ChainBase.AETHER -> false
            else -> true
        }
    }

    private suspend fun startXray(runner: XrayProcess, cfg: CustomConfig, dialVia: Int?): Int {
        stopXrayOnly()
        val avoid = setOf(
            PortLease.socks, PortLease.torSocks, PortLease.torFront, PortLease.chain,
            PortLease.psiphon, ShareBridge.SOCKS_SHARE_PORT, ShareBridge.HTTP_SHARE_PORT,
        ) + listOfNotNull(dialVia)
        // 1.5.0-r2: a config dialled THROUGH Tor or Psiphon reuses one connection
        // for every flow (Mux). Without it each flow pays a fresh Tor stream and a
        // fresh handshake to the server, which is the whole of the `Tor -> Config`
        // slowness. A direct (first-hop or solo) config keeps Mux off: there the
        // per-flow cost is a local dial and Mux would only add head-of-line delay.
        val mux = if (dialVia != null && slowChainBehindEngine()) XrayConfigBuilder.SLOW_CHAIN_MUX else 0
        val (port, config) = withContext(Dispatchers.IO) {
            val picked = XrayProcess.pickPort(avoid)
            val dns = if (dialVia == null) underlyingDns() else emptyList()
            picked to XrayConfigBuilder.build(
                outbound = cfg.outbound,
                listenPort = picked,
                dialVia = dialVia,
                networkDns = dns,
                muxConcurrency = mux,
            )
        }
        withContext(Dispatchers.IO) { runner.start(config, "session") }
        val open = PortProbe.awaitOpen(SOCKS_HOST, port, XRAY_START_TIMEOUT_MS) { runner.isAlive() }
        if (!open) {
            DiagnosticsLog.e(TAG, "Xray did not open $SOCKS_HOST:$port (see the xray lines above).")
            runner.stop()
            throw IllegalStateException(getString(R.string.cc_err_core_failed))
        }
        DiagnosticsLog.i(
            TAG,
            "Xray core listening on $SOCKS_HOST:$port" + (dialVia?.let { " (dialling via $it)" } ?: ""),
        )
        watchXray(runner, config)
        return port
    }

    /** Restarts a crashed Xray on the same port (its config is unchanged), a few times. */
    private fun watchXray(runner: XrayProcess, config: String) {
        val generation = synchronized(xrayLock) { ++xrayGeneration }
        xrayWatch = scope.launch(Dispatchers.IO) {
            var restarts = 0
            var healthySeconds = 0
            while (true) {
                delay(1_000L)
                synchronized(xrayLock) {
                    if (generation != xrayGeneration) return@launch
                    if (runner.isAlive()) {
                        if (++healthySeconds >= 120) restarts = 0
                    } else if (restarts >= XRAY_MAX_RESTARTS) {
                        DiagnosticsLog.e(TAG, "Xray keeps exiting - giving up on restarts.")
                        return@launch
                    } else {
                        restarts++
                        healthySeconds = 0
                        DiagnosticsLog.w(TAG, "Xray exited - restarting it ($restarts/$XRAY_MAX_RESTARTS).")
                        runCatching { runner.start(config, "session") }
                    }
                }
            }
        }
    }


    /**
     * A Hysteria 2 config. Xray cannot run it, so Hysteria's own client does; from the
     * moment it listens it is a SOCKS5 core like any other and the rest of the connect
     * (the liveness probe, hev-socks5-tunnel, the watch loop) is shared.
     *
     * It can run ALONE or FIRST (`config -> engine`): either way Hysteria only ever
     * dials ITS OWN server directly, so nothing about its own client config changes -
     * the only difference is whether the engine then dials out through its local
     * SOCKS5 port, exactly like the Xray FIRST branch above.
     *
     * It cannot run LAST (`engine -> config`): that placement needs the config's own
     * client to dial OUT through another local proxy, and Hysteria's client config has
     * no such field (see [HysteriaSettings.clientConfig] - no upstream/dialVia key).
     * Pretending to support it would mean building a chain whose traffic quietly never
     * enters the engine at all, which is worse than refusing up front.
     */
    private suspend fun connectHysteria(profile: ConnectionProfile, selection: CustomSelection) {
        val cfg = selection.config
        val mode = selection.mode
        if (mode.placement == ChainPlacement.LAST) {
            throw IllegalStateException(getString(R.string.cc_err_hysteria_last))
        }
        val runner = HysteriaProcess(applicationInfo.nativeLibraryDir, filesDir)
        if (!runner.available()) {
            DiagnosticsLog.e(TAG, HysteriaProcess.MISSING)
            throw IllegalStateException(getString(R.string.cc_err_no_hysteria))
        }
        hysteria = runner
        CustomSession.set(CustomSession.Info(cfg.chainLabel, mode))
        DiagnosticsLog.i(
            TAG,
            "Custom config: Hysteria 2 (${cfg.format.name.lowercase()}) - " +
                if (mode.placement == ChainPlacement.SOLO) "alone" else "chain ${mode.label(cfg.chainLabel)}",
        )
        AetherController.setState(ConnectionState.Connecting)
        updateNotification(getString(R.string.state_connecting))
        cleanupNativeOnly()
        lockdownTunActive = false
        val port = startHysteria(runner, cfg)
        val reachable = probeOrFalse {
            Diagnostics.runProxyStage(SOCKS_HOST, port, alive = { runner.isAlive() })
        }
        if (!reachable) {
            DiagnosticsLog.e(TAG, "The Hysteria 2 config opens no outbound connection.")
            throw IllegalStateException(getString(R.string.cc_err_unreachable))
        }
        if (mode.placement == ChainPlacement.SOLO) {
            finishCustom(profile, port, graceMs = null) { runner.isAlive() }
            return
        }
        // FIRST: Hysteria is up locally on its own server - the engine dials out
        // through it, same wiring as the Xray FIRST branch above.
        DiagnosticsLog.i(TAG, "Hysteria is up on $SOCKS_HOST:$port - the engine dials through it.")
        val base = mode.base
        val chained = profile.copy(upstreamProxy = "socks5://$SOCKS_HOST:$port")
        if (base == null || base == ChainBase.PSIPHON) {
            connectPsiphonOnly(chained)
        } else {
            connectEngineFlow(chained.copy(backend = base.backend ?: TransportBackend.AETHER))
        }
    }

    /** Starts the Hysteria client for [cfg] and returns its SOCKS5 port. */
    private suspend fun startHysteria(runner: HysteriaProcess, cfg: CustomConfig): Int {
        stopXrayOnly()
        val settings = HysteriaSettings.of(cfg.outbound)
            ?: throw IllegalStateException(getString(R.string.cc_err_core_failed))
        val avoid = setOf(
            PortLease.socks, PortLease.torSocks, PortLease.torFront, PortLease.chain,
            PortLease.psiphon, ShareBridge.SOCKS_SHARE_PORT, ShareBridge.HTTP_SHARE_PORT,
        )
        val (port, config) = withContext(Dispatchers.IO) {
            // Resolved here, through the phone's own network (this app is outside the
            // VPN): the client is a Go program and has no usable resolver on Android.
            val ip = HysteriaSettings.resolve(settings.host)
                ?: throw IllegalStateException(getString(R.string.cc_err_hysteria_dns))
            val picked = XrayProcess.pickPort(avoid)
            picked to settings.clientConfig(serverIp = ip, listenPort = picked)
        }
        withContext(Dispatchers.IO) { runner.start(config, "session") }
        val open = PortProbe.awaitOpen(SOCKS_HOST, port, XRAY_START_TIMEOUT_MS) { runner.isAlive() }
        if (!open) {
            DiagnosticsLog.e(TAG, "Hysteria did not open $SOCKS_HOST:$port (see the hysteria lines above).")
            runner.stop()
            throw IllegalStateException(getString(R.string.cc_err_core_failed))
        }
        DiagnosticsLog.i(TAG, "Hysteria client listening on $SOCKS_HOST:$port")
        watchHysteria(runner, config)
        return port
    }

    /** Restarts the Hysteria client if it exits, a few times, like [watchXray] does for Xray. */
    private fun watchHysteria(runner: HysteriaProcess, config: String) {
        val generation = synchronized(xrayLock) { ++xrayGeneration }
        xrayWatch = scope.launch(Dispatchers.IO) {
            var restarts = 0
            var healthySeconds = 0
            while (true) {
                delay(1_000L)
                synchronized(xrayLock) {
                    if (generation != xrayGeneration) return@launch
                    if (runner.isAlive()) {
                        if (++healthySeconds >= 120) restarts = 0
                    } else if (restarts >= XRAY_MAX_RESTARTS) {
                        DiagnosticsLog.e(TAG, "Hysteria keeps exiting - giving up on restarts.")
                        return@launch
                    } else {
                        restarts++
                        healthySeconds = 0
                        DiagnosticsLog.w(TAG, "Hysteria exited - restarting it ($restarts/$XRAY_MAX_RESTARTS).")
                        runCatching { runner.start(config, "session") }
                    }
                }
            }
        }
    }

    /**
     * TUN (or proxy mode), self-test and liveness for a session whose exit was
     * set up by the custom-config code itself (solo and the Psiphon chains).
     */
    private suspend fun finishCustom(
        profile: ConnectionProfile,
        port: Int,
        graceMs: Long?,
        alive: () -> Boolean,
    ) {
        if (profile.lanShare) runCatching { ShareCredentials.ensure(this) }
        if (profile.proxyMode) {
            check(ShareBridge.startSync(localOnly = !profile.lanShare, upstreamPort = port)) {
                getString(R.string.err_proxy_ports)
            }
        } else {
            establishTun(profile)
            startTun2Socks(profile, port)
            if (profile.lanShare) ShareBridge.start(localOnly = false, upstreamPort = port)
        }

        AetherController.setState(ConnectionState.Verifying)
        updateNotification(getString(R.string.state_verifying))
        val diagPort = if (profile.proxyMode) ShareBridge.socksPort.value ?: port else port
        val healthy = probeOrFalse {
            if (graceMs == null) Diagnostics.run(port = diagPort)
            else Diagnostics.run(port = diagPort, graceMs = graceMs)
        }
        check(healthy) { getString(R.string.err_selftest) }

        PingMonitor.setTunnelPort(port)
        PingMonitor.reset()
        ConnectionQuality.reset()
        HandshakeSentinel.reset()
        AetherController.setState(ConnectionState.Connected("$SOCKS_HOST:$port"))
        updateNotification(getString(R.string.state_connected))
        DiagnosticsLog.i(TAG, "Custom-config tunnel ready on $SOCKS_HOST:$port.")

        var dead = 0
        var pipelineDead = 0
        var nextProbe = SystemClock.elapsedRealtime() + PIPELINE_PROBE_INTERVAL_MS
        while (currentScopeActive()) {
            if (alive()) {
                dead = 0
            } else if (++dead >= CUSTOM_DEAD_CONFIRMATIONS) {
                break
            }
            if (SystemClock.elapsedRealtime() >= nextProbe) {
                // Share the existing pipeline-probe cadence; no additional timer.
                //
                // BUG FIX: skip this cycle's quality record when PingMonitor lost the
                // race to the UI's own refresh timer and measured nothing - otherwise
                // the SAME old sample gets recorded again, which can flip quality to
                // POOR purely from double-counting and tear down a perfectly healthy
                // session for auto-select. See PingMonitor.pingOnce.
                if (PingMonitor.pingOnce(viaTunnel = true)) {
                    ConnectionQuality.record(PingMonitor.state.value)
                }
                if (ConnectionQuality.quality.value == ConnectionQuality.Quality.POOR &&
                    CustomConfigStore.state.value.autoSelect
                ) {
                    DiagnosticsLog.w(TAG, "Connection quality is poor - auto-select will try a different config.")
                    throw IllegalStateException(getString(R.string.cc_err_core_failed))
                }
                val moving = dataPathIsMoving()
                if (newConnectionsStarved()) {
                    DiagnosticsLog.w(
                        TAG,
                        "Handshake Sentinel: the custom-config path still carries its existing " +
                            "flows but every NEW connection is failing - rebuilding the session.",
                    )
                    break
                }
                if (probeTunnelCycle(port) || moving) {
                    pipelineDead = 0
                    nextProbe = SystemClock.elapsedRealtime() + PIPELINE_PROBE_INTERVAL_MS
                } else if (++pipelineDead >= PIPELINE_DEAD_CONFIRMATIONS) {
                    DiagnosticsLog.w(TAG, "Rebuilding the session: the custom-config path carries nothing.")
                    break
                } else {
                    DiagnosticsLog.w(
                        TAG,
                        "Custom-config path carries nothing ($pipelineDead/$PIPELINE_DEAD_CONFIRMATIONS).",
                    )
                    nextProbe = SystemClock.elapsedRealtime() + PIPELINE_PROBE_RETRY_MS
                }
            }
            delay(1_000L)
        }
        if (currentScopeActive()) throw IllegalStateException(getString(R.string.cc_err_core_failed))
    }

    private fun stopXrayOnly() {
        synchronized(xrayLock) {
            xrayGeneration++
            xrayWatch?.cancel()
            xrayWatch = null
            runCatching { xray?.stop() }
            runCatching { hysteria?.stop() }
        }
    }

    /** Everything the custom-config code started; a no-op for every other session. */
    private fun stopCustom() {
        stopXrayOnly()
        xray = null
        hysteria = null
        CustomSession.set(null)
    }

    /** The resolvers of the network the phone is really on (outside the VPN). */
    private fun underlyingDns(): List<String> = runCatching {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
            ?: return@runCatching emptyList<String>()
        val network = cm.activeNetwork ?: return@runCatching emptyList<String>()
        val caps = cm.getNetworkCapabilities(network)
        if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) {
            return@runCatching emptyList<String>()
        }
        cm.getLinkProperties(network)?.dnsServers
            ?.filterIsInstance<java.net.Inet4Address>()
            ?.mapNotNull { it.hostAddress }
            .orEmpty()
    }.getOrDefault(emptyList())

    /** True when the phone's real (non-VPN) internet path is mobile data. */
    @Suppress("DEPRECATION")
    private fun onMobileData(): Boolean = runCatching {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
            ?: return@runCatching true
        val physical = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
            .filter {
                !it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                    it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        val wifiOrWired = physical.any {
            it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
        }
        !wifiOrWired && physical.any { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) }
    }.getOrDefault(true)
    private fun currentScopeActive(): Boolean = runJob?.isActive ?: false

    /**
     * Runs a probe and turns a real failure into `false` -- but lets a
     * CANCELLATION through.
     *
     * ROOT CAUSE of the orphaned engine (1.3.0-r2): the self-test used to be
     * wrapped in `runCatching`, which catches Throwable and therefore also
     * CancellationException. Disconnecting while the session was verifying then
     * looked exactly like a failed self-test: the ladder logged "Self-test failed",
     * treated the cancelled session as a bad strategy, and SPAWNED THE NEXT ENGINE
     * -- which the already-cancelled coroutine could no longer supervise or stop.
     * The log of that session ends mid-attempt with a live libaether.so still
     * bootstrapping Tor and no app code left watching it.
     *
     * A cancellation is not a verdict about the tunnel. It has exactly one correct
     * answer: stop.
     */
    private suspend fun probeOrFalse(block: suspend () -> Boolean): Boolean =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }

    /**
     * Live bootstrap progress in the notification while a tor-fronted stage 1 is
     * coming up.
     *
     * Five minutes of a motionless "Building Tor circuits…" is indistinguishable
     * from a hung app, and that is precisely the window in which a first Tor
     * bootstrap is legitimately slow. The percentage the engine already prints is
     * shown instead; once the bootstrap has visibly stopped moving AND bridges are
     * permitted, the notification says THAT, because the wait is then no longer a
     * slow bootstrap but the engine's bridge fallback.
     */
    private fun launchBootstrapTicker(bridgesAllowed: Boolean): Job = scope.launch {
        var bridgeNoticeLogged = false
        while (true) {
            val snap = TorBootstrap.state.value
            val waitingOnBridges = bridgesAllowed && TorBootstrap.stalled(TOR_STALL_DIRECT_MS)
            val text = when {
                waitingOnBridges -> getString(R.string.state_tor_bridges)
                snap.percent >= 0 -> getString(R.string.state_tor_bootstrap_pct, snap.percent)
                else -> getString(R.string.state_tor_bootstrap)
            }
            updateNotification(text)
            if (waitingOnBridges && !bridgeNoticeLogged) {
                bridgeNoticeLogged = true
                DiagnosticsLog.w(
                    TAG,
                    "Tor has not advanced for ${TOR_STALL_DIRECT_MS / 1000}s " +
                        "(${TorBootstrap.describe()}) - this is what a network filtering Tor " +
                        "looks like. Waiting for the engine's bridge fallback.",
                )
            }
            delay(BOOTSTRAP_TICK_MS)
        }
    }

    /**
     * Why stage 1 failed, in the user's own terms.
     *
     * The generic "tunnel started but the self-test failed" was the single most
     * misleading string in 1.3.0: for a tor-fronted stage it was shown for a Tor
     * that had never even reached the network, which sent the user (and the in-app
     * assistant reading the log) looking for a tunnel problem that did not exist.
     */
    private fun stageFailureMessage(torFronted: Boolean): String {
        if (!torFronted) return getString(R.string.err_selftest)
        val snap = TorBootstrap.state.value
        return when {
            !TorBootstrap.seen -> getString(R.string.err_tor_no_progress)
            !snap.done -> getString(R.string.err_tor_blocked, snap.percent)
            else -> getString(R.string.err_tor_no_stream)
        }
    }

    private fun establishTun(profile: ConnectionProfile) {
        // 1.2.7-r3: a chained session's exit is a Psiphon server, and those are
        // IPv4-only in practice. See [buildTun] for why the TUN then carries no
        // IPv6 ADDRESS while still routing ::/0.
        var withoutIpv6Address = profile.backend.isChained
        // 1.8.0 (#134, ported): establish() fails transiently on some ROMs right
        // after the previous interface was closed, or while another VPN is torn
        // down. Retry a few times with a short pause, and keep the REAL reason
        // instead of the generic "Failed to establish the VPN interface".
        var lastError: Throwable? = null
        var returnedNull = false
        var descriptor: android.os.ParcelFileDescriptor? = null
        for (attemptNo in 1..TUN_ESTABLISH_TRIES) {
            val result = runCatching { buildTun(profile, withoutIpv6Address).establish() }
            descriptor = result.getOrNull()
            if (descriptor != null) break
            result.exceptionOrNull()?.let { lastError = it } ?: run { returnedNull = true }
            DiagnosticsLog.w(
                TAG,
                "VPN interface not created (try $attemptNo/$TUN_ESTABLISH_TRIES): " +
                    (result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
                        ?: "establish() returned null - VPN permission revoked or another VPN is active"),
            )
            if (attemptNo < TUN_ESTABLISH_TRIES) {
                android.os.SystemClock.sleep(TUN_ESTABLISH_RETRY_MS * attemptNo)
            }
        }
        if (descriptor == null && withoutIpv6Address) {
            // Some ROMs refuse an interface that routes a family it has no
            // address for. Falling back keeps the mode working exactly as it did
            // before; the front's AAAA suppression then carries the fix alone.
            DiagnosticsLog.w(
                TAG,
                "This device would not establish an IPv4-only-addressed TUN; re-establishing " +
                    "with the IPv6 address. AAAA suppression in the Psiphon front still applies.",
            )
            withoutIpv6Address = false
            descriptor = runCatching { buildTun(profile, false).establish() }.getOrNull()
        }
        tun = descriptor ?: throw IllegalStateException(
            if (returnedNull && lastError == null) {
                "Failed to establish the VPN interface: VPN permission revoked or another VPN is active"
            } else {
                "Failed to establish the VPN interface after $TUN_ESTABLISH_TRIES tries: " +
                    (lastError?.let { it.message ?: it.javaClass.simpleName } ?: "unknown reason")
            },
            lastError,
        )

        val mtu = profile.mtu.coerceIn(ConnectionProfile.MTU_MIN, ConnectionProfile.MTU_MAX)
        DiagnosticsLog.i(
            TAG,
            "TUN established: ipv4=${TunnelConfig.TUN_IPV4}/${TunnelConfig.TUN_IPV4_PREFIX} " +
                "ipv6=" + (
                if (withoutIpv6Address) {
                    "none (::/0 routed, so nothing leaks and the resolver stops returning AAAA)"
                } else {
                    "${TunnelConfig.TUN_IPV6}/${TunnelConfig.TUN_IPV6_PREFIX}"
                }
                ) + " mtu=$mtu split=${profile.splitMode} apps=${profile.splitApps.size} " +
                "dns=${TunnelConfig.DNS_SERVERS}",
        )
    }

    /**
     * Builds the TUN interface.
     *
     * ## Why [withoutIpv6Address] exists (1.2.7-r3 root-cause fix)
     *
     * The TUN used to carry an IPv6 address AND a `::/0` route unconditionally.
     * The route is right - it is what stops IPv6 from leaking past the tunnel with
     * the phone's real address, which is what produces a sanctions page instead of
     * the exit's answer. The ADDRESS is what causes the damage: it is the single
     * thing that tells Android's resolver "this network has IPv6", and from that
     * moment `getaddrinfo` returns AAAA records to every app on the device and
     * Happy Eyeballs prefers them. A chained session's exit is a Psiphon server,
     * and those cannot dial IPv6, so every one of those preferences is a
     * connection attempt that has to fail before the app tries IPv4 - and the apps
     * in the report (Gemini, ChatGPT, CapCut, TikTok) do not retry, they say "no
     * internet". The field log counted 65 of those refusals in two minutes.
     *
     * Dropping just the address is exactly the right lever, because Android's own
     * resolver already does the work: `netd` decides whether to hand out AAAA by
     * testing whether the network has a usable IPv6 SOURCE address. With the route
     * present but no address, that test fails, AAAA is filtered per-network by the
     * platform, every app settles on IPv4 by itself - and `::/0` still swallows any
     * IPv6 an app produces on its own, so there is still no leak.
     *
     * Plain Aether keeps its IPv6 address: WARP has real, working IPv6 and there is
     * nothing to protect against.
     */
    private fun buildTun(profile: ConnectionProfile, withoutIpv6Address: Boolean): Builder {
        // User-tunable MTU (defaults to 1280 -- safe for Iranian mobile/DPI).
        // Clamped to a sane range so a bad saved value can't break establish().
        val mtu = profile.mtu.coerceIn(ConnectionProfile.MTU_MIN, ConnectionProfile.MTU_MAX)
        val builder = Builder()
            .setSession("tvaVPN")
            .setMtu(mtu)
            // The TUN address MUST match hev's tunnel.ipv4/ipv6 (see writeHevConfig).
            .addAddress(TunnelConfig.TUN_IPV4, TunnelConfig.TUN_IPV4_PREFIX)
            .addRoute("0.0.0.0", 0)

        if (!withoutIpv6Address) {
            builder.addAddress(TunnelConfig.TUN_IPV6, TunnelConfig.TUN_IPV6_PREFIX)
        }

        // IPv6 LEAK PROTECTION (1.2.4): on by default -- the v6 default
        // route keeps IPv6 traffic inside the tunnel. Can be disabled for
        // networks where a default v6 route breaks connectivity.
        //
        // 1.2.7-r3 ROOT-CAUSE FIX (the "it shows a sanctions error" report): in a
        // CHAINED session that switch is not honoured. Without a ::/0 route the
        // phone's real IPv6 address is used directly for every AAAA destination,
        // so Gemini, ChatGPT and every sanctioned service sees the user's actual
        // address and answers with a country block - while the app still says
        // Connected, and while the very same session works perfectly from a
        // USB-tethered laptop, which has no IPv6 at all. That is not "a network
        // where v6 breaks connectivity", it is a leak with a user-visible
        // consequence, so here the route is unconditional.
        //
        // Nothing is lost by forcing it: with no IPv6 address on the interface the
        // device does not ask for AAAA in the first place, and the front answers
        // whatever IPv6 an app produces anyway in microseconds.
        val forceIpv6Route = profile.backend.isChained
        if (profile.ipv6LeakProtection || forceIpv6Route) {
            builder.addRoute("::", 0)
            if (forceIpv6Route && !profile.ipv6LeakProtection) {
                DiagnosticsLog.w(
                    TAG,
                    "IPv6 leak protection is off in the profile, but a chained session routes " +
                        "::/0 anyway: an uncaptured IPv6 flow would leave with the phone's real " +
                        "address and be answered with a sanctions block, not by the exit.",
                )
            }
        }

        // KILL SWITCH (1.2.4): a blocking interface never falls back to
        // direct traffic while the tunnel is not forwarding.
        if (profile.killSwitch || profile.strictKillSwitch) {
            builder.setBlocking(true)
        }

        TunnelConfig.DNS_SERVERS.forEach { builder.addDnsServer(it) }

        // Split tunneling + loop prevention (keeps the engine's own traffic off
        // the TUN, equivalent to v2rayNG's in-process protect()).
        applyAppFilter(builder, profile)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        return builder
    }

    /**
     * Applies the split-tunnel policy and always keeps the app's own engine
     * traffic off the TUN (loop prevention).
     *
     * - OFF     : everything routes through the VPN except our own package.
     * - INCLUDE : ONLY the chosen apps route through the VPN. Our own package is
     *             implicitly excluded because it is never added to the allow-list.
     * - EXCLUDE : everything routes through the VPN except the chosen apps + us.
     */
    private fun applyAppFilter(builder: Builder, profile: ConnectionProfile) {
        val apps = profile.splitApps.filter { it.isNotBlank() && it != packageName }
        when (profile.splitMode) {
            SplitMode.INCLUDE -> {
                if (apps.isEmpty()) {
                    // Nothing selected -> fall back to OFF so we don't build a
                    // tunnel that carries no traffic at all.
                    safeDisallow(builder, packageName)
                    return
                }
                apps.forEach { safeAllow(builder, it) }
            }
            SplitMode.EXCLUDE -> {
                safeDisallow(builder, packageName)
                // Blocked apps must stay INSIDE the TUN so the filter bridge
                // can drop their traffic; excluding them would give them
                // direct internet instead of none.
                apps.filter { it !in profile.blockedApps }.forEach { safeDisallow(builder, it) }
            }
            SplitMode.OFF -> safeDisallow(builder, packageName)
        }
    }

    private fun safeAllow(builder: Builder, pkg: String) {
        try {
            builder.addAllowedApplication(pkg)
        } catch (_: Exception) {
            DiagnosticsLog.w(TAG, "addAllowedApplication failed for $pkg (not installed?)")
        }
    }

    private fun safeDisallow(builder: Builder, pkg: String) {
        try {
            builder.addDisallowedApplication(pkg)
        } catch (_: Exception) {
            if (pkg != packageName) DiagnosticsLog.w(TAG, "addDisallowedApplication failed for $pkg")
        }
    }

    /**
     * Points the forwarder at [socksPort].
     *
     * The port is a parameter rather than the [SOCKS_PORT] constant because a
     * chained session's exit lives on [CHAIN_SOCKS_PORT]; hardcoding 1819 here
     * would silently forward the whole device through stage 1 and hand the user
     * an Aether exit IP while the UI promised a Psiphon exit.
     */
    private fun startTun2Socks(profile: ConnectionProfile, socksPort: Int) {
        activeForwardPort = socksPort
        if (profile.blockedApps.isNotEmpty()) {
            // PER-APP BLOCKING (1.2.4): hev-socks5-tunnel cannot filter per
            // UID, so a userspace filter bridge (merged into Aether's
            // SocksTunBridge) reads the TUN itself, resolves each flow's
            // owning app and drops blocked apps' packets. It is activated
            // ONLY when blocking is configured; the battle-tested hev path
            // below stays the default for everyone else.
            val pfd = tun ?: throw IllegalStateException("TUN descriptor is null")
            val bridge = SocksTunBridge(
                vpnService = this,
                tunDescriptor = pfd,
                socksHost = SOCKS_HOST,
                socksPort = socksPort,
                mtu = profile.mtu.coerceIn(ConnectionProfile.MTU_MIN, ConnectionProfile.MTU_MAX),
                blockedPackagesProvider = { profile.blockedApps.toSet() },
                routingEngine = RoutingEngine(emptyList()),
            )
            DiagnosticsLog.i(TAG, "Starting userspace filter bridge (blocked apps=${profile.blockedApps.size})")
            bridge.start()
            tunBridge = bridge
            return
        }
        val config = writeHevConfig(profile.mtu.coerceIn(ConnectionProfile.MTU_MIN, ConnectionProfile.MTU_MAX), socksPort)
        // Use the LIVE fd of the ParcelFileDescriptor (do NOT detach): hev uses it
        // while running and we close the pfd ourselves on teardown. The fd is only
        // valid inside THIS process, which is exactly why hev must run in-process.
        val fd = tun?.fd ?: throw IllegalStateException("TUN descriptor is null")
        DiagnosticsLog.i(TAG, "Starting hev-socks5-tunnel in-process (fd=$fd)")
        HevTunnel.start(config.absolutePath, fd)
        tunnelStarted = true
    }

    /**
     * Writes the hev-socks5-tunnel config in the exact shape v2rayNG uses.
     *
     * The critical difference from the previous (broken) version is the
     * `tunnel.ipv4` / `tunnel.ipv6` fields. hev configures its internal lwIP
     * netif from these; without them packets are pulled off the TUN fd but have
     * nowhere to be routed, so the tunnel "connects" but no site ever loads.
     * These MUST equal the VpnService addAddress values.
     */
    private fun writeHevConfig(mtu: Int, socksPort: Int): File {
        val file = File(filesDir, "hev.yaml")
        val yaml = """
            tunnel:
              mtu: $mtu
              ipv4: ${TunnelConfig.TUN_IPV4}
              ipv6: '${TunnelConfig.TUN_IPV6}'
            socks5:
              address: $SOCKS_HOST
              port: $socksPort
              udp: 'udp'
            misc:
              task-stack-size: 86016
              # 1.2.7-r2 MEDIA FIX: 5 s was a direct-dial budget, and a chained
              # session pays stage 1's latency AND Psiphon's own channel dial on
              # every flow. Under the connection fan-out of a video player those
              # dials routinely need longer, and hev abandoning them mid-load is
              # itself a stall the user reads as "it went slow and stopped".
              connect-timeout: 12000
              # 1.2.4 stability: the old 60s idle timeout killed long-lived
              # sessions ("works 1-2 minutes, then no site opens").
              tcp-read-write-timeout: 300000
              # 1.2.7-r3: back to 120000. r2 lowered this to 60 s because QUIC was
              # not carried, so UDP/443 associations were all dead weight. Now that
              # UDP/443 rides the bulk lane (see PsiphonSocksFront.CARRY_QUIC) a
              # live QUIC connection can legitimately idle: a paused video, a
              # backgrounded app, an idle HTTP/3 pool. Reaping it at 60 s forces a
              # new association with a new source port, which the peer sees as a
              # different client and answers with a fresh handshake - the "effects
              # never load / feed stops mid-scroll" symptom.
              udp-read-write-timeout: 120000
              # 1.2.7-r2: a video player opens flows in bursts of dozens; the
              # default descriptor budget is what runs out first when it does.
              limit-nofile: 65535
              log-level: warn
        """.trimIndent()
        file.writeText(yaml)
        DiagnosticsLog.i(TAG, "hev.yaml written:\n$yaml")
        return file
    }

    private fun stopEverything(startId: Int = latestStartId) {
        RuntimeFlag.setWantConnected(applicationContext, false)
        AetherController.setState(ConnectionState.Disconnecting)
        updateNotification(getString(R.string.state_disconnecting))
        val job = runJob
        runJob = null
        // DISCONNECT MUST BE INSTANT. Order matters:
        //   1. cancel the session coroutine (does not wait for it),
        //   2. kill the natives right away — this is what actually makes the
        //      tunnel stop, and it also unblocks any wait the session
        //      coroutine is parked in,
        //   3. flip the UI to Idle and drop the foreground notification,
        //   4. only THEN join the finished coroutine, off the critical path.
        // The previous order (join → cleanup) made the button sit on
        // "Disconnecting…" for as long as the supervisor's engine wait had
        // left to run — up to a full minute.
        job?.cancel()
        stopJob = scope.launch(Dispatchers.IO) {
            cleanupNativeOnly()
            stopCustom()
            // STALE-CIRCLES FIX (part 2): clear the finished session's results
            // right at disconnect, so the panel never carries green circles
            // from a dead session into the next connect.
            Diagnostics.resetChecks()
            EngineMeta.reset()
            PingMonitor.resetTunnelPort()
            PingMonitor.reset()
            ConnectionQuality.reset()
            HandshakeSentinel.reset()
            // Back to the documented ports for the next session: a relocation is a
            // fact about one session's environment, not a setting.
            PortLease.reset()
            // THE LAST STEP BELONGS TO THE REQUEST THAT ASKED FOR IT (see
            // [latestStartId]). If a newer start request arrived while this
            // teardown ran -- exactly what "Apply and reconnect" does: it waits
            // for Idle, which is published a few lines above, and connects
            // again -- then THAT request owns the service now. Stopping the
            // foreground or the service here would swallow it: its
            // onStartCommand would never run, so nothing would answer its
            // startForegroundService() call and the framework would kill the
            // whole process ten seconds later with
            // ForegroundServiceDidNotStartInTimeException. The check and the
            // stop are under the same lock onStartCommand takes, so the newer
            // request can be neither missed nor half-seen; and even if it lands
            // a microsecond later, `stopSelf(startId)` is a no-op for it because
            // the system already knows a newer request is the last one.
            val stillOurs = synchronized(startIdLock) {
                if (latestStartId != startId) {
                    false
                } else {
                    AetherController.setState(ConnectionState.Idle)
                    AetherTileService.requestUpdate(this@AetherVpnService)
                    stopForegroundCompat()
                    stopSelf(startId)
                    true
                }
            }
            if (!stillOurs) {
                DiagnosticsLog.i(
                    TAG,
                    "Teardown of start request $startId finished after a newer start request " +
                        "($latestStartId) had already arrived - leaving the service, its " +
                        "foreground notification and its state to that request.",
                )
            }
            // ISSUE #20 / #23 ROOT CAUSE (1.3.1): the widget was repainted ONLY
            // from updateNotification(), and this path does not call it - the
            // notification is about to be dropped, not updated. So the last thing
            // ever written to the widget was the "Disconnecting…" painted at the
            // top of this method, and it stayed there forever: "when disconnect
            // with widget it shows disconnecting .... always". The tile was
            // already refreshed on the line above; the widget was simply missed.
            AetherWidgetProvider.updateAllWidgets(this@AetherVpnService)
            job?.join()
        }
    }

    /** Max automatic engine restarts (Smart Reconnect, 1.2.4). */
    private fun maxRetries(profile: ConnectionProfile): Int =
        if (profile.smartReconnect) profile.reconnectRetryLimit.coerceIn(1, 50) else 50

    /**
     * WATCHDOG PROBE, hardened (1.2.4 periodic-outage root-cause fix).
     *
     * The old probe was a single TCP connect to 1.1.1.1:53 with a 5 s
     * timeout. On high-RTT, lossy links (the tunnel's own baseline RTT is
     * 350-550 ms and DPI throttling causes multi-second UDP stalls that heal
     * by themselves) that lone probe fails SPURIOUSLY -- two unlucky probes
     * 30 s apart were enough to kill a perfectly healthy engine and force a
     * full endpoint rescan, which is itself a 30-90 s total outage. The cure
     * had become the disease: the periodic "no site opens, then it works
     * again" the user saw every few minutes was the watchdog restarting a
     * tunnel that was only briefly stalled.
     *
     * A check now only counts as failed when THREE attempts in a row --
     * spread over three different anycast resolvers, 8 s timeout each, 1.5 s
     * apart -- all fail, and the engine is restarted only after THREE
     * consecutive failed checks (90 s+ of continuously proven dead tunnel).
     * Brief self-healing stalls no longer trigger restarts, a genuinely dead
     * session still recovers automatically, and MASQUE's in-engine reconnect
     * loop gets room to finish before the app steps in.
     */
    private suspend fun probeTunnelCycle(port: Int = SOCKS_PORT): Boolean {
        registerSelfProbes()
        repeat(PROBE_ATTEMPTS) { attempt ->
            if (probeTunnelOnce(PROBE_TARGETS[attempt % PROBE_TARGETS.size], port)) return true
            if (attempt < PROBE_ATTEMPTS - 1) delay(PROBE_RETRY_GAP_MS)
        }
        return false
    }

    /**
     * Tells the Psiphon health watchdog (removed in 1.4.0) which destinations belong to the app's own health
     * checks, so a refusal of one can never be read as "this exit filters".
     * See [PROBE_TARGETS].
     */
    private fun registerSelfProbes() {
        if (selfProbesRegistered) return
        selfProbesRegistered = true
        for (target in PROBE_TARGETS) {
            PsiphonEngine.noteSelfProbe(target.first, target.second)
        }
        PingMonitor.probeTargets().forEach { (host, probePort) ->
            PsiphonEngine.noteSelfProbe(host, probePort)
        }
    }

    /**
     * Cumulative bytes the device data path has carried, straight from the
     * tunnel core's own counters, or -1 when they are unavailable.
     *
     * This is the ONLY honest answer to "is the data path moving?", and it is
     * the same number in both a plain and a chained session because hev is
     * always the thing between the TUN and the first SOCKS hop. A probe to one
     * destination is an opinion; this is the meter.
     */
    private fun dataPathBytes(): Long {
        val traffic = HevTunnel.traffic() ?: return -1L
        return traffic.downloadBytes + traffic.uploadBytes
    }

    /**
     * One end-to-end probe of [target] ("host:port") through the local SOCKS5
     * listener on [port]: a real DNS query, and a real answer required back.
     *
     * ROOT CAUSE this fixes (1.2.8) - the whole reason "connected but nothing
     * loads" could last until the user toggled the switch by hand. This probe
     * used to be a bare `connect()`, and a SOCKS5 connect is answered by the
     * engine's ACCEPT path, which is a different code path from the one that
     * carries payload. A tunnel whose data plane was wedged still completed
     * every handshake perfectly, so the watchdog kept marking the session
     * healthy, forever, while not one byte moved. Requiring a full round trip
     * means the watchdog now measures exactly what the user experiences.
     */
    private fun probeTunnelOnce(
        target: Triple<String, Int, String>,
        port: Int = SOCKS_PORT,
    ): Boolean = runCatching {
        val proxy = java.net.Proxy(
            java.net.Proxy.Type.SOCKS,
            java.net.InetSocketAddress(SOCKS_HOST, port),
        )
        java.net.Socket(proxy).use { socket ->
            socket.connect(
                java.net.InetSocketAddress(target.first, target.second),
                PROBE_TIMEOUT_MS,
            )
            socket.soTimeout = PROBE_TIMEOUT_MS
            socket.tcpNoDelay = true

            // A real TLS handshake on 443: ClientHello out, ServerHello +
            // certificate + Finished back. Bytes have to make the round trip in
            // both directions through the payload path for this to complete, and
            // 443 is the one port an exit cannot refuse without being useless.
            //
            // NO HOSTNAME VERIFICATION HERE, ON PURPOSE - do not "fix" this.
            // Unlike the geolocation probes (NetProbe.tlsWrap) and the Gemini
            // client (GeminiHttp.tlsWrap), which both verify, this handshake sends
            // no request and trusts nothing that comes back: the only thing read
            // off it is "did bytes round-trip". Verifying the certificate would
            // make a captive portal or an interception proxy indistinguishable from
            // a wedged tunnel, and the watchdog would restart the session in a loop
            // on exactly the networks where it must not.
            val factory = javax.net.ssl.SSLSocketFactory.getDefault()
                as javax.net.ssl.SSLSocketFactory
            val tls = factory.createSocket(socket, target.third, target.second, false)
                as javax.net.ssl.SSLSocket
            tls.soTimeout = PROBE_TIMEOUT_MS
            try {
                tls.startHandshake()
                tls.session.isValid
            } finally {
                runCatching { tls.close() }
            }
        }
    }.getOrDefault(false)

    /**
     * True when the device data path has carried real traffic since the previous
     * call, i.e. when a failed probe cannot possibly mean "wedged".
     *
     * Deliberately stateful and deliberately cheap: it reads the tunnel core's
     * cumulative counters and compares them with the last reading. Unavailable
     * counters return false, so a platform without them behaves exactly as
     * before instead of becoming un-restartable.
     */
    private fun dataPathIsMoving(): Boolean {
        val now = dataPathBytes()
        val previous = lastDataPathBytes
        lastDataPathBytes = now
        if (now < 0 || previous < 0) return false
        return now - previous >= DATA_PATH_ALIVE_BYTES
    }

    /**
     * True when the path can still carry what it already has, but can no longer
     * open anything new (1.8.3, "Handshake Sentinel").
     *
     * Both watchdogs deliberately refuse to act while the data path is moving -
     * correctly, because rebuilding under a live stream is how a healthy session
     * gets killed. But "moving" is measured on the tunnel core's TOTAL byte
     * counters, which only prove that the flows that already exist are still
     * being carried, and the latency probe cannot add a second opinion because
     * [PingMonitor] deliberately reuses one warm connection. So the very common
     * filtered-path failure - the exit has stopped accepting NEW flows while the
     * old ones keep streaming - reads as perfectly healthy and never recovers on
     * its own.
     *
     * [HandshakeSentinel] answers that from the dials the user's own apps make:
     * it is only consulted here (never as an extra probe), and only when the
     * window supports a verdict at all. Both existing Guardian switches keep
     * their meaning: `monitor_enabled` gates detection, `quality_recovery_enabled`
     * gates the rebuild itself, exactly as they already do for severe latency.
     *
     * The verdict is consumed either way, so one outage produces one decision
     * and one log line, not a message every watchdog wake-up.
     */
    private fun newConnectionsStarved(): Boolean {
        if (!GuardianPrefs.isMonitoringEnabled(applicationContext)) return false
        val verdict = HandshakeSentinel.verdict() ?: return false
        HandshakeSentinel.consume()
        DiagnosticsLog.w(TAG, "Handshake Sentinel: ${verdict.summary()}")
        if (!GuardianPrefs.isQualityRecoveryEnabled(applicationContext)) {
            DiagnosticsLog.w(
                TAG,
                "Handshake Sentinel: automatic quality recovery is disabled - leaving the " +
                    "session alone.",
            )
            return false
        }
        return true
    }

    /**
     * KILL SWITCH lockdown (1.2.4): stop the engine and the forwarder but
     * KEEP a blocking full-tunnel TUN up, so every packet is blackholed
     * instead of leaking direct. The service stays foreground; connecting
     * again or disconnecting lifts the lockdown.
     */
    private fun enterLockdown(profile: ConnectionProfile) {
        val job = runJob
        runJob = null
        job?.cancel()
        stopJob = scope.launch(Dispatchers.IO) {
            cleanupForwardingOnly()
            stopCustom()
            ensureLockdownTun(profile)
            lockdownTunActive = true
            Diagnostics.resetChecks()
            EngineMeta.reset()
            // 1.8.0 (#131, ported): say WHY nothing works and what each button does now.
            val lockdownMessage = getString(
                if (profile.strictKillSwitch) R.string.state_killswitch_strict else R.string.state_killswitch,
            )
            DiagnosticsLog.w(
                TAG,
                "Kill switch lockdown engaged (strict=${profile.strictKillSwitch}): all traffic is blocked until the tunnel is back.",
            )
            AetherController.setState(ConnectionState.Error(lockdownMessage))
            updateNotification(lockdownMessage)
            AetherTileService.requestUpdate(this@AetherVpnService)
            job?.join()
        }
    }

    /** Stops sharing, the forwarder and the engine but deliberately KEEPS [tun]. */
    private fun cleanupForwardingOnly() {
        activeForwardPort = 0
        try {
            ShareBridge.stop()
        } catch (_: Throwable) {
        }
        tunBridge?.let { runCatching { it.stop() } }
        tunBridge = null
        if (tunnelStarted) {
            try {
                HevTunnel.stop()
            } catch (_: Throwable) {
            }
            tunnelStarted = false
        }
        try {
            externalTransport?.stop()
        } catch (_: Throwable) {
        }
        externalTransport = null
        // Before the engine: the front's upstream is the engine's Tor listener, and
        // a front left running against a dead listener would answer tun2socks with
        // failures instead of letting the port close.
        try {
            if (TorSocksFront.isRunning()) {
                TorSocksFront.dropSummary()?.let { DiagnosticsLog.i(TAG, it) }
                TorSocksFront.stop()
            }
        } catch (_: Throwable) {
        }
        try {
            engine?.stop()
        } catch (_: Throwable) {
        }
        engine = null
    }

    /** (Re)builds the TUN as a full-tunnel blackhole: routes everything, reads nothing. */
    private fun ensureLockdownTun(profile: ConnectionProfile) {
        runCatching { tun?.close() }
        tun = null
        val builder = Builder()
            .setSession("tvaVPN KillSwitch")
            .setMtu(profile.mtu.coerceIn(ConnectionProfile.MTU_MIN, ConnectionProfile.MTU_MAX))
            .addAddress(TunnelConfig.TUN_IPV4, TunnelConfig.TUN_IPV4_PREFIX)
            .addRoute("0.0.0.0", 0)
            .setBlocking(true)
        // AUDIT F-1: the lockdown TUN is a blackhole - nothing it captures is
        // forwarded anywhere. So v6 is claimed UNCONDITIONALLY here, unlike in
        // the real tunnel builder where profile.ipv6LeakProtection exists to let
        // a user rescue a broken v6 network. Gating the blackhole on that switch
        // left a v6 path in the clear during exactly the window the kill switch
        // is for: the tunnel is down, v4 is held, and v6 is not.
        builder.addAddress(TunnelConfig.TUN_IPV6, TunnelConfig.TUN_IPV6_PREFIX)
        builder.addRoute("::", 0)
        tun = runCatching { builder.establish() }.getOrNull()
    }

    private fun cleanupNativeOnly() {
        activeForwardPort = 0
        // 1.8.0: Lantern is stopped with every other native process.
        runCatching { lantern?.stop() }
        lantern = null
        // Stop sharing first: without the tunnel the bridge would leak direct.
        try {
            ShareBridge.stop()
        } catch (_: Throwable) {
        }
        tunBridge?.let { runCatching { it.stop() } }
        tunBridge = null
        if (tunnelStarted) {
            try {
                HevTunnel.stop()
            } catch (_: Throwable) {
            }
            tunnelStarted = false
        }
        try {
            externalTransport?.stop()
        } catch (_: Throwable) {
        }
        externalTransport = null
        // Before the engine: the front's upstream is the engine's Tor listener, and
        // a front left running against a dead listener would answer tun2socks with
        // failures instead of letting the port close.
        try {
            if (TorSocksFront.isRunning()) {
                TorSocksFront.dropSummary()?.let { DiagnosticsLog.i(TAG, it) }
                TorSocksFront.stop()
            }
        } catch (_: Throwable) {
        }
        try {
            engine?.stop()
        } catch (_: Throwable) {
        }
        engine = null
        try {
            tun?.close()
        } catch (_: Throwable) {
        }
        tun = null
    }

    private fun stopForegroundCompat() {
        foregroundActive = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        // ISSUE #20 (1.3.1): "when it connects the notification says
        // disconnecting and stays". STOP_FOREGROUND_REMOVE only removes the
        // notification the service currently holds the foreground WITH. But
        // updateNotification() posts through NotificationManager.notify()
        // directly, so if the service was not foreground at that moment - a
        // disconnect arriving after the foreground was already dropped, or a
        // rescued start - that "Disconnecting…" notification belongs to nobody
        // and outlives the service. Cancelling the id explicitly is idempotent
        // and covers both cases.
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
        lastNotifText = null
    }

    /**
     * Answers a start request the framework says went unanswered, from
     * [AetherApp]'s crash handler. Returns true when the service is foreground
     * afterwards.
     *
     * This exists as a SAFETY NET, not as the fix: the fix is that
     * [onStartCommand] promotes the service for every action. If a future path
     * ever forgets again, the app recovers with a notification instead of
     * vanishing while the tunnel is up.
     */
    fun rescueForeground(): Boolean {
        promoteToForeground(lastNotifText ?: getString(R.string.state_connecting))
        return foregroundActive
    }

    /**
     * Kills the natives from the crash handler so a dying app cannot leave a
     * running engine behind.
     *
     * The engine is a CHILD PROCESS: it survives its parent, which is exactly what
     * the 1.3.0 field log shows -- libaether.so kept bootstrapping Tor for eleven
     * seconds after the app code had stopped watching it. Bounded work only
     * (AetherProcess.stop gives SIGTERM 250 ms, then SIGKILL), because this runs
     * inside the crash path.
     */
    fun killNativesFromCrashHandler() {
        runCatching { cleanupNativeOnly() }
        runCatching { stopCustom() }
    }

    override fun onRevoke() {
        stopEverything()
        super.onRevoke()
    }

    /**
     * The app was swiped out of the recent-apps list. A foreground VPN service is
     * meant to keep running, and this one does: nothing here stops it. (Some phone
     * brands kill the whole process on that swipe anyway; the system then restarts
     * the service and [onStartCommand] reconnects, see [RuntimeFlag].)
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (RuntimeFlag.wantConnected(applicationContext)) {
            DiagnosticsLog.w(TAG, "App task swiped from recents; scheduling VPN recovery for aggressive OEM task killers.")
            // Re-assert the foreground record IN PLACE, with the text that is
            // already on screen. This asks the framework for nothing new (no
            // start request, so it cannot re-dial anything - see the 1.8.3 note
            // below) and it is idempotent, but it guarantees that at the exact
            // moment an OEM's task cleaner looks at this process there is a live
            // foreground service with an ongoing notification behind the
            // tunnel. That is the one signal those cleaners honour.
            lastNotifText?.let { promoteToForeground(it) }
            // ROOT CAUSE of "closing it from recents kills my whole internet"
            // (build after 1.8.2): this used to also ask for a start OF OURSELVES
            // here, with startForegroundService(Intent(this,
            // AetherVpnService::class.java)), to re-assert the foreground record.
            // That Intent carries no action, and onStartCommand has no way to tell
            // it apart from a user connect: it fell through to the connect branch,
            // decoded an EMPTY profile (no EXTRA_PROFILE on it) and called
            // startTunnel() on that. startTunnel takes ownership by cancelling the
            // previous run, killing the natives and joining it - so a swipe tore
            // down a perfectly healthy tunnel and dialled a blank one on top. With
            // the strict kill switch on, the half-built session leaves its
            // blackhole TUN behind and the phone has no network at all.
            //
            // Nothing here needs to re-assert anything: an ongoing VPN service is
            // already foreground, and the alarm below is what survives a kill. It
            // never re-dials a live session (see the sessionIsRunning() guard in
            // ACTION_RESTORE_AFTER_TASK_REMOVED), so it also cannot repeat this.
            scheduleTaskRemovalRecovery()
            // MIUI/HYPEROS NOTE: this callback is the ONLY chance the process gets
            // here - the next line may be the last code that ever runs in it. If
            // the app has "Autostart" off in MIUI's Security app, MIUI discards the
            // alarm armed below and the tunnel stays down; Android cannot override
            // that from inside the app. See AetherVpnService.scheduleTaskRemovalRecovery.
        } else {
            DiagnosticsLog.i(TAG, "App task removed from recents while VPN is not requested.")
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * Xiaomi/HyperOS may kill the VPN service together with the launcher task,
     * even though it is a foreground VPN service. Keep a system-owned alarm as a
     * recovery path: unlike a Handler/coroutine it survives process death.
     *
     * Three details make this actually work on a Xiaomi phone, and each of them
     * was wrong before (1.8.2 field report: "on Xiaomi the VPN dies when the app
     * is closed from recents, on other phones it does not"):
     *
     * 1. The pending intent is a FOREGROUND-SERVICE intent (API 26+). A plain
     *    getService() alarm asks the system to start a background service, which
     *    Android 8+ blocks and Android 12+ refuses with
     *    ForegroundServiceStartNotAllowedException - so the one restart this app
     *    had was routinely never delivered.
     * 2. It is EXACT when the platform lets us ask for that. "Allow while idle"
     *    alarms are batched by the OS; an OEM that has just frozen the app can
     *    push an inexact one out by minutes, which reads as "the VPN is dead".
     * 3. It is RETRIED with a backoff, not fired once. MIUI kills the freshly
     *    restarted process too often enough that a single attempt loses the race;
     *    the count lives on disk (RuntimeFlag) so it survives exactly that kill,
     *    and the chain is cancelled and reset the moment a session connects.
     */
    /**
     * Ground truth for "is a session alive in THIS process right now?".
     *
     * The old test was `runJob?.isActive == true`, and it answered wrongly in both
     * directions:
     *
     * - It said NO for a tunnel that was up whenever the job had already returned
     *   or been replaced (a supervisor that exited, a lockdown TUN, a session
     *   adopted after a restart), so a recovery request dialled a SECOND engine on
     *   top of a running tunnel.
     * - It said YES for a session that was being torn down.
     *
     * Everything read here is in-process state that only this service writes, so it
     * cannot go stale across a process death - which is the situation the whole
     * recovery chain exists for, and the one where "nothing is running" is the
     * correct answer (the restart must reconnect).
     */
    private fun sessionIsRunning(): Boolean {
        val state = AetherController.state.value
        // A teardown in flight outranks the fields below: whatever they still hold
        // belongs to a tunnel that is on its way out.
        if (state is ConnectionState.Disconnecting || state is ConnectionState.Error) return false
        if (runJob?.isActive == true) return true
        if (tun != null || tunnelStarted) return true
        if (externalTransport != null) return true
        return state is ConnectionState.Connected ||
            state is ConnectionState.Launching ||
            state is ConnectionState.Connecting ||
            state is ConnectionState.Verifying ||
            state is ConnectionState.Reconnecting
    }

    /**
     * Makes the UI and the notification say what THIS service can actually prove,
     * instead of what either of them happened to remember (1.8.4).
     *
     * [AetherController.state] is in-process, so a rebuilt UI starts from Idle even
     * when the tunnel is fine - and the notification is a text string that any
     * start request re-posts, so it can be left on a transient line. A session the
     * service owns is the best evidence there is, so it wins: `Connected` if the
     * UI already knows, and `Connected` again if it had fallen back to Idle/Error
     * over a live tunnel.
     */
    private fun republishLiveState() {
        when (val published = AetherController.state.value) {
            is ConnectionState.Connected ->
                updateNotification(getString(R.string.state_connected))
            // Work in progress is the connect path's to report; it repaints its own
            // notification on every step, and rewriting it from here would only
            // fight it. Disconnecting outranks the tunnel fields below as usual.
            is ConnectionState.Launching,
            is ConnectionState.Connecting,
            is ConnectionState.Verifying,
            is ConnectionState.Reconnecting,
            is ConnectionState.Disconnecting,
            -> Unit
            is ConnectionState.Idle,
            is ConnectionState.Error,
            -> {
                DiagnosticsLog.i(
                    TAG,
                    "The screen said ${published.javaClass.simpleName} while this service owns a live " +
                        "session; republishing Connected so the app and the notification agree with the tunnel.",
                )
                AetherController.setState(ConnectionState.Connected("$SOCKS_HOST:$SOCKS_PORT"))
                updateNotification(getString(R.string.state_connected))
            }
        }
    }

    private fun scheduleTaskRemovalRecovery() {
        // A LIVE SESSION IS NOT A FAILED RECOVERY. This is the branch behind "the
        // app said the attempts ran out while the VPN was fine": swiping the task
        // arms the chain, MIUI leaves the process alone, and every alarm that then
        // landed on the still-running service re-armed an ATTEMPT - so the fifth
        // wrote "gave up after 4 attempts" over a healthy tunnel and stopped trying
        // for good. Nothing is being recovered here. Keep one cheap watchdog armed
        // (no attempt spent, no exact alarm) so an OEM kill later still has
        // something to fire, and let the session be.
        if (sessionIsRunning()) {
            // A swipe can still kill this very process a moment later: MIUI/
            // HyperOS' OneKeyClean does it even to a foreground VPN service. So
            // the FIRST thing armed here is a check that fires almost at once -
            // it is a no-op that costs no attempt when the process survived, and
            // it is what redials the tunnel seconds earlier when it did not. The
            // long watchdog is armed by that check itself.
            armTaskRemovalRecovery(
                if (AetherController.state.value is ConnectionState.Connected) {
                    POST_SWIPE_CHECK_MS
                } else {
                    TASK_REMOVAL_WATCHDOG_DELAY_MS
                },
                attempt = 0,
            )
            return
        }
        val attempt = RuntimeFlag.bumpRecoveryAttempts(applicationContext)
        if (attempt > TASK_REMOVAL_RECOVERY_DELAYS_MS.size) {
            // Bounded on purpose: after this many tries the phone has decided, and
            // hammering it would only burn battery. The "stay connected" wish is
            // left untouched, so the next real connect is unaffected.
            DiagnosticsLog.e(
                TAG,
                "Task-removal VPN recovery gave up after ${TASK_REMOVAL_RECOVERY_DELAYS_MS.size} attempts; " +
                    "this device is not letting the app restart itself (on MIUI/HyperOS: turn on " +
                    "\"Autostart\" for tvaVPN in the Security app).",
            )
            cancelTaskRemovalRecovery()
            return
        }
        armTaskRemovalRecovery(TASK_REMOVAL_RECOVERY_DELAYS_MS[attempt - 1], attempt)
    }

    /**
     * Arms the recovery alarm. [attempt] is 0 for the live-session watchdog and
     * 1..size for a real recovery attempt - the number only shapes the log line and
     * whether an exact alarm may be asked for.
     */
    private fun armTaskRemovalRecovery(delay: Long, attempt: Int) {
        runCatching {
            val alarm = getSystemService(ALARM_SERVICE) as AlarmManager
            val pending = taskRemovalRecoveryPendingIntent()
            val at = SystemClock.elapsedRealtime() + delay
            // canScheduleExactAlarms() exists from Android 12; below that, exact
            // alarms need no permission at all. When the user has not granted it
            // (Android 14+ withholds it from non-alarm apps), fall back instead of
            // throwing SecurityException. The watchdog never asks for exactness: it
            // guards a tunnel that is already up, so a late wake costs nothing while
            // an exact alarm once a minute would.
            val exactAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { alarm.canScheduleExactAlarms() }.getOrDefault(false)
            } else {
                true
            }
            val canBeExact = attempt > 0 && exactAllowed
            if (canBeExact) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
            } else {
                alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
            }
            if (attempt > 0) {
                DiagnosticsLog.w(
                    TAG,
                    "VPN recovery attempt $attempt/${TASK_REMOVAL_RECOVERY_DELAYS_MS.size} armed in ${delay}ms " +
                        "(exact=$canBeExact).",
                )
            } else {
                DiagnosticsLog.i(
                    TAG,
                    "Session is live; recovery watchdog armed in ${delay}ms (no attempt spent).",
                )
            }
        }.onFailure {
            DiagnosticsLog.e(TAG, "Could not schedule task-removal VPN recovery: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun cancelTaskRemovalRecovery() {
        runCatching {
            val alarm = getSystemService(ALARM_SERVICE) as AlarmManager
            alarm.cancel(taskRemovalRecoveryPendingIntent())
        }
        RuntimeFlag.resetRecoveryAttempts(applicationContext)
    }

    /**
     * A FOREGROUND start request, not a plain service start - see
     * [scheduleTaskRemovalRecovery]. getForegroundService() exists from API 26; the
     * old branch keeps the (unreachable with minSdk 26) pre-O path honest instead
     * of pretending no difference exists.
     */
    private fun taskRemovalRecoveryPendingIntent(): PendingIntent {
        val intent = Intent(this, AetherVpnService::class.java).setAction(ACTION_RESTORE_AFTER_TASK_REMOVED)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, TASK_REMOVAL_RECOVERY_REQUEST, intent, flags)
        } else {
            PendingIntent.getService(this, TASK_REMOVAL_RECOVERY_REQUEST, intent, flags)
        }
    }

    override fun onDestroy() {
        if (live === this) live = null
        runJob?.cancel()
        cleanupNativeOnly()
        stopCustom()
        // 1.3.1: the service can also die WITHOUT going through stopEverything -
        // task removal, a system kill, the user revoking VPN consent. Every one of
        // those left the widget showing whatever transient text it had last. The
        // tunnel is gone by the time we are here, so record Idle and repaint.
        // (WidgetStateCache would map a transient value to Idle on the next cold
        // read anyway, but a widget on a screen that is already visible does not
        // get a cold read - it gets nothing at all unless we paint it.)
        runCatching {
            AetherController.setState(ConnectionState.Idle)
            AetherTileService.requestUpdate(this)
            AetherWidgetProvider.updateAllWidgets(this)
        }
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    private fun buildNotification(text: String): android.app.Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AetherVpnService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, AetherApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_disconnect), disconnectIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        // A live session is the end of any recovery chain: drop the watchdog and
        // give the NEXT outage the full retry budget. Every path that publishes
        // Connected goes through here, so this cannot be forgotten.
        if (text == getString(R.string.state_connected)) cancelTaskRemovalRecovery()
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.notify(NOTIF_ID, buildNotification(text))
        // Keep the Quick Settings tile in sync with every state transition.
        AetherTileService.requestUpdate(this)
        // Keep the home-screen widget (feature merge) in sync too.
        // Cheap: returns immediately when no widget is placed.
        AetherWidgetProvider.updateAllWidgets(this)
    }

    companion object {
        /**
         * The local SOCKS5 port the device's traffic is forwarded to while a
         * session runs, 0 otherwise. The app itself is excluded from its own VPN,
         * so app-side downloads that must not leave on the bare network (the
         * custom-config subscription fetch) dial through this port instead.
         */
        @Volatile
        @JvmStatic
        var activeForwardPort: Int = 0
            internal set

        /** 1.8.0 (#134): how many times the VPN interface is asked for, and the base pause. */
        private const val TUN_ESTABLISH_TRIES = 3
        private const val TUN_ESTABLISH_RETRY_MS = 150L

        const val ACTION_CONNECT = "studio.cluvex.aether.CONNECT"

        /**
         * "Tell the screen and the notification what is actually true, and restore
         * the saved session if there is nothing left to tell" - sent by
         * [studio.cluvex.aether.core.AetherController.syncState] when the app is
         * opened over a process whose UI state did not survive (see
         * [republishLiveState]).
         */
        const val ACTION_SYNC_STATE = "studio.cluvex.aether.SYNC_STATE"
        const val ACTION_DISCONNECT = "studio.cluvex.aether.DISCONNECT"
        private const val ACTION_RESTORE_AFTER_TASK_REMOVED = "studio.cluvex.aether.RESTORE_AFTER_TASK_REMOVED"
        private const val TASK_REMOVAL_RECOVERY_REQUEST = 7419

        /**
         * Backoff between task-removal recovery attempts (milliseconds). The first
         * is fast enough to be invisible (the swipe and the restart blur into
         * one), the later ones ride out an OEM that keeps freezing the app for
         * tens of seconds after the swipe. Four attempts is deliberate: enough for
         * MIUI, short enough that a phone with no autostart permission simply
         * stops instead of waking the device all night.
         */
        private val TASK_REMOVAL_RECOVERY_DELAYS_MS = longArrayOf(1_500L, 8_000L, 25_000L, 90_000L)

        /**
         * Re-arm delay used when the chain lands on a session that is up or still
         * dialling. Nothing was lost, so this is a watchdog, not an attempt: it
         * costs no retry budget and asks for no exact alarm, because being a minute
         * late to a kill that never happened costs nothing.
         */
        private const val TASK_REMOVAL_WATCHDOG_DELAY_MS = 60_000L

        /**
         * How soon a live session is checked again after the task is swiped. Short
         * on purpose: the process may already be dying, and this alarm is the only
         * thing left that can bring the tunnel back without the user opening the
         * app.
         */
        private const val POST_SWIPE_CHECK_MS = 1_000L
        const val EXTRA_PROFILE = "profile"

        /**
         * The running service instance, or null when none is alive.
         *
         * Only the crash handler in [AetherApp] uses it, and only to promote the
         * service to the foreground when the framework complains that nobody did.
         * Cleared in [onDestroy], so it never keeps a dead Service reachable.
         */
        @Volatile
        var live: AetherVpnService? = null
            private set

        private const val NOTIF_ID = 0x4145
        private const val TAG = "vpn"
        private const val ZT_TAG = "zerotrust"
        private const val SOCKS_HOST = TunnelConfig.SOCKS_HOST

        // ------------------------------------------------------------------
        // 1.3.1, issues #27 and #52: these three were `const val`, i.e. the
        // number 1819 / 1825 / 1821 inlined at every use site. Android's Private
        // Space runs the app as another user but SHARES the network namespace,
        // so a second instance bound the same addresses and lost
        // ("Address already in use (os error 98)") before it ever tried a tunnel.
        //
        // They are now accessors over [PortLease], which is resolved once per
        // session in onStartCommand: the preferred port when it is free - so a
        // normal install is byte-identical in behaviour - and the next free one
        // when it is not. Everything in this file reads them unqualified and did
        // not have to change.
        // ------------------------------------------------------------------
        private val SOCKS_PORT: Int get() = PortLease.socks

        /** Where a chained session's SECOND stage listens (see connectExternal). */
        private val CHAIN_SOCKS_PORT: Int get() = PortLease.chain

        /** Where the DNS-capable Tor front listens (see connectTor). */
        private val TOR_FRONT_PORT: Int get() = PortLease.torFront

        /**
         * How long Tor may take to become usable.
         *
         * Minutes, not seconds, and deliberately so. A first bootstrap downloads a
         * directory consensus; on a network that blocks Tor the engine additionally
         * tries plainly for a while, asks bridgedb for bridges suited to the country
         * it appears to be in, and then works through them one transport at a time -
         * and a bridge only counts as working once a stream has actually opened
         * through it. Cutting that off early is how the 1.2.7 Tor backend earned its
         * reputation for hanging: it was not hanging, it was being killed halfway
         * through the one slow step Tor has.
         */
        private const val TOR_BOOTSTRAP_TIMEOUT_MS = 300_000L

        /**
         * The same budget, for a Tor that is allowed to fall back to bridges.
         *
         * The engine tries directly for `AETHER_TOR_BRIDGE_SECS` (360 s by
         * default) before it asks for bridges at all, so a 300-second app budget
         * guaranteed that the bridge fallback -- the only automatic escape on a
         * network that filters Tor -- could never once happen. The bridged budget
         * has to outlast that fallback plus a bootstrap through the bridge it
         * finds.
         */
        private const val TOR_BRIDGE_BUDGET_MS = 600_000L

        /**
         * How long the bootstrap percentage may stand still before the attempt is
         * abandoned.
         *
         * With bridges switched OFF a stalled bootstrap has nothing left to try,
         * so waiting out the whole budget only delays a failure the user could
         * already act on. With bridges permitted the stall IS the trigger for the
         * engine's fallback, so the patience has to cover it.
         */
        private const val TOR_STALL_DIRECT_MS = 45_000L
        private const val TOR_STALL_BRIDGED_MS = 420_000L

        /** Notification refresh while a Tor bootstrap is in progress. */
        private const val BOOTSTRAP_TICK_MS = 2_000L
        private const val MTU = TunnelConfig.MTU
        private const val MAX_RETRIES = 3
        private val BACKOFF = longArrayOf(2000L, 5000L, 10000L)

        /**
         * Upper bound for one blocking wait on the engine process (1.2.2).
         * The supervisor no longer polls; it parks on the process itself and
         * only wakes up this often to re-check its own cancellation state.
         */
        private const val SUPERVISOR_WAIT_MS = 60_000L

        /**
         * Consecutive one-second checks the external stage must fail before the
         * chained session is rebuilt (1.2.7). See connectExternal().
         */
        const val TRANSPORT_DEAD_CONFIRMATIONS = 5

        /**
         * Watchdog probe cadence while the tunnel is up.
         *
         * 1.2.8: 30 s -> 15 s. The probe now proves that bytes actually make the
         * round trip (see probeTunnelOnce), so a failure means something, and
         * waiting half a minute between meaningful checks is time the user
         * spends staring at a tunnel that says Connected and does nothing.
         */
        /** Least time the readiness gate gives a restarted engine to start serving. */
        private const val MIN_SERVE_WAIT_MS = 8_000L

        private const val WATCHDOG_INTERVAL_MS = 15_000L

        /**
         * Consecutive failed checks before the engine is restarted. 1.2.8: 3 ->
         * 2, for the same reason. Each check is already three round trips over
         * three different resolvers, so two failed checks is six independent
         * failures - plenty of evidence, and roughly half the dead air.
         */
        private const val WATCHDOG_FAIL_CYCLES = 2
        /** Only sustained extreme latency can trigger an automatic recovery. */
        private const val QUALITY_BAD_LATENCY_MS = 4_000L
        private const val QUALITY_BAD_CYCLES = 3

        /**
         * Attempts per watchdog check, rotating over anycast endpoints so one
         * blocked or slow target can never fake a dead tunnel (1.2.4 fix).
         */
        private const val PROBE_ATTEMPTS = 3

        /**
         * Probe destinations as `ip`, `port`, `sni`.
         *
         * ## ROOT CAUSE this fixes (1.2.8-r3) - the self-inflicted reconnect loop
         *
         * These used to be `1.1.1.1:53`, `1.0.0.1:53`, `9.9.9.9:53`: DNS over
         * **TCP port 53**. A large share of Psiphon exits refuse TCP/53 outright,
         * and the app's own front says so in the log:
         *
         * ```text
         * PsiphonSocksFront this server does not allow outbound TCP/53
         * Psiphon: LocalProxyError ... ssh: rejected: administratively prohibited
         * ```
         *
         * So on those exits EVERY watchdog check failed, forever, on a tunnel
         * that was carrying traffic normally. The 1.2.8-r2 field log has both
         * verdicts one second apart, which is the proof:
         *
         * ```text
         * 09:33:36.081 diag: device dns via socks5 udp = true
         * 09:33:36.353 diag: dns+http OK, exit ip=146.59.70.6 cc=PL   <- real paths: fine
         * 09:33:36.288 ssh: rejected: administratively prohibited      <- probe: refused
         * ...
         * 09:34:39.090 ping: Latency probe failed (viaTunnel=true): Connect timed out
         * 09:34:59.391 the Psiphon health watchdog (removed in 1.4.0) ... refused 6 different destinations in 45s
         * 09:34:59.396 PsiphonSocksFront udpgw session closed
         * 09:35:03.298 Rebuilding the session: the data path is wedged
         * ```
         *
         * The probe failed, the failures also convicted the exit as a filtering
         * server, the rotation dropped the udpgw association (killing every
         * UDP/QUIC flow on the device) and then the pipeline watchdog tore the
         * whole session down. On a cadence. Which is precisely what the user
         * reported for *every* app and site: ping spikes, it drops, it comes
         * back, it repeats - and why nothing with a long-lived stream (a live
         * dubbing session, a video) ever survived a minute.
         *
         * Port 443 is the one port every exit must allow, and a TLS handshake to
         * it is a genuine payload round trip through the data plane, which is
         * what the probe was supposed to be measuring in the first place. Each
         * target is also registered with the Psiphon health watchdog (removed in 1.4.0) so it can never count
         * as evidence against a server again, whatever port it lands on.
         */
        private val PROBE_TARGETS = arrayOf(
            Triple("1.1.1.1", 443, "cloudflare-dns.com"),
            Triple("8.8.8.8", 443, "dns.google"),
            Triple("9.9.9.9", 443, "dns.quad9.net"),
        )
        private const val PROBE_TIMEOUT_MS = 8_000
        private const val PROBE_RETRY_GAP_MS = 1_000L

        /**
         * Bytes the device data path must have carried since the previous check
         * for a failed probe to be dismissed as "busy, not broken".
         *
         * A wedged tunnel moves nothing at all; anything above idle keepalive
         * noise means the path works and the probe is the thing that is wrong.
         */
        private const val DATA_PATH_ALIVE_BYTES = 16 * 1024L

        /** How often a CHAINED session's full pipeline is probed end to end (1.2.8). */
        private const val PIPELINE_PROBE_INTERVAL_MS = 15_000L

        /** And how soon it is re-probed once a check has failed. */
        private const val PIPELINE_PROBE_RETRY_MS = 5_000L

        /** Consecutive dead pipeline readings before the session is rebuilt. */
        private const val PIPELINE_DEAD_CONFIRMATIONS = 2

        /**
         * How long to wait for the previous engine to release the local SOCKS5
         * port before starting a new one (1.2.2 protocol-switch fix).
         */
        private const val PORT_RELEASE_WAIT_MS = 3_000L

        /**
         * Cap for the FIRST attempt of a hand-picked protocol, so a throttled
         * network cannot hold the user on "Connecting" for the whole scan
         * budget before the hardened second pass is even tried.
         */
        private const val FIRST_PASS_MAX_MS = 75_000L

        /** MASQUE over HTTP/2: the TCP carrier pass, before the anti-DPI pass. */
        private const val QUICK_PASS_MAX_MS = 45_000L

        /** Cap for confirming a route the race or the ladder already proved. */
        private const val CONFIRM_MAX_MS = 60_000L

        /** Data time a race lane gets after its engine starts serving. */
        private const val LANE_TCP_GRACE_MS = 12_000L

        /** Poll period of the race's proof / quality-window loops. */
        private const val RACE_POLL_MS = 100L

        /** 1.5.0: how long Xray may take to open its local SOCKS5 port. */
        private const val XRAY_START_TIMEOUT_MS = 15_000L

        /** 1.5.0: automatic Xray restarts within one session before giving up. */
        private const val XRAY_MAX_RESTARTS = 5
        private const val MAX_FAILOVERS = 2

        /** 1.5.0: consecutive dead checks (1 s apart) before a custom session is rebuilt. */
        private const val CUSTOM_DEAD_CONFIRMATIONS = 5
    }
}

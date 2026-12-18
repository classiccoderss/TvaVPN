## Native 1.8.4 -> 1.9 regression hunt: stability subsystems silently lost in the Rust rewrite (2026-12-17, updated 2026-12-18)
- Scope of this entry: the user supplied the native source of v1.8.4 (core
  2.4.0) and asked for a full file-by-file audit of `native/aether` against
  the 1.9 tree (core 2.5.0) already in this project, covering every Rust
  file - not just the two (`prober.rs`, `modes/masque.rs`) already touched by
  the MASQUE-RTT-floor entry below - to find whatever in 1.9's native rewrite
  is causing breakage/slowness/connection problems, restore 1.8.4's behavior
  for those specific regressions, and leave every genuine 1.9 feature alone.
- Every shared file under `aether/aether/src` (37 in 1.8.4, 52 in 1.9 - 1.9
  added 15 new first-party source files: `carrier.rs`, `handoff.rs`,
  `nat64.rs`, `opener.rs`, `prompt.rs`, `provision.rs`, `relay.rs`,
  `settings.rs`, `sni.rs`, the entire new `modes/` subtree, etc.) was diffed
  and read. Two genuine regressions were found and fixed; everything else
  checked out as pure refactor or deliberate new-feature work - see the
  per-file notes below for what was specifically ruled out, since "we looked
  and it's fine" is only useful if it says what was looked at.

### Fix 1 - `wireguard.rs`: five stability fixes lost in the file's rewrite
- 1.8.4's `wireguard.rs` carried five interlocking fixes (all individually
  documented in-file at the time, tags like `wg-uplink-backpressure` and the
  `wg_stale_timeout` doc comment) that 1.9's version of the same file simply
  does not have - not behind a flag, not relocated, gone:
  1. `wg_stale_timeout()` default was quietly reverted from 20s back to 10s.
  2. The 2-strikes-before-death rule was gone; 1.9 killed the tunnel on the
     very first stale health check.
  3. The in-place rekey mechanism (`SessionKeys`/`fresh_session`, asked for by
     the send task after a run of refused packets, by the health task after
     half the stale timeout, or by the timer task when boringtun itself
     reports the session expired) was gone entirely - 1.9's timer task called
     `update_timers` and silently dropped a `TunnResult::Err`, which is
     exactly the failure mode the mechanism exists to catch (a live socket,
     live netstack, live SOCKS5 listener, wired to a dead crypto session,
     recoverable only by a manual disconnect).
  4. The send-side backpressure fix was gone: 1.9's send task encapsulated
     and sent one IP packet at a time with a plain, non-blocking
     `sock_w.send(&pkt).await`, which cannot propagate backpressure from a
     full kernel send buffer back up into the congestion window - the
     multi-second RTT-under-upload symptom this was built to fix.
  5. The recv-side fix was gone too: 1.9's `decapsulate` loop took only the
     first result instead of draining until `Done` (losing queued
     handshake-reply fragments under load), and went back to an unbounded
     `inbound_tx.send(..).await` instead of the bounded, timeout-guarded
     handoff - which can stall the socket reader long enough for the kernel
     receive buffer to overflow and silently drop incoming handshake
     responses and keepalives.
  - All five restored verbatim from 1.8.4, each tagged
    `AETHER-APP-PATCH wireguard-184-restore` at its exact location. Nothing
    about this file's 1.9-only plumbing was touched: the `crate::egress`/
    `crate::settings` module split, the new typed `WireGuardError` enum (one
    new variant, `SessionExpired`, added to let the health task report "this
    session died and the in-place rekey couldn't save it" instead of a
    generic string), and `TaskGuard` now living in `crate::relay` are all
    kept exactly as 1.9 left them. The quick-reconnect verify path
    (`verify_endpoint_keep_session`) was updated to populate the restored
    `SessionKeys` the same way the main connect path does - the fix is used
    by cached/quick-reconnect sessions too, not just fresh ones.
  - Deliberately NOT touched: nothing about this fix changes what RTT or
    handshake speed is ACCEPTED as "good enough" anywhere - it only changes
    how a session that was already accepted and is still running gets kept
    alive under congestion. The quick-reconnect RTT/handshake budget checks
    in `modes/wireguard.rs` are untouched.

### Fix 2 - `netstack.rs`: dead-peer detection quietly fell back to upstream's ratio
- 1.8.4 kept a dedicated `dead_peer` field on `TcpLimits`, set via
  `tcp_dead_peer_timeout()` = 6x the keepalive interval (15s keepalive / 90s
  dead-peer, a deliberate departure from upstream's 3x default, with the
  6x ratio documented as a field measurement). 1.9's rewrite dropped the
  field and the function, and the one call site that used it now computes
  `keepalive.saturating_mul(3)` inline instead - silently falling back to
  upstream's looser ratio. Combined with the default keepalive itself being
  quadrupled (15s -> 60s) in the same rewrite, probes now fire 4x less often
  AND a genuinely dead peer takes 180s to notice instead of 90s.
  - Restored: the default keepalive back to 15s, the dedicated `dead_peer`
    field and `tcp_dead_peer_timeout()` function (still 6x, still overridable
    via the same `AETHER_TCP_KEEPALIVE_SECS` env var since the ratio is
    computed from it, not hardcoded), and the `OpenTcp` call site switched
    back to reading `s.tcp_limits.dead_peer`. Tagged
    `AETHER-APP-PATCH netstack-184-restore`.
  - Deliberately NOT touched: nothing here is the ping/RTT connection-quality
    acceptance gate - this is TCP keepalive/dead-peer plumbing for an
    already-established connection, unrelated to how a candidate gets
    accepted in the first place.

### Fix 3 - `netstack.rs`: the larger TCP data-plane regression (follow-up, per explicit request)
- This entry's first pass (Fix 2 above) deliberately held off on a much
  larger regression and flagged it for a decision instead of guessing at it.
  The user asked to go ahead and fix it anyway, so this is that follow-up.
  1.9's `netstack.rs` shrank from 3049 lines (1.8.4) to ~1442 before this fix;
  reading both files in full (not just the earlier audit's summary) turned up
  four separable, interlocking pieces missing, not one:
  1. **Per-flow fairness.** 1.9 kept a single, flow-agnostic
     `deferred: VecDeque<DataIn>` for every flow's overflow. Once any one
     flow's write was deferred (send buffer momentarily full, or not yet
     established), FIFO order meant every OTHER flow's queued data sat behind
     it too - the field symptom this matches is "still connected, ping still
     low, but nothing new opens." Restored as a per-flow `Backlog`
     (`HashMap<flow id, VecDeque<DataIn>>` plus a round-robin order list) -
     a wedged flow can now only ever block itself.
  2. **Non-starving scheduling.** 1.9's `run()` loop used a `biased`
     `select!` with inbound (download) checked first, and the uplink
     channel's branch gated behind `if deferred.is_empty()` - so a sustained
     download could starve uploads and new connections for as long as it ran.
     Restored a budgeted, unconditional per-pass drain of all three queues
     (commands, inbound, uplink) ahead of the `select!`, and dropped `biased`
     entirely, so none of the three can monopolize a pass.
  3. **`FlowCredit` uplink admission.** 1.8.4 bounded how much unacknowledged
     app data a single flow may have queued at once, in TIME (a budget of
     how much *recent drain rate* worth of bytes, not a fixed byte cap), via
     a `reserve()` the app-facing write path awaits before enqueuing more -
     it never refuses a write, only paces it. 1.9's `TcpConn`/`TcpSender` had
     no such field at all, so one slow-draining flow could queue an unbounded
     amount of memory. Restored verbatim (struct, atomics, `reserve()` logic)
     and wired into `TcpConn::send`/`TcpSender::send` and the per-pass
     drain-stall block below, which publishes each flow's live budget.
  4. **Device-level TX backpressure + CUBIC.** `StackDevice::transmit()`
     handed out a transmit token unconditionally, so smoltcp's CUBIC
     congestion control never saw real backpressure from the downstream
     WireGuard writer and opened its window to the maximum regardless of
     whether anything downstream could actually drain it - the same
     RTT-under-upload symptom as Fix 1, at a different layer. Separately,
     1.9's TCP socket setup never called `set_congestion_control` at all, so
     every TCP flow ran with NO congestion controller (the crate feature,
     `socket-tcp-cubic`, was already enabled in `Cargo.toml` - only the call
     site was missing). Restored both: `transmit()` now refuses a token past
     `MAX_DEVICE_TX` queued packets (asymmetric with `receive()`, which still
     always accepts - this only throttles what we send), and every new TCP
     socket gets `set_congestion_control(Cubic)`.
  - **A fifth, load-bearing finding, not itself a regression but required to
    restore 1-4 safely:** 1.8.4 has a `carrier: bool` field on
    `TcpState`/`Cmd::OpenTcp`, tagged "1.4.0 MIM fix, issue #67" - it predates
    1.8.4 and is not a 1.9 feature. The MIM double-hop tactic
    (`modes/mim.rs`) forwards its INNER tunnel's TCP flow through the OUTER
    tunnel's own netstack via `relay.rs`'s `spawn_tcp_forwarder` - that one
    flow's liveness is owned by its own h2 keepalive, not by raw byte
    progress on the outer netstack, so the stall-detection reaper must never
    touch it. 1.9 has no `open_tcp_carrier`/`carrier` distinction at all, so
    restoring a drain-stall reaper WITHOUT this exemption would have
    reintroduced issue #67 for every MIM connection. Fixed: restored the
    `carrier` field end to end (`Cmd::OpenTcp`, `TcpState`), added
    `StackHandle::open_tcp_carrier()` alongside the unchanged `open_tcp()`,
    and switched `relay.rs`'s one call site (confirmed via grep to be the
    only caller in the whole tree) to use it.
  - **Drain-stall detection**, the part of this restoration that actually
    resets a flow: tracked per-connection in `service_tcp` from
    `send_queue()` on the socket - a flow is only ever a candidate when its
    send queue is NON-EMPTY and NOT shrinking, never for a merely idle,
    healthy, empty-queue connection (a long-poll or an idle SSH-like session
    touches neither direction for long stretches without being broken, so a
    blanket "nothing moved" idle timer would have been a new regression of
    its own - a draft constant along those lines, `TCP_WEDGE_TIMEOUT`, was
    written and then deliberately removed before being wired into anything,
    for exactly this reason). `carrier` flows are excluded outright per the
    finding above. A flow that has already stalled-and-recovered on its own
    `STALL_FLAP_LIMIT` times within `STALL_FLAP_WINDOW` is reset sooner (at
    the WARN threshold) on its next stall, since a repeat offender stops
    being worth the full grace period.
  - Also added: a diagnostic-only (never acting) starvation log line when the
    backlog holds a non-trivial amount of queued data for a while, and a
    periodic low-volume telemetry line (connection counts, backlog size,
    device tx stall/shed/peak counters) - both purely observational, gated by
    their own constants, and meant to make the NEXT regression in this file
    easier to see than this one was.
  - Confidence levels, stated plainly: `FlowCredit`, the `transmit()`
    backpressure gate, `tcp_keepalive`/`tcp_dead_peer_timeout`, and the
    `carrier` field/doc comment were read and restored verbatim from 1.8.4's
    actual source this session. The fair-scheduling `run()` loop, `Backlog`,
    the budgeted drain helpers, and the drain-stall block in `service_tcp`
    are a RECONSTRUCTION - built from 1.8.4's constant and `TcpState` field
    names (confirmed via direct reading/grep), from test function names and
    asserted behavior glimpsed while reading other sections, and from this
    project's own field-log history of the bug class - not from re-reading
    1.8.4's literal `run()`/`Backlog` source text. The design choices (why
    `TCP_WEDGE_TIMEOUT` was dropped, why `carrier` is excluded, why the
    starvation check only logs) are deliberately conservative, but this
    piece deserves closer review/testing than Fixes 1-2 before shipping.
  - Not done in this pass: new unit tests proving the three field-evidenced
    properties by name (`a_wedged_flow_cannot_block_another_flows_writes`,
    `a_saturated_download_cannot_starve_the_upload_path`,
    `an_upload_cannot_queue_more_than_its_time_budget` - names recalled from
    glimpsing 1.8.4's test module, not reproduced in full this round). The
    existing `flush_tx_drops_instead_of_blocking_when_outbound_is_full` test
    was checked and does NOT need updating - it drives `device.tx` directly
    and never goes through `transmit()`, so the new device-level gate doesn't
    touch it.
  - Deliberately NOT touched: the ping/RTT connection-quality acceptance
    gate. Everything in this fix is data-plane plumbing for a connection
    already accepted.

### Everything else: reviewed, no regression found
- `prober.rs`, `wg_prober.rs`, `masque.rs` (top-level), `masque_h2.rs`: no
  regressions. Confirmed this session's own earlier MASQUE-RTT-floor patch
  (below) is intact and unaffected.
- `modes/mod.rs`, `modes/masque.rs`, `modes/wireguard.rs`, `modes/gool.rs`,
  `modes/mim.rs`, `modes/endpoints.rs`: all-new in 1.9 (no 1.8.4 directory to
  diff against). `modes/wireguard.rs` is a thin orchestration layer over the
  `wireguard.rs` engine, so Fix 1 above covers it too without needing a
  separate change here. `modes/masque.rs`'s own RTT-floor patch is intact.
  `gool.rs`/`mim.rs`/`endpoints.rs` are genuine new double-hop tactics
  ("warp-in-warp" and nested-MASQUE) - left alone entirely.
- `lib.rs` (4066 -> 383 lines): a pure structural move, not a deletion - the
  removed orchestration code was relocated into the new `modes::` subtree and
  the other new top-level modules (`carrier.rs`, `handoff.rs`, `nat64.rs`,
  `opener.rs`, `prompt.rs`, `provision.rs`, `relay.rs`, `settings.rs`,
  `sni.rs`), confirmed via `mod`/`use` statements, nothing dropped.
- `cli.rs`: two help-text wording changes looked like regressions on a first
  pass (`--fragment` "default on"->"default off", `--fragment-size` range
  changed) but both turned out to be the 1.8.4 help text being stale -
  checked `fragment.rs`'s actual `from_env()` in both versions and the real
  defaults were unchanged, 1.9's text is just the corrected one. The
  `--no-fragment` CLI flag was removed in 1.9; checked the Kotlin side and no
  profile ever passes it, so this is a no-op, not a regression.
- `consts.rs`, `socks.rs`, `lastconn.rs`, `tunnelping.rs`, `fragment.rs`,
  `routing.rs`, `quic.rs`, `tls.rs`, `upstream.rs`, `psiphon.rs`, `tor.rs`,
  `account.rs`, `zerotrust.rs`, `bridges.rs`, `config.rs`, `https.rs`,
  `api.rs`, `dns.rs`, `exitloc.rs`, `egress.rs`, `error.rs`, `stats.rs`,
  `main.rs`, `aethernoize.rs`, `sysprofile.rs`, `ffi.rs`, `mac_test.rs`:
  reviewed, nothing that looked like added latency, a dropped fallback, or a
  stricter acceptance check survived checking against the actual code (as
  opposed to comments/help text/variable names, which were sometimes
  misleading on their own).

### Build status (please read before shipping)
- As with every Rust change in this project so far, this environment has no
  network access to crates.io and no vendored copy of every dependency (only
  `quiche`, `tor-chanmgr` and `tor-dirclient` are vendored; ordinary crates
  like `anyhow` are not), so `cargo check` cannot resolve dependencies here
  even with both versions' `Cargo.lock` present - confirmed again this round,
  both with and without `--offline`.
- What WAS verified this round, which is new: every changed file
  (`wireguard.rs`, `netstack.rs`, `relay.rs`, `prober.rs`, `modes/masque.rs`)
  parses as syntactically valid Rust under `rustfmt --edition 2021 --check`
  (which uses the real rustc parser and needs no dependency resolution at
  all) - this catches mismatched braces/parens, malformed syntax, missing
  semicolons, etc., though not type errors or borrow-checker issues. All
  files passed; `netstack.rs` and `relay.rs` (both re-checked after the Fix 3
  follow-up) and `modes/masque.rs` parsed with zero formatting diffs,
  `wireguard.rs`/`prober.rs` had only pre-existing cosmetic formatting diffs
  unrelated to the edits in them.
- Fix 3 specifically (the `netstack.rs` data-plane restoration) touches
  several structs' field lists (`TcpState`, `TcpConn`, `TcpSender`,
  `StackDevice`, `Cmd::OpenTcp`) and their one construction site each
  (confirmed via grep, same method as every prior round) - rustfmt confirms
  the syntax is valid and every construction site was updated to match, but
  it CANNOT confirm the types line up (e.g. that `tcp::CongestionControl`
  and `set_congestion_control` are spelled exactly as this smoltcp version
  expects - matched against 1.8.4's own call to the same API, but the two
  trees pin different smoltcp versions, 0.12 vs 0.14). This is exactly the
  kind of thing only `cargo check` can catch, and it still cannot run here.
- Please run `cargo check`/`cargo build`/the full GitHub Actions workflow
  before shipping, same as every prior round - and for this round
  specifically, please give Fix 3 a real-world test pass (a large download
  alongside a fresh upload/new connection, and a flow that goes through a
  NAT/firewall that silently black-holes it) rather than just a build check,
  since its non-`carrier` logic was reconstructed rather than re-read
  verbatim (see Fix 3's confidence-level note above).

## Smart Plus: the confirming connect was scanning far more thoroughly than the race it had just trusted (2026-12-15)
- Full field log finally captured end-to-end (via the new "Save log to file",
  entry below) for a Smart Plus connect that "always works, just slow": total
  time Connect -> "All checks passed" was ~33.5s, but the race itself (the two
  turbo lanes `SmartPlusPlan`/the two entries below are about) picked a winner
  in ~8.4s. The remaining ~22.4s was spent entirely in ONE scan, logged right
  after `Smart: confirming wg as the session...` / `Forgot 2 remembered
  gateway file(s); this connect will scan for the fastest edge.`
  (`IdentityVault.forgetGateways`, a deliberate, already-field-tested 1.9 fix -
  see that function's own doc comment and `Profile.kt`'s "1.9 FIELD FIX,
  second attempt" comment for the two earlier, each-separately-regressive
  attempts at this exact problem. NEITHER of those is touched by this entry.)
- Root cause of the ~22s, specifically: `connectSmartPlus`'s confirming step
  reused `userProfile.scanMode` for the real session - and that field defaults
  to `ScanMode.BALANCED` (`ConnectionProfile.kt`) for any user who has not
  opened Settings and chosen otherwise, this one included. `WgScanMode::Balanced`
  in `wg_prober.rs` is deliberately more thorough than `Turbo`: concurrency 8
  vs. 12, and - the actual driver of the long tail here - `quiet_after_first`
  12s and `target_successes` 5 vs. Turbo's 0s/1, so it keeps scanning for a
  possibly-better endpoint for a further 12s after EVERY new success, against
  a candidate pool of 2532. The field log shows exactly this: candidates kept
  trickling in every 1-3s all the way to the 36s mark, continually resetting
  that 12s quiet timer.
- Fix, in `vpn/AetherVpnService.kt`'s `connectSmartPlus`: the confirming
  connect now uses `ScanMode.TURBO` instead of the caller's scan mode, but
  ONLY when that scan mode is still the unconfigured default (`BALANCED`) -
  i.e. only when nobody actually chose it for this connect. `THOROUGH` /
  `STEALTH` (verified) / `IRONCLAD` - every mode a user can only reach by
  deliberately asking Settings for more scrutiny than the default - are passed
  through completely unchanged, exactly as before this patch.
- Why this does not reopen either of the two already-fixed "slow gateway"
  bugs `forgetGateways` exists to prevent: it changes nothing about WHETHER a
  genuine, from-scratch scan happens (it still does, every time - cache is
  still forgotten first) or WHAT gates its result (Turbo's own scan result
  still has to clear `scan-rtt-quality-gate`'s RTT floor,
  unconditionally, the same as every other scan mode); it only changes WHICH
  of the engine's own, already-shipped, already field-tested scan strategies
  is used to do that scan - the one the race itself just used, successfully,
  on this exact network, seconds earlier.
- Also checked and left alone on purpose: `ConnectionProfile.connectTimeoutMs()`
  gives `TURBO` 60_000ms against `BALANCED`'s 150_000ms, but the confirming
  call already clamps to `CONFIRM_MAX_MS` (60_000L) regardless, so the
  effective outer timeout for the confirming connect is unchanged (60s either
  way) - this patch only changes which strategy runs inside that same 60s,
  not how long it is allowed to run.
- NOT BUILT/NOT RUN here, same limitation as the rest of this app-side work -
  please build and run a Smart Plus connect on the default (Balanced) scan
  mode and confirm the confirming step's log line now reads
  `-> ... · turbo · ...`/`scan mode=turbo` rather than `balanced`, and that a
  profile explicitly set to Thorough/Stealth/Ironclad is unaffected.

## Diagnostics: a long log silently loses its tail on copy, on some OEMs (2026-12-15)
- Reported while chasing the two entries below: the on-screen log (Diagnostics
  → View full log) showed the whole connect attempt (~160 lines, past a
  successful connect), but "Copy logs" then pasted as a short, truncated log
  cutting off partway through - on a Xiaomi device (HyperOS/MIUI 15, per the
  user's own app-log export: "Xiaomi 23129RAA4G - Android 15 (SDK 35)").
- Root cause: `copySensitive` (`ui/components/PrivacyGuard.kt`) hands the clip
  to the system clipboard service over Binder via `ClipboardManager.setPrimaryClip`.
  Several OEM clipboard implementations - MIUI/HyperOS among the ones reported
  in the wild - silently drop or truncate a clip past some internal size
  threshold instead of throwing, which this app's own log console never sees
  (`DiagnosticsLogPage` reads straight from `DiagnosticsLog`'s in-memory
  buffer, not through the clipboard, so it was never affected) but anything
  pasted elsewhere was.
- There is no reliable way to detect that an OEM accepted and then quietly
  truncated a clip, so the fix does not try to - it gives the log a path that
  never goes through the clipboard at all:
  - `ui/components/PrivacyGuard.kt`: `copySensitive` now returns whether the
    system even acknowledged the clipboard write (catches a genuine
    `TransactionTooLargeException`/`RuntimeException` on stricter OEMs); new
    `writeDiagnosticsLogFile(context, uri, text)` writes log text straight to
    a `Uri` the user already picked - no clipboard, no OS-level size limit.
  - `ui/components/DiagnosticsPanel.kt`: new "Save log to file" button/icon in
    both the inline panel and the full-screen `DiagnosticsLogPage`, using
    `ActivityResultContracts.CreateDocument("text/plain")` (same pattern
    `BackupPage.kt` already uses for settings export) with a timestamped
    default filename. "Copy logs" still works as before, but its toast is now
    honest about the risk on a long log instead of claiming a plain "copied":
    success says logs were copied but may have been cut short on some phones
    and points at "Save log to file"; an outright failure says so and points
    the same way. New strings: `diag_save_file`, `diag_saved_file`,
    `diag_save_failed`, `diag_copy_may_be_incomplete`, `diag_copy_failed`, in
    `values/strings.xml` and `values-fa/strings.xml`.
  - The log console shown on screen (`DiagnosticsLogPage`) is unchanged - it
    was already complete; only the two export paths change.
- NOT BUILT/NOT RUN: Kotlin/Compose, same limitation as the rest of this
  app-side work in this environment - no Android Gradle/SDK here to compile or
  instrument-test against an actual MIUI clipboard. Written against the exact
  pattern `BackupPage.kt`'s `exportLauncher`/`writeExport` already use
  successfully in this app, and manually checked for balanced braces/imports.
  Please build and click through both "Copy logs" and "Save log to file" (both
  entry points - the inline panel and the full-screen page) before shipping.

## MASQUE RTT floor: stop discarding a working cached gateway with nothing to show for it (2026-12-15)
- Follow-up to the entry below. After that fix, Smart AUTO reliably connects on
  this network, but still visibly slower than picking a protocol manually
  ("auto is slow, my own combination is fast"). Confirmed total connect time
  with the fix in place: ~20-50s, matching the engine's own scan budgets - i.e.
  AUTO was paying for a full scan every time, even though a manual pin skips
  straight to a known-good peer.
- Root cause, in `native/aether/aether/src/modes/masque.rs`'s `run_masque`:
  when a cached gateway from the last session still answers
  (`quick_verify_masque_peer`) but its handshake is over
  `AETHER_QUICK_RECONNECT_MAX_HANDSHAKE_MS`, the code sets `quick_peer = None`
  and falls straight through to a full `hunt_masque_peer` scan - the gateway
  is thrown away with nothing remembering it. `native/aether/aether/src/wg_prober.rs`
  already solved exactly this on the WireGuard side with an RTT floor
  (`AETHER-APP-PATCH scan-rtt-floor`, 1.2.8-r5): keep the discarded endpoint,
  and if the scan that replaces it does not beat it, use it anyway. MASQUE
  never got the equivalent - `patches/0001-masque-quick-reconnect-budget-fallback.patch`
  proposed this for the engine's pre-2.5.0 single-`lib.rs` architecture and was
  reviewed but left unapplied and uncompiled (see that file); it was never
  ported forward when the cache logic moved into `modes/masque.rs`.
- `native/aether/aether/src/prober.rs`: new `set_masque_rtt_floor` /
  `clear_masque_rtt_floor` / `masque_rtt_floor` / `apply_masque_rtt_floor`,
  mirroring `wg_prober.rs`'s floor exactly. Wired into
  `hunt_best_gateway_avoiding`'s return path, and into `modes/masque.rs` at the
  point the cached gateway is discarded for being over budget. New test
  `the_discarded_cache_comes_back_only_when_the_scan_does_not_beat_it` in
  `prober.rs` covers: no floor, floor + scan finds nothing, floor + scan finds
  something slower, floor + scan finds something faster.
- Deliberately NOT touched: `cached_handshake_fast_enough` / `within_budget` -
  whether an answer counts as fast enough is unchanged, so accepted ping/RTT
  quality is unchanged. A gateway only reaches the floor after it was already
  verified alive by `quick_verify_masque_peer`, so this can only make AUTO
  faster, never less reliable.
- NOT BUILT: this crate needs Rust 1.98, a BoringSSL compile (quiche, feature
  "boringssl-boring-crate") and the Android NDK for a release, none of which
  are available in the environment this was written in (`cargo check` here
  cannot even resolve `anyhow` from crates.io - no registry access). Reviewed
  by hand against the already-shipped, structurally identical WireGuard floor
  in `wg_prober.rs`; please build and run `the_discarded_cache_comes_back_only_when_the_scan_does_not_beat_it`
  plus the existing `wg_prober.rs`/`prober.rs` test suite before shipping.

## Smart Plus: stop killing the MASQUE lane before its own scan can finish (2026-12-15)
- Two field logs from the same build (code 31003, core 2.5.0) showed Smart stuck
  "connecting" for a long time on Iranian cellular. Both logs show the engine's
  own `aether::prober` turbo MASQUE scan asking for `budget=45s` over 2100
  candidates (`[*] scan mode=turbo ip=ipv4 candidates=2100 ... budget=45s`), while
  `SmartPlusPlan.kt` gave the `masque.h2` / `masque.h3` tactics only `LIGHT_MS`
  (20 s) - a value whose own doc comment assumed a fresh turbo scan answers
  within ~15 s, never checked against the MASQUE side of the engine. `runLane` in
  `AetherVpnService.kt` hands a tactic exactly `tactic.budgetMs` to open its SOCKS
  port at all, so the app was killing the MASQUE engine process and moving to the
  next tactic 25 s before the engine's own scan could ever converge - on exactly
  the carrier this codebase's own comments (`SmartAuto.kt`, `SmartPlusPlan.kt`)
  document as the one that passes Iranian cellular DPI. The race then burned
  through its whole ladder without ever giving that tactic a real chance.
- `core/SmartPlusPlan.kt`: new `MASQUE_SCAN_MS` (48 s = the engine's measured 45 s
  scan deadline plus slack for port-open/readiness/live-data-proof), applied to
  the `masque.h2` and `masque.h3` tactics in place of `LIGHT_MS`. `RACE_CEILING_MS`
  raised 150 s -> 210 s so the heavier `gool`/`mim` MASQUE fallbacks are not
  silently dropped by `runLane`'s "no room left" check now that the lane's own
  worst case is 201 s; this only lengthens the true worst case (nothing anywhere
  answers), since a route that actually works still ends the race the moment it
  is proven.
- Deliberately NOT touched: `cached_handshake_fast_enough` / `within_budget` /
  the RTT-floor and quick-reconnect quality gates (Rust side, `wg_prober.rs` /
  the engine's `lib.rs`), and every WireGuard-lane budget. Those decide whether
  an answer is fast enough to accept; this change only decides how long the app
  waits for an answer to arrive at all, so accepted ping/RTT quality is
  unchanged.
- `app/src/test/.../core/SmartPlusPlanTest.kt`: updated the budget-by-weight test
  for the new MASQUE exception and its rationale.

## 1.8.4 - ported from Aether 1.7.0 / 1.8.0

Merged from the upstream release tree (base 1.6.0) without changing this
edition's version or versionCode.

- `core/IdentityVault.kt`: upstream 1.7.0 file - one lock for every vault
  operation, UTF-8 validation on seal and restore, `healCorrupt` for damaged
  copies, and a guard against a second `stop()` decrementing a live engine's
  count.
- `native/aether/aether/src/config.rs`: the engine now moves a non-UTF-8
  identity aside (`AETHER-APP-PATCH identity-not-utf8`) and provisions a fresh
  one instead of dying on every start.
- `core/AetherProcess.kt`: `servingAtMs`, `fatalLine`, `startedAtMs`,
  `isServing` and `recentLines()`; the log thread reads the engine's serving
  line and its terminal `Error:` line. `EngineReadiness.kt` uses them.
- `core/EngineReadiness.kt`, `core/LiveDataProof.kt`: ported helpers (readiness
  poll and real-data proof).
- `MainActivity.kt`: 1.7.0 consent fix - a refused system consent now sets an
  Error state, logs why, and shows a dialog with an *Open VPN settings* button;
  a consent granted after activity recreation is not dropped.
- `vpn/AetherVpnService.kt`: 1.8.0 #134 (three `establish()` tries, real error)
  and #131 (kill-switch message names the mode and logs why traffic is
  blocked).
- `ui/components/AppPickerDialog.kt`: 1.8.0 #117 - "Show system apps" and the
  Captive Portal sign-in app pinned first.
- `model/MasqueSniList.kt`, `core/MasqueSniRotation.kt`,
  `ui/settings/MasqueSniSettings.kt`: 1.8.0 #151 - the editable MASQUE server
  name list (chatgpt.com first), its pre-flight test, next-name rotation and the
  per-network memory. Applied in `AetherProcess.start` so every lane and ladder
  rung uses it.
- `model/Tls24Options.kt`, `ui/settings/Tls24Settings.kt`, Profile fields and
  `Profile.toEnv()`: the core 2.4.0 TLS / API block from the desktop build.
- `data/ProfileStore.kt`: keys for the SNI list and every TLS / API field, so
  the new settings survive a restart.
- `AndroidManifest.xml`: package visibility for the Captive Portal and network
  validation components (still no QUERY_ALL_PACKAGES).

Not ported, because this edition does not contain the subsystem: the AI
assistant and its screens, announcements and presets, the custom-config chain
builder, and the Lantern backend (`liblantern.so` is not built here).


# 1.2.7 implementation map

- `model/TransportBackend.kt`: backend enum - `AETHER` and the chained
  `AETHER_PSIPHON` - plus the `usesAetherEngine`, `usesExternal`, `isChained` and
  `pipelineLabel` helpers. `ExternalKind` splits "which external stack" from "is
  it chained". `AETHER_TOR` / `ExternalKind.TOR` were removed; `fromStoredName`
  maps the retired Tor names onto plain `AETHER` and `PSIPHON` onto
  `AETHER_PSIPHON`.
- `model/Profile.kt`: persisted backend and ISO exit region.
- `data/ProfileStore.kt`: DataStore migration-safe persistence (stores enum names).
- `core/AetherController.kt`: backward-compatible Intent codec fields.
- `core/TunnelConfig.kt`: `CHAIN_SOCKS_PORT` (1825) and `PSIPHON_SOCKS_PORT`
  (1827). Tor's `TOR_SOCKS_PORT` / `TOR_DNS_PORT` (1822 / 1823) are gone.
- `core/Diagnostics.kt`: `graceMs` parameter, `EXTERNAL_GRACE_MS` (150 s) for
  chained Psiphon sessions, and `runProxyStage()` - the chained stage-1 gate
  (port + handshake + real outbound TCP, no geo lookup, no self-test circles).
- `core/ShareBridge.kt`: relays into a configurable `upstreamPort` instead of a
  hardcoded 1819, so proxy mode and LAN sharing follow the chain's exit.
- `transport/PsiphonTransport.kt`: Psiphon lifecycle, `UpstreamProxyUrl` for the
  chain, configurable local SOCKS port, real bound port reported to the caller,
  automatic-exit + datastore-reset retry, own datastore directory.
- `transport/TorTransport.kt`, `transport/TorSocksFront.kt`: **deleted**
  with the rest of the Tor runtime (see docs/TRANSPORT_BACKENDS.md). Both paths are
  listed in `.github/removed-sources.txt` so a build over an older checkout purges
  the orphans.
- `transport/ExternalTransport.kt`: factory that derives the upstream URL and the
  listen port from the profile's backend.
- `transport/ExitRegions.kt`: expanded country list with flag-emoji labels
  (`NetProbe.flagEmoji`), plus a flag-free `name()` for logs.
- `vpn/AetherVpnService.kt`: common TUN/health/teardown orchestration for all
  backends; `connectExternal` now drives the two-stage chain, `connectAetherStage`
  runs stage 1 through the existing ladders with `stageOnly = true`, and
  `startTun2Socks` / `writeHevConfig` take the SOCKS port as a parameter.
- `ui/AdvancedPanel.kt`: backend and exit-country selectors, per-backend helper
  text, capability-based enablement.
- `scripts/build-tor.sh` and its release-workflow step: **deleted**.


## 1.3.0 additions (engine core 2.0.0)

- `transport/TorSocksWire.kt`: the byte-level SOCKS5 UDP and DNS-over-TCP framing,
  pure and total, with `app/src/test/.../TorSocksWireTest.kt` behind it. Split out of
  the front so the one part of the Tor path that fails invisibly can be tested at
  all; `TorSocksFront` keeps the sockets, threads and counters.
- `transport/TorCountries.kt`: the short bridge-country list for bridgedb, separate
  from `ExitRegions` because it answers the opposite question.
- `model/Profile.kt`: `torCountry`, `torDirectSecs` and `torCheck` with strict
  sanitizers, emitted into `toEnv()` only when Tor runs and only when they differ
  from the engine's defaults.
- `model/TransportBackend.kt`: six modes and `TorMode` (CHAIN/ONLY/REVERSE); every port and pipeline
  decision is a computed property of the backend, so no caller can pair a mode with
  the wrong port.
- `transport/TorSocksFront.kt` (new): the UDP-capable SOCKS front Tor needs on
  Android. See the file header for why a Tor listener cannot be handed to
  hev-socks5-tunnel directly.
- `core/TunnelConfig.kt`: `TOR_SOCKS_PORT` 1820, `TOR_FRONT_PORT` 1821.
- `model/Profile.kt`: `Protocol.MIM`, `TorBridges`, `torBridgeLines` +
  `sanitizedBridges()`; `toArgs()` emits the Tor flags first and returns early in
  `--tor-only`, where the WARP flags describe work nothing would read.
- `core/AetherProcess.kt`: Tor directory cache and pluggable-transport paths.
- `vpn/AetherVpnService.kt`: `connectTor()`, the Tor bootstrap budget, the stage
  backend fix, and the front's teardown ordering.
- `transport/ExternalTransport.kt`: Psiphon's upstream port follows the backend.
- `ai/AiPatch.kt`, `ai/AiTopic.kt`, `ai/AiGate.kt`: Tor as read-only AI context.
- `scripts/build-natives.sh`, `.github/workflows/build.yml`: `--features tor`,
  binary verification, and the lyrebird target.


## UI map (home screen and connection card)

- `ui/components/GlowCycle.kt` (new): the shared travelling-light engine. One
  `animateFloat` from 0 to the number of palette colours drives both the lap phase
  and the lap colour, and `drawGlowCycle()` draws the equaliser bands along any
  path. Used by the card edge and the connect button, so they cannot drift apart.
- `ui/components/ConnectionCard.kt`: the three-column protocol strip became three
  full-width slides (`MetaSlides` / `MetaSlide`) inside the same card, the new
  `PingStrength` waveform lives on the latency slide, the card holds the last good
  ping reading, and `glassEdge` now delegates its band drawing to `GlowCycle`
  (the duplicate local `TWO_PI` and band table were removed with it).
- `ui/components/ConnectButton.kt`: one 96 dp bolt with an additive core when
  connected, plus `cycleRing` - the card's light show drawn around the disc while
  connected.
- `ui/HomeScreen.kt`: screen padding 32 -> 18 dp, the gap under the title
  28 -> 10 dp and the gap under the button 28 -> 6 dp, which pays for the card's
  extra slides without pushing the block off the fold.
- `res/values*/strings.xml`: `meta_ping_strength` and `ping_quality_*` in English
  and Persian.

## 1.4.0
- Engine rebased onto core 2.1.0. New patch in `native/aether/aether/src/lib.rs`:
  `tor-only-psiphon-chain` (lets `--tor-only` carry the engine's Psiphon).
- The Psiphon AAR was removed; Psiphon is the engine's (psiphon-tunnel-core
  console client, built from source by `native/aether/psiphon-build.sh`).


## 1.5.0 additions (engine core 2.3.0)

- Engine rebased onto core 2.3.0; details and hand resolutions (lib.rs, psiphon.rs, socks.rs, Cargo.lock) in `native/aether/.upstream-baseline/README.txt`.
- `app/build.gradle.kts`: versionName 1.5.0, versionCode 18; `PATCHLEVEL` 1.5.0.
- Tor over an upstream proxy: `native/aether/vendor/tor-chanmgr` (relay TLS without SNI when `AETHER_TOR_LINK_SNI=off`, set by `Profile.toEnv` whenever Tor has an upstream) and `native/aether/vendor/tor-dirclient` (20 s BEGIN_DIR / 20 s read-idle / 180 s total directory timeouts), both arti 0.46.0, wired in by the `tor-slow-chain` block in `native/aether/aether/Cargo.toml`. If a core upgrade moves arti off 0.46, cargo reports the patch as unused and the vendored copies must be refreshed.
- `native/aether/aether/src/tor.rs` (`tor-cache-seed`): bootstrap attempts share a snapshot of the freshest directory cache.
- `custom/XrayConfigBuilder.kt`: chain-level `uplinkOnly` 10 s / `downlinkOnly` 30 s.
- Clipboard import: `ui/components/LtrInput.kt` (`replaceKey`), `ui/settings/CustomConfigsPage.kt`, `custom/ConfigParser.kt` (`cleanInput`, `extractLinks`), `custom/ConfigImporter.kt`.
- `vpn/AetherVpnService.kt`: Psiphon-only start rethrows `CancellationException`.
- Real delay test: new `custom/RealDelay.kt` (one Xray process per batch, password-protected loopback SOCKS inbound per config, HTTP `generate_204` through it); `custom/ConfigPing.kt` (TLS probe and trust-all `TrustManager` removed, `diagnose`, `NO_REPLY` / `INVALID`); `custom/ConfigPingStore.kt` (serialised runs, logged results); `custom/XrayConfigBuilder.kt` (`directOutbound`, `directDns`); `ui/settings/CustomConfigsPage.kt` and `res/values*/strings.xml` (`cc_ping_noreply`, `cc_ping_invalid`).
- Security fixes from `docs/SECURITY_AUDIT_1.5.0.md`: `custom/XrayProcess.kt` (`redact` masks UUIDs, host names, IPv6, IPv4 /16), `custom/ConfigImporter.kt` + `vpn/AetherVpnService.kt` (`activeForwardPort`: subscription downloads through the session), *Copy link* via `copySensitive`.
- Tests: `app/src/test/.../custom/RealDelayTest.kt` (incl. `XrayLogRedactionTest`).

## tvaVPN edits (latest)
- Removed the "Freedom, in one tap" tagline from the home screen and the drawer menu.
- Settings: removed the hero subtitle; About: removed the signing-certificate/fingerprint lines, APK hash and verify hint.
- Tamper block: a build whose signature differs from the pinned release key shows an error screen (TamperScreen) and the VPN service refuses to connect. Release builds pin themselves automatically from the private keystore (app/build.gradle.kts).

## 1.6.0 additions
- Custom configs: Hysteria 2. `custom/ConfigParser.kt` (`hysteria2()`, schemes `hysteria2://`, `hy2://`; `hysteria://`, `hy://` refused; JSON `hysteria2` normalised to `hysteria`), `custom/XrayProcess.kt` (`binaryFor`: `libxray_hy.so` only for Hysteria outbounds), `custom/XrayConfigBuilder.kt` (`hasServer` accepts the flat `settings.address`), `scripts/build-natives.sh` (`build_xray_hy`, `XRAY_HY_VERSION`, SHA-256 check).
- Tests: `app/src/test/.../custom/HysteriaLinkTest.kt`.

## Smart Connection Guardian (2026-11-11)
- Added a dedicated, localized Guardian settings page using the existing settings row and switch components so TalkBack receives the same role/state semantics as other settings.
- Added persistent controls for tunnel quality monitoring and automatic recovery from sustained critical latency.
- Kept the Guardian silent: no live-region announcements, speech prompts, or repeated notifications were added.
- Existing dead-tunnel watchdog recovery remains active as a core safety behaviour; the new recovery switch controls only critical-latency route recovery.
- Quality checks remain conservative: they run through the tunnel, ignore active data transfers, and require three consecutive critical samples before restarting the engine.


## Automatic connection quality improvement (2026-11-11)
- Smart AUTO / Smart Plus attempts now enable the engine's existing cached-endpoint quality gate even when the user has not enabled the optional manual setting. A cached WireGuard endpoint that answers but measures very slow (for example, the 5.84 s data-plane RTT in the supplied log) is no longer accepted blindly.
- The engine performs its short TURBO scan and uses the existing RTT floor: it only replaces the cached endpoint if a genuinely faster candidate is found; otherwise it restores the just-verified cached endpoint. This avoids turning a working connection into a failed connection merely because a scan found nothing better.
- Hand-picked protocols preserve the user's existing `fastEndpointOnly` preference. No UI elements, TalkBack announcements, or background notification behavior were added.


## TVA AI integration (2026-11-12)
- Added a first-class `TVA AI` destination to the home navigation drawer and the settings route stack.
- Added Persian and English UI strings for per-user Gemini API credentials, model selection, connection testing, chat, settings review, proposals, apply/reconnect, undo, and TalkBack labels. Saving an empty key clears the stored credential; save verifies that the Android Keystore-backed secret can be read back.
- Added runtime connection-state context to Gemini prompts without sending local SOCKS addresses or private exception details.
- The Gemini REST client sends requests only through a local SOCKS5 port and uses remote-domain CONNECT for `generativelanguage.googleapis.com:443`; it does not silently fall back to the direct network.
- AI proposals remain limited to the local nine-setting allow-list and require explicit confirmation. Undo restores the previous profile and re-connects only when the settings had previously been applied with a live reconnect.
- Build/runtime verification remains pending; the Gradle 8.9 distribution is not present in the offline environment.

## TVA AI: reuse the main tunnel instead of a separate route (2026-11-12)
- Removed `AiPsiphonRouteManager` and the isolated Psiphon-only Aether process it owned (own loopback port, work directory, Psiphon state directory, scoped cleanup). AI traffic no longer starts any process or tunnel of its own.
- `GeminiApiClient` now sends every request through the local SOCKS5 port of the user's already-connected main VPN tunnel (the same exit the rest of the app's traffic, and Gemini access itself, already relies on). `TvaAiPage.mainTunnelSocksPort()` reads that port from `ConnectionState.Connected.socksAddr`.
- If the main VPN is not connected, TVA AI now reports a clear "connect to the VPN first" error (`tva_ai_vpn_not_connected`) instead of trying to bring up a route by itself.
- `GeminiApiClient.RouteUnstableException` retry logic in `TvaAiPage` no longer rebuilds anything; it waits briefly and retries the same main-tunnel port, since there is nothing isolated left to tear down and recreate.
- Updated the TVA AI system-prompt context (`TvaAiKnowledge`) and the `tva_ai_route_*` / added `tva_ai_vpn_not_connected` strings (English and Persian) to describe the main-tunnel route instead of a separate Psiphon side-route.

## Quick-reconnect RTT-budget: make a disabled/passed check visible in the log (2026-11-26)
- A field log (ping complaint) showed a cached WireGuard endpoint accepted at `rtt 680ms`
  with "skipping scan" immediately followed by that same peer being put into service — on a
  network whose own fingerprint, taken seconds earlier in the same connect, measured
  41-117ms edges. That is the exact symptom the "Automatic connection quality improvement
  (2026-11-11)" entry above was written to prevent, but nothing in that log said *why* the
  gate did not fire here: a passing budget check and a budget check that is simply not
  configured for this process (older/unpatched build, or `fastEndpointOnly` off) produced
  byte-for-byte identical log output on the success path, because `within_budget()` in
  `native/aether/aether/src/lib.rs` only ever logged on rejection.
- `within_budget()` now logs (debug level) on both the `None` (no budget env var reached this
  process at all) and `Some(limit)` (measured value, within budget) arms, each saying plainly
  which case it is. This covers both call sites (`cached_peer_fast_enough` for the WireGuard
  RTT budget and `cached_handshake_fast_enough` for the MASQUE handshake budget), since both
  go through the same helper.
- No behavior changed — the function still always allows reuse when `budget` is `None` or the
  measurement is within it, exactly as before. This is a diagnostics-only change: a future log
  from this build can no longer be mistaken for one from a build that predates the 2026-11-11
  gate.
- **Correction, same day.** The two new lines were first written as `log::debug!`. A second
  field log from the same build (`code 31003`), captured right after this change was supposed
  to be in place, showed the same silent accept at `rtt 587ms` with neither new line present —
  and critically, *no debug-level engine line of any kind* appears anywhere in either field log,
  meaning this process's own log filter does not pass `debug` through at all. A `debug!` here is
  therefore invisible in exactly the report this change exists to read, regardless of whether
  the running binary includes the patch. Changed both lines to `log::info!`, matching every
  neighbouring line they sit beside (`verifying cached...`, `using cloudflare edge...`), which is
  the level actually visible in these logs.
- Still open: whether a phone producing a silent-accept log is running an APK built from a
  source tree that includes the 2026-11-11 gate. `PATCHLEVEL`/`versionName` were not bumped when
  that gate landed, so version alone cannot answer this — a fresh log taken after rebuilding from
  this source will now show one of the two new `info!` lines either way, which settles it.

## 1.8.4 additions (engine core 2.5.0)

- Engine source rebased onto upstream v2.5.0. Upstream rewrote the data plane in
  this release (`handoff.rs`, `carrier.rs`, `relay.rs`, `modes/`), so the app's
  netstack and wireguard patches were DROPPED and upstream's own backpressure and
  handoff code is used instead. The app patches that are still missing upstream
  were re-applied on top: build provenance (`lib.rs`, `build.rs`), the
  `tor-only-psiphon-chain` hook, `AETHER_SCAN_CIDRS` in `prober.rs`/`wg_prober.rs`,
  `smart-routes-dns` in `socks.rs`/`routing.rs`, the embedded Psiphon server list
  in `psiphon.rs`, and the earlier `quic.rs`/`tor.rs`/`upstream.rs`/`sysprofile.rs`
  additions. `Cargo.toml` keeps upstream's smoltcp 0.14 plus `socket-tcp-cubic`,
  and still patches in the vendored tor-chanmgr/tor-dirclient (both 0.46).
- `model/Profile.kt`: `Opener` (`--opener`), `Nat64Mode` + `nat64` (`--nat64`),
  `handshakeVia` (`--handshake-via`) and `masqueSni` (`--masque-sni`), with
  sanitizers and `toArgs()` emission that is limited to non-default values.
- `data/ProfileStore.kt`, `core/AetherController.kt`: persistence and the intent
  codec for the four new settings, so the service receives them.
- `ui/settings/SettingsScreen.kt`: two new groups on the Engine page (Handshake,
  gool exit through NAT64) with English and Persian strings.
- `native/aether/CORE_VERSION` 2.5.0, `PATCHLEVEL` 1.8.4, `versionCode` 30.
- `app/src/main/jniLibs/arm64-v8a`: the engine, `libpsiphon.so` and
  `libpt-lyrebird.so` are the official v2.5.0 Android arm64 build
  (`aether-android-arm64.tar.gz`, sha256 of the archive
  24e5ada7cab528da4c876c6686c3b67f3500a70e4a146139f18a620800c12c5f), because this
  machine has no Rust/NDK toolchain and the Rust crate downloads are blocked here.
  The vendored source above is the basis for the next `scripts/build-natives.sh`
  run on a machine that has one.

## 1.8.4 - engine binary stays the official build

- A local rebuild of `native/aether` was tried on Windows (Rust 1.100.1, NDK
  r26b, API 26, `cargo ndk -t arm64-v8a -P 26 build --release --features tor`).
  The build finished and produced a `libaether.so` with the `AETHER-BUILD-STAMP`
  line, but on the phone that binary crashed with `Segmentation fault` before
  `main`, also with `LD_LIBRARY_PATH` pointing at `libc++_shared.so`. The
  official binary (built with NDK r26d for API 29) runs.
- So `app/src/main/jniLibs/arm64-v8a/libaether.so` is again the official v2.5.0
  arm64 binary, sha256
  `116ba398d5fd83fd95732293a233ba5a5c25753620f1678ccbd096501cef72a1`,
  byte-identical to the one inside the 1.8.5 APK. The local build output and the
  1.8.6 APK built from it were thrown away.
- `PATCHLEVEL` 1.8.4, `versionCode` 30 (`30003` after the arm64 split offset),
  `versionName` 1.8.4.
- Still open: why the local build crashes at startup. Line up the toolchain with
  the official one first (NDK r26d, API 29, the Rust version the release notes
  name) before rebuilding again.

## 1.8.4 - exit country in the tvaVPN mode

- `transport/AetherExitCountries.kt`: the four countries the engine's public NAT64
  list has (NL, GB, FI, US), read from `nat64.rs`'s `PUBLIC` table. The engine
  refuses any other country at startup (`NoneThere`), so the row must not offer
  one.
- `model/Profile.kt`: `aetherExitCountry` reads the choice back out of
  `nat64Mode`/`nat64` (only while gool is the dialled protocol), and
  `withAetherExitCountry()` writes it. That function also selects gool, because
  the engine only reads `--nat64` for gool; a blank code returns to automatic and
  leaves the protocol alone.
- `ui/settings/SettingsScreen.kt`: for `TransportBackend.AETHER` the exit row is
  enabled and lists those four countries. The other Aether modes keep the old
  disabled row and its explanation, and Psiphon modes keep the full region list.
- English and Persian strings: `exit_help_aether_choice`.

## 1.8.4 - the other engines brought up to date (2026-12-13)

- `hev-socks5-tunnel` 2.21.0 (tag `2.21.0`, commit `74a76b9`), built with NDK r27c
  for arm64-v8a, API 26, `APP_STL=c++_static`, with `hev-jni.c` stripped exactly as
  before. Verified: no `JNI_OnLoad`, the three C entry points exported, 16 KB LOAD
  alignment, only `libc`/`libm`/`libdl` needed. `libaethertun.so` was rebuilt
  against it with `-Wl,--no-undefined` and its four Java_* symbols checked.
  `scripts/fetch-natives.sh` now pins `HEV_REF=2.21.0`.
- Tor bridges: `libpt-lyrebird.so` is lyrebird 0.10.1 (commit `0332f937`, the
  2026-12-01 release). Built from the signed release source with Go 1.26.11 for
  `GOOS=android GOARCH=arm64 CGO_ENABLED=1` against NDK r27c clang, which is what
  gives the Android linker an interpreter and `liblog` — a `GOOS=linux` build has
  the glibc interpreter and fails on Android with "No such file or directory".
  `-checklinkname=0` is required because lyrebird's `wlynxg/anet` dependency
  reaches into `net.zoneCache`. Checked on the phone: the binary runs and refuses
  to run unmanaged, which is the correct answer. `LYREBIRD_REF` is now
  `lyrebird-0.10.1`, and `native/aether/pt-build.sh` pins the same commit.
- Psiphon: rebuilt from CluvexStudio's `shirokhorshid` branch at `2956a96`
  (2026-09-29, QUIC noise profiles) as a PIE `linux/arm64` binary, 16 KB aligned.
  `native/aether/psiphon-build.sh` pins that commit.
- Hysteria: official `hysteria-android-arm64` from v2.14.0 (2026-11-15), SHA-256
  checked against the release's `hashes.txt`. Reports v2.14.0 on the phone.
- Not changed on purpose: `libaether.so` (core 2.5.0 is the current release and
  carries Tor/arti 0.46) and `libxray.so` (pinned v25.12.8; newer cores refuse
  `allowInsecure` and the mKCP `seed`). `libxray_hy.so` is not referenced by any
  app code and is not shipped, so the hy core was not added.
- `THIRD_PARTY_NOTICES.md` and `CHANGELOG.md` updated with the new versions.

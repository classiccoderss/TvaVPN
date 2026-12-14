Pristine upstream copies of the files this app patches, at core 2.5.0.

Do not edit. scripts/sync-core.sh uses them as the merge base so the app's
engine patches can be rebased onto a new core instead of overwriting it.

2.5.0: refreshed from the v2.5.0 tag. Upstream rewrote the data plane in this
release: netstack.rs grew its own device backpressure and handoff.rs carries the
inbound queue, wireguard.rs became a thin dialler over carrier.rs/relay.rs, and
lib.rs was split into modes/. The app's netstack and wireguard patches were
therefore DROPPED rather than rebased - upstream now owns that code - and the
app's own patches were kept only where the feature is still missing:

- lib.rs: build-provenance banner, tor-only-psiphon-chain.
- prober.rs / wg_prober.rs: AETHER_SCAN_CIDRS and the manual-range mode.
- socks.rs / routing.rs: smart-routes-dns (block rules by remembered DNS name).
- psiphon.rs: AETHER_PSIPHON_EMBEDDED_SERVERS fallback list.
- quic.rs, tor.rs, upstream.rs, sysprofile.rs: earlier app additions.

Hand resolutions: Cargo.toml keeps upstream's smoltcp 0.14 and adds the
socket-tcp-cubic feature (the old pin was 0.12), plus build.rs and the vendored
tor-chanmgr/tor-dirclient patches (both 0.46, matching upstream).

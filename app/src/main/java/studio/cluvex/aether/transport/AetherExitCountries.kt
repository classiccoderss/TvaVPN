package studio.cluvex.aether.transport

/**
 * The exit countries the plain tvaVPN (Aether) mode can actually pin.
 *
 * Core 2.5.0 lets gool leave Cloudflare through a public NAT64 instead of the
 * operator's own address (`--nat64`), and the engine hard-codes the public
 * NAT64s it knows: the Netherlands, the United Kingdom, Finland and the United
 * States (see `nat64.rs`, `PUBLIC`). Asking for any other country is refused at
 * startup with `NoneThere`, which from the app's side looks like a network that
 * blocks the tunnel. So this list is exactly those four and nothing else.
 *
 * Picking one also selects gool: `--nat64` is only read for gool (the engine
 * errors on it for masque or plain wg), so the row writes both values at once
 * through [studio.cluvex.aether.model.ConnectionProfile.withAetherExitCountry].
 *
 * Labels come from [ExitRegions], so a country reads the same here as it does in
 * the Psiphon picker.
 */
object AetherExitCountries {
    /** "" = automatic: the engine keeps the nearest anycast exit. First = default. */
    val values = listOf("", "NL", "GB", "FI", "US")

    /** Flag + name, e.g. "🇬🇧  United Kingdom"; a globe for "" (automatic). */
    fun label(code: String): String = ExitRegions.label(code)
}

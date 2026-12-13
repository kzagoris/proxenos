package io.github.kzagoris.proxenos.core

import io.github.kzagoris.proxenos.coreapi.Operation
import java.nio.file.Path
import kotlin.time.Duration

/**
 * Everything the core is given rather than goes looking for. The core takes one
 * of these and deliberately does not source it: where each value comes from — XDG defaults, the
 * optional `config.toml`, the environment — is the `runtime` artifact's business, and a test
 * builds one with a 200 ms budget and a stub script where the Runtime would put 45 s and
 * `tunnel-client`.
 *
 * **It never carries the credential.** The tunnel ID and runtime key go from the credentials
 * file to the tunnel child's environment and nowhere else, so this can be printed, logged and
 * pasted into a bug report whole.
 *
 * It lives in the core rather than in `core-api`, where it was first planned: no
 * frontend ever holds one, and its paths are exactly the filesystem detail `core-api` keeps out.
 *
 * The 64 KiB output cap is not here, though the design lists it as a tunable: the catalog
 * states it to the model in `read_file`'s `limit` argument, so changing it changes the catalog
 * ChatGPT froze. It is a property of the build, and moves with one.
 */
data class RuntimeConfig(
  /**
   * Registrations, Activity, the acknowledged connector, and `tools/`, where the tunnel executable
   * is looked for last.
   */
  val stateDirectory: Path,
  /** What the tunnel child dials, and the path the single-instance lock is taken on. Null on Gemini-only installs. */
  val mcpSocket: Path? = null,
  /** The management seam, reachable only by this Linux user. */
  val controlSocket: Path,
  /** Where the tunnel child binds `/metrics`. Beside the MCP socket unless moved. */
  val tunnelHealthSocket: Path? = mcpSocket?.resolveSibling("tunnel-health.sock"),
  /** Where the tunnel child writes its health listener's base URL, so the rendezvous is not guessed. */
  val tunnelHealthUrlFile: Path? = mcpSocket?.resolveSibling("tunnel-health.url"),
  val tunnelExecutable: Path? = null,
  /**
   * The tunnel child's long-poll wait and the guardrail after it, passed to it as flags.
   * The Runtime launches the child with these, so it knows the poll cycle rather than guessing
   * it — and the staleness threshold behind Connected is derived from them, never fixed.
   */
  val tunnelPollTimeout: Duration = Tunnel.POLL_TIMEOUT,
  val tunnelPollGuardrail: Duration = Tunnel.POLL_GUARDRAIL,
  /**
   * How long past one full poll cycle a success may be before the link is judged Failed —
   * room for a response to be posted and the next poll to go out.
   */
  val tunnelStalenessMargin: Duration = Tunnel.STALENESS_MARGIN,
  /** How often the tunnel child's `/metrics` is read. */
  val tunnelReadInterval: Duration = Tunnel.READ_INTERVAL,
  /** How long a `run_command` is given before it is Promoted (ChatGPT / Frontend). */
  val commandBudget: Duration = Operation.COMMAND_BUDGET,
  /** TERM, this long, then SIGKILL. */
  val killGrace: Duration = Operation.KILL_GRACE,
  /** Concurrent `run_command`s per Runtime. */
  val commandConcurrency: Int = Operation.COMMAND_CONCURRENCY_CAP,
  /** How long past its reply a Delivery record is kept. */
  val deliveryRetention: Duration = Deliveries.RETENTION,
  val deliveryRecordQuota: Int = Deliveries.RECORD_CAP,
  val deliveryKeyQuota: Int = Deliveries.KEY_CAP,
  /** By age, not count; an unresolved entry outlives it until settled. */
  val activityRetention: Duration = Activity.DEFAULT_RETENTION,
  /** Dedicated Unix socket for the operator-managed Gemini HTTPS gateway. Null when Gemini is not configured. */
  val geminiSocket: Path? = null,
  /** Required Linux UID of the gateway peer, verified via SO_PEERCRED before reading HTTP. */
  val geminiGatewayUid: Int? = null,
  /** Logical Host header the gateway forwards to the Gemini listener. */
  val geminiLogicalHost: String = DEFAULT_GEMINI_LOGICAL_HOST,
  /** Permitted browser Origin header values for the Gemini listener (absent Origin is always allowed). */
  val geminiAllowedOrigins: List<String> = emptyList(),
  /** Promotion budget for Gemini `run_command` Operations, independent of ChatGPT's 45s budget. */
  val geminiCommandBudget: Duration = Operation.COMMAND_BUDGET,
  val geminiSearchBudget: Duration = Operation.SEARCH_BUDGET,
  val geminiGitBudget: Duration = Operation.GIT_BUDGET,
  /** Separate trusted attachment download hosts for Gemini (never shares OpenAI hosts). */
  val geminiTrustedHosts: Set<String> = emptySet(),
  /** Maximum durable Gemini mutation key reservations before failing closed (ADR 0004). */
  val geminiReservationQuota: Int = GeminiReservations.DEFAULT_QUOTA,
  /** Maximum streamed HTTP request body size accepted on the Gemini listener. */
  val geminiMaxBodyBytes: Long = DEFAULT_GEMINI_MAX_BODY_BYTES,
) {
  val openaiConfigured: Boolean get() = mcpSocket != null && tunnelExecutable != null
  val geminiConfigured: Boolean get() = geminiSocket != null && geminiGatewayUid != null

  val registryFile: Path get() = registryFileIn(stateDirectory)
  val activityFile: Path get() = stateDirectory.resolve("activity")
  /** Present exactly when the user last Disconnected: the connect-*intent*, persisted. */
  val disconnectedFile: Path get() = stateDirectory.resolve("disconnected")
  /** The catalog fingerprint the user last acknowledged their ChatGPT connector was built against. */
  val connectorFile: Path get() = stateDirectory.resolve("connector")
  /** Present when the user explicitly enabled Gemini locally. Absent by default on new installs and upgrades. */
  val geminiEnabledFile: Path get() = stateDirectory.resolve("gemini-enabled")
  /** Persisted nonsecret local binding ID and link timestamp for the active Gemini link. */
  val geminiBindingFile: Path get() = stateDirectory.resolve("gemini-binding")
  /** Present after local Unlink until external OAuth revocation is confirmed. */
  val geminiRevocationPendingFile: Path get() = stateDirectory.resolve("gemini-revocation-pending")
  /** The rendered Gemini catalog fingerprint the user last acknowledged, independent of ChatGPT's connector file. */
  val geminiCatalogFile: Path get() = stateDirectory.resolve("gemini-catalog")
  /** Durable keyed digests of reserved Gemini mutation keys (ADR 0004). */
  val geminiReservationsFile: Path get() = stateDirectory.resolve("gemini-reservations")

  companion object {
    const val DEFAULT_GEMINI_LOGICAL_HOST: String = "proxenos-gemini.internal"
    const val DEFAULT_GEMINI_MAX_BODY_BYTES: Long = 4L * 1024 * 1024

    /** For `runtime register`, which has a state directory and no reason to build the rest. */
    fun registryFileIn(stateDirectory: Path): Path = stateDirectory.resolve("registry.properties")
  }
}

package io.github.kzagoris.proxenos.runtime

import io.github.kzagoris.proxenos.control.ConfigRefused
import io.github.kzagoris.proxenos.control.ConfigToml
import io.github.kzagoris.proxenos.control.ControlSocket
import io.github.kzagoris.proxenos.control.TunnelClient
import io.github.kzagoris.proxenos.control.stateDirectory
import io.github.kzagoris.proxenos.core.RuntimeConfig
import io.github.kzagoris.proxenos.core.TunnelCredentials
import io.github.kzagoris.proxenos.mcp.LogicalHost
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What `main()` starts from: the core's [RuntimeConfig], the logical hosts for OpenAI and Gemini
 * MCP servers, and the optional OpenAI credential, which travels beside the config and never inside it.
 */
data class Configuration(
  val config: RuntimeConfig,
  val logicalHost: LogicalHost,
  val credentials: TunnelCredentials?,
  val geminiLogicalHost: LogicalHost = LogicalHost(RuntimeConfig.DEFAULT_GEMINI_LOGICAL_HOST),
)

/**
 * Sources the Runtime's configuration. Supports:
 * - OpenAI-only (the default when credentials exist and Gemini is not configured),
 * - Dual-client (both OpenAI and Gemini configured concurrently),
 * - Gemini-only (no OpenAI credentials or OpenAI-specific config, with `gemini_socket` and
 *   `gemini_gateway_uid` configured).
 *
 * Invalid explicitly enabled configurations are always refused rather than silently falling back
 * to another client.
 */
fun sourceConfiguration(environment: Map<String, String>): Configuration = refusingToStart {
  val configDirectory = ConfigToml.directory(environment)
  val credentialsFile = configDirectory.resolve("credentials")

  // A GUI-only setting must not refuse a Runtime start, even when its value is invalid.
  val toml = ConfigToml.read(environment, ignored = "gui_scale")
  val tomlFile = toml.file

  fun path(tomlKey: String, environmentKey: String, default: () -> Path?): Path? =
    toml.path(tomlKey, environment, environmentKey) ?: default()

  val stateDirectory = stateDirectory(toml, environment)
  val runtimeDirectory = environment.absolutePath("XDG_RUNTIME_DIR")?.resolve(APP)
  val controlSocket = ControlSocket.resolve(toml, environment)

  // Gemini configuration (optional). If either gemini_socket or gemini_gateway_uid is set, both are required.
  val geminiSocket = path("gemini_socket", "PROXENOS_GEMINI_SOCKET") { null }
  val geminiGatewayUid = toml.count("gemini_gateway_uid")
    ?: environment["PROXENOS_GEMINI_GATEWAY_UID"]?.takeIf { it.isNotEmpty() }?.let { raw ->
      raw.toIntOrNull()?.takeIf { it >= 1 }
        ?: throw StartRefused("PROXENOS_GEMINI_GATEWAY_UID must be a non-root numeric UID (>= 1).")
    }
  val geminiLogicalHostRaw = toml.text("gemini_logical_host")
  val geminiAllowedOrigins = toml.text("gemini_allowed_origins")
    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
  val geminiTrustedHosts = toml.text("gemini_trusted_hosts")
    ?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
  val geminiCommandBudget = toml.duration("gemini_command_budget_seconds") { it.seconds }
  val geminiSearchBudget = toml.duration("gemini_search_budget_seconds") { it.seconds }
  val geminiGitBudget = toml.duration("gemini_git_budget_seconds") { it.seconds }
  val geminiReservationQuota = toml.count("gemini_reservation_quota")
  val geminiMaxBodyBytes = toml.count("gemini_max_body_bytes")?.toLong()

  val anyGeminiKeySet = geminiSocket != null || geminiGatewayUid != null || geminiLogicalHostRaw != null ||
    geminiAllowedOrigins.isNotEmpty() || geminiTrustedHosts.isNotEmpty() || geminiCommandBudget != null ||
    geminiSearchBudget != null || geminiGitBudget != null || geminiReservationQuota != null || geminiMaxBodyBytes != null
  if (anyGeminiKeySet) {
    if (geminiSocket == null) {
      throw StartRefused("Gemini settings require gemini_socket (or PROXENOS_GEMINI_SOCKET) in $tomlFile.")
    }
    if (geminiGatewayUid == null) {
      throw StartRefused("Gemini settings require gemini_gateway_uid (a non-root numeric UID) in $tomlFile.")
    }
  }
  val geminiConfigured = geminiSocket != null && geminiGatewayUid != null

  // OpenAI configuration: read explicit keys first to detect whether OpenAI was explicitly requested.
  val explicitMcpSocket = path("mcp_socket", "PROXENOS_MCP_SOCKET") { null }
  val explicitTunnelClient = TunnelClient.configured(toml, environment)
  val explicitTunnelHealthSocket = toml.path("tunnel_health_socket")
  val explicitTunnelHealthUrlFile = toml.path("tunnel_health_url_file")
  val explicitPollTimeout = toml.duration("tunnel_poll_timeout_seconds") { it.seconds }
    ?.also { if (it > MAX_POLL_TIMEOUT) throw StartRefused("tunnel_poll_timeout_seconds in $tomlFile is $it; tunnel-client accepts at most $MAX_POLL_TIMEOUT.") }
  val explicitPollGuardrail = toml.duration("tunnel_poll_deadline_guardrail_seconds") { it.seconds }
  val openaiExplicitlyConfigured = Files.exists(credentialsFile) ||
    explicitMcpSocket != null || explicitTunnelClient != null ||
    explicitTunnelHealthSocket != null || explicitTunnelHealthUrlFile != null ||
    explicitPollTimeout != null || explicitPollGuardrail != null

  val requireOpenAi = openaiExplicitlyConfigured || !geminiConfigured

  val credentials: TunnelCredentials?
  val mcpSocket: Path?
  val tunnelExecutable: Path?
  val tunnelHealthSocket: Path?
  val tunnelHealthUrlFile: Path?

  if (requireOpenAi) {
    credentials = readCredentials(credentialsFile)
    mcpSocket = explicitMcpSocket ?: runtimeDirectory?.resolve("mcp.sock") ?: throw StartRefused(
      "XDG_RUNTIME_DIR is not set, and it is where the Runtime puts its sockets by default. Start " +
        "it from a login session, or set mcp_socket and control_socket in $tomlFile.",
    )
    // The tunnel child is told the MCP socket inside a comma-separated flag, so a
    // comma in the path would be read as the start of another field.
    if (',' in mcpSocket.toString()) {
      throw StartRefused("The MCP socket path $mcpSocket contains a comma, which the tunnel child's --mcp.server-url flag cannot carry.")
    }
    tunnelExecutable = explicitTunnelClient
      ?.also { if (!Files.isExecutable(it)) throw StartRefused("The tunnel executable $it does not exist or cannot be run.") }
      ?: TunnelClient.search(environment, stateDirectory) ?: throw StartRefused(
        "No ${TunnelClient.NAME} on PATH and none at ${TunnelClient.tools(stateDirectory)}. Install the official " +
          "executable in either place, or name it with tunnel_client in config.toml.",
      )
    tunnelHealthSocket = explicitTunnelHealthSocket ?: mcpSocket.resolveSibling("tunnel-health.sock")
    tunnelHealthUrlFile = explicitTunnelHealthUrlFile ?: mcpSocket.resolveSibling("tunnel-health.url")
  } else {
    credentials = null
    mcpSocket = null
    tunnelExecutable = null
    tunnelHealthSocket = null
    tunnelHealthUrlFile = null
  }

  val logicalHost = toml.text("logical_host")?.let { logicalHost(it, "logical_host", tomlFile) } ?: LogicalHost()
  val geminiLogicalHost = geminiLogicalHostRaw?.let { logicalHost(it, "gemini_logical_host", tomlFile) }
    ?: LogicalHost(RuntimeConfig.DEFAULT_GEMINI_LOGICAL_HOST)

  val defaults = RuntimeConfig(
    stateDirectory = stateDirectory,
    mcpSocket = mcpSocket,
    controlSocket = controlSocket,
    tunnelHealthSocket = tunnelHealthSocket,
    tunnelHealthUrlFile = tunnelHealthUrlFile,
    tunnelExecutable = tunnelExecutable,
    geminiSocket = geminiSocket,
    geminiGatewayUid = geminiGatewayUid,
    geminiLogicalHost = geminiLogicalHost.name,
  )
  val config = defaults.copy(
    commandBudget = toml.duration("command_budget_seconds") { it.seconds } ?: defaults.commandBudget,
    killGrace = toml.duration("kill_grace_seconds") { it.seconds } ?: defaults.killGrace,
    commandConcurrency = toml.count("command_concurrency") ?: defaults.commandConcurrency,
    deliveryRetention = toml.duration("delivery_retention_minutes") { it.minutes } ?: defaults.deliveryRetention,
    deliveryRecordQuota = toml.count("delivery_record_quota") ?: defaults.deliveryRecordQuota,
    deliveryKeyQuota = toml.count("delivery_key_quota") ?: defaults.deliveryKeyQuota,
    activityRetention = toml.duration("activity_retention_days") { it.days } ?: defaults.activityRetention,
    tunnelPollTimeout = explicitPollTimeout ?: defaults.tunnelPollTimeout,
    tunnelPollGuardrail = explicitPollGuardrail ?: defaults.tunnelPollGuardrail,
    geminiAllowedOrigins = geminiAllowedOrigins,
    geminiTrustedHosts = geminiTrustedHosts,
    geminiCommandBudget = geminiCommandBudget ?: defaults.geminiCommandBudget,
    geminiSearchBudget = geminiSearchBudget ?: defaults.geminiSearchBudget,
    geminiGitBudget = geminiGitBudget ?: defaults.geminiGitBudget,
    geminiReservationQuota = geminiReservationQuota ?: defaults.geminiReservationQuota,
    geminiMaxBodyBytes = geminiMaxBodyBytes ?: defaults.geminiMaxBodyBytes,
  )

  val geminiInternalSocket = if (geminiConfigured) controlSocket.resolveSibling("gemini-internal.sock") else null
  val sockets = listOfNotNull(
    config.mcpSocket?.let { "mcp_socket" to it },
    "control_socket" to config.controlSocket,
    config.tunnelHealthSocket?.let { "tunnel_health_socket" to it },
    config.geminiSocket?.let { "gemini_socket" to it },
    geminiInternalSocket?.let { "gemini_internal_socket" to it },
  )
  sockets.forEach { (_, socket) -> refuseUnbindable(socket) }
  refuseSocketCollisions(sockets)
  toml.refuseUnread(SETTINGS)
  Configuration(config, logicalHost, credentials, geminiLogicalHost)
}

/**
 * The state directory and nothing else, for `runtime register` (Register.kt): registering a
 * Workspace touches only the registry, so it needs neither the credential nor a tunnel-client.
 * It resolves exactly as [sourceConfiguration] does, so the Runtime reads the registry written.
 */
fun sourceStateDirectory(environment: Map<String, String>): Path = refusingToStart {
  stateDirectory(ConfigToml.read(environment, ignored = "gui_scale"), environment)
}

/** A refusal of `config.toml` is, here, a refusal to start. */
private inline fun <T> refusingToStart(block: () -> T): T = try {
  block()
} catch (refused: ConfigRefused) {
  throw StartRefused(refused.message!!)
}

/** The directory name under every XDG base directory. */
private const val APP = "proxenos"

/** Every key `config.toml` may carry; anything else there is refused as a likely typo. */
private val SETTINGS = listOf(
  "state_dir", "mcp_socket", ControlSocket.KEY, "tunnel_health_socket", "tunnel_health_url_file",
  "tunnel_client", "logical_host", "command_budget_seconds", "kill_grace_seconds",
  "command_concurrency", "delivery_retention_minutes", "delivery_record_quota",
  "delivery_key_quota", "activity_retention_days", "tunnel_poll_timeout_seconds",
  "tunnel_poll_deadline_guardrail_seconds", "gui_scale",
  "gemini_socket", "gemini_gateway_uid", "gemini_logical_host", "gemini_allowed_origins",
  "gemini_trusted_hosts", "gemini_command_budget_seconds", "gemini_search_budget_seconds",
  "gemini_git_budget_seconds", "gemini_reservation_quota", "gemini_max_body_bytes",
)

/** tunnel-client's own cap on its long-poll wait (ADR 0005). */
private val MAX_POLL_TIMEOUT = 10.minutes

/** A hostname and nothing else: no scheme, no port, no path. */
private val HOSTNAME = Regex("[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*")

private fun logicalHost(value: String, key: String, tomlFile: Path): LogicalHost {
  if (!HOSTNAME.matches(value)) throw StartRefused(
    "$key in $tomlFile must be a bare hostname. The Runtime builds http://<host>/mcp " +
      "from it and allows exactly <host> on the MCP server, so a scheme, " +
      "port or path here would make the two disagree.",
  )
  return LogicalHost(value)
}

/**
 * Linux's `sun_path` is 108 bytes including the terminating NUL. A longer socket path is not
 * refused until something binds it, and then it arrives as a stack trace from inside Ktor.
 */
private fun refuseUnbindable(socket: Path) {
  if (socket.toString().toByteArray().size >= SUN_PATH_BYTES) throw StartRefused(
    "The socket path $socket is longer than the $SUN_PATH_BYTES bytes Linux allows a Unix socket " +
      "path, so it cannot be bound. Move it somewhere shorter in config.toml.",
  )
}

private fun refuseSocketCollisions(sockets: List<Pair<String, Path>>) {
  val seen = HashMap<Path, String>()
  for ((name, path) in sockets) {
    val normalized = path.toAbsolutePath().normalize()
    val previous = seen.put(normalized, name)
    if (previous != null) {
      throw StartRefused("Socket collision: $previous and $name both resolve to $normalized. Configure distinct socket paths.")
    }
  }
}

private const val SUN_PATH_BYTES = 108

private fun Map<String, String>.absolutePath(key: String): Path? =
  this[key]?.takeIf { it.isNotEmpty() }?.let(Path::of)?.takeIf { it.isAbsolute }

package io.github.kzagoris.proxenos.runtime

import io.github.kzagoris.proxenos.control.ControlServer
import io.github.kzagoris.proxenos.control.ControlSocket
import io.github.kzagoris.proxenos.core.Activity
import io.github.kzagoris.proxenos.core.ConnectorAcknowledgement
import io.github.kzagoris.proxenos.core.GeminiController
import io.github.kzagoris.proxenos.core.GeminiListenerControl
import io.github.kzagoris.proxenos.core.RuntimeFeed
import io.github.kzagoris.proxenos.core.RuntimeManagement
import io.github.kzagoris.proxenos.core.Tunnel
import io.github.kzagoris.proxenos.core.WorkspaceOperationsPipeline
import io.github.kzagoris.proxenos.core.WorkspaceRegistry
import io.github.kzagoris.proxenos.core.catalogFingerprint
import io.github.kzagoris.proxenos.coreapi.Origin
import io.github.kzagoris.proxenos.mcp.GeminiTransportGuard
import io.github.kzagoris.proxenos.mcp.McpClientProfile
import io.github.kzagoris.proxenos.mcp.McpEndpoint
import io.github.kzagoris.proxenos.mcp.renderedCatalogFingerprint
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking

/**
 * The composition root: the one place that sees every artifact. It sources the
 * configuration, takes the single-instance locks, builds the core, hands the ChatGPT-stamped and
 * Gemini-stamped views of it to their respective MCP endpoints, and starts the tunnel child when
 * OpenAI is configured.
 *
 * Nothing here reads standard input. A frontend starts the Runtime with no terminal attached,
 * so every reason not to start is said once on standard error and the process exits.
 *
 * Boot startup is an opt-in local installation choice managed by the frontends (ADR 0015).
 * The Runtime follows the same lifecycle whether started by systemd or a frontend.
 */
fun main(args: Array<String>) {
  try {
    when (args.firstOrNull()) {
      null -> start(System.getenv())
      "register" -> register(args.drop(1), System.getenv())
      else -> throw UsageError("Unknown command: ${args.first()}")
    }
  } catch (refused: StartRefused) {
    say(if (args.isEmpty()) "${ControlSocket.REFUSAL}${refused.message}" else "${refused.message}")
    exitProcess(REFUSED)
  } catch (usage: UsageError) {
    say("${usage.message}\n$USAGE")
    exitProcess(USAGE_ERROR)
  }
}

/** `EX_USAGE` from sysexits.h. */
private const val USAGE_ERROR = 64

/**
 * `EX_CONFIG` from sysexits.h: a refusal is nothing a restart can fix, and a supervisor told
 * this status — the unit in `docs/` is — does not try.
 */
private const val REFUSED = 78

private fun start(environment: Map<String, String>) {
  val (config, logicalHost, credentials, geminiLogicalHost) = sourceConfiguration(environment)
  privateDirectory(config.stateDirectory)
  config.mcpSocket?.parent?.let(::privateDirectory)
  privateDirectory(config.controlSocket.parent)
  config.geminiSocket?.parent?.let { parent ->
    if (!Files.isDirectory(parent)) Files.createDirectories(parent)
  }

  val instance = buildList {
    add(InstanceLock.forStateDirectory(config.stateDirectory))
    config.mcpSocket?.let { add(InstanceLock.forSocket(it)) }
    config.geminiSocket?.let { add(InstanceLock.forSocket(it)) }
  }

  // One feed, so a frontend's snapshot and its changes come from every part of the core at once.
  val feed = RuntimeFeed()
  val registry = WorkspaceRegistry(config.registryFile, feed)
  val activity = Activity(config.activityFile, config.activityRetention, feed)
  val pipeline = WorkspaceOperationsPipeline(registry, activity, config)

  val connector = if (config.openaiConfigured) {
    ConnectorAcknowledgement(config.connectorFile, feed, catalogFingerprint(pipeline.catalog))
  } else null
  val endpoint = if (config.openaiConfigured) {
    McpEndpoint(pipeline.operationsFor(Origin.ChatGpt), config.mcpSocket!!, logicalHost, McpClientProfile.ChatGpt)
  } else null
  val tunnel = if (config.openaiConfigured && credentials != null) {
    Tunnel(config, logicalHost.url, credentials, ::say)
  } else null

  val geminiCatalogFingerprint = renderedCatalogFingerprint(pipeline.catalog, McpClientProfile.Gemini)
  val geminiInternalSocket = config.controlSocket.resolveSibling("gemini-internal.sock")
  var geminiEndpoint: McpEndpoint? = null
  lateinit var gemini: GeminiController
  val geminiListener = object : GeminiListenerControl {
    override fun start(bindingId: String) {
      if (!config.geminiConfigured) return
      geminiEndpoint?.stop()
      val operations = pipeline.operationsFor(
        Origin.Gemini,
        bindingId = { gemini.currentBindingId },
        admissionOpen = { gemini.admissionOpen },
      )
      val guard = GeminiTransportGuard(
        expectedGatewayUid = config.geminiGatewayUid!!,
        expectedBindingId = { gemini.currentBindingId },
        allowedOrigins = config.geminiAllowedOrigins.toSet(),
        maxBodyBytes = config.geminiMaxBodyBytes,
        internalSocket = geminiInternalSocket,
      )
      val created = McpEndpoint(operations, config.geminiSocket!!, geminiLogicalHost, McpClientProfile.Gemini, guard)
      created.start()
      geminiEndpoint = created
      say("serving Gemini MCP on ${config.geminiSocket} as ${geminiLogicalHost.url}; catalog fingerprint $geminiCatalogFingerprint.")
    }

    override fun stop() {
      geminiEndpoint?.stop()
      geminiEndpoint = null
    }
  }
  gemini = GeminiController(config, feed, geminiCatalogFingerprint, geminiListener)

  val shutdownSignal = CountDownLatch(1)
  val management = RuntimeManagement(registry, activity, tunnel, pipeline, connector, feed, gemini) {
    shutdownSignal.countDown()
    Thread({ exitProcess(0) }, "runtime-exit").start()
  }
  val control = ControlServer(management, config.controlSocket)

  // Stop: the tunnel, Gemini listener, and every running Operation at once, so the whole costs
  // one grace period rather than two — the pipeline refuses new calls before it reaps.
  Runtime.getRuntime().addShutdownHook(
    Thread({
      say("stopping.")
      gemini.stop()
      val tunnelStopped = tunnel?.let { t -> Thread(t::stop, "tunnel-stop").apply { start() } }
      runBlocking { pipeline.stop() }
      tunnelStopped?.join()
      control.stop()
      endpoint?.stop()
      instance.forEach(InstanceLock::close)
      shutdownSignal.countDown()
    }, "runtime-stop"),
  )

  endpoint?.start()
  control.start()
  if (endpoint != null && connector != null) {
    say("serving MCP on ${config.mcpSocket} as ${logicalHost.url}; catalog fingerprint ${connector.fingerprint}.")
  }
  tunnel?.start()
  gemini.startIfEnabled()
  if (tunnel == null) {
    say("running in Gemini-only mode (OpenAI tunnel not configured).")
  }
  shutdownSignal.await()
}

/** Created owner-only, because the sockets in it are this Linux user's alone. */
internal fun privateDirectory(directory: Path) {
  if (Files.isDirectory(directory)) return
  Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
}

private fun say(line: String) = System.err.println("runtime: $line")

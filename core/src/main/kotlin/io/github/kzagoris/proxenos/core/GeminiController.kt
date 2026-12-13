package io.github.kzagoris.proxenos.core

import io.github.kzagoris.proxenos.coreapi.ActivityEntry
import io.github.kzagoris.proxenos.coreapi.ActivityOutcome
import io.github.kzagoris.proxenos.coreapi.GeminiListenerState
import io.github.kzagoris.proxenos.coreapi.GeminiStatus
import io.github.kzagoris.proxenos.coreapi.Origin
import io.github.kzagoris.proxenos.coreapi.RuntimeEvent
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Injected from `:runtime` into `:core` so `:core` stays independent of `:mcp`.
 * Owns binding/stopping the Gemini Unix-socket listener and closing its active sessions.
 */
interface GeminiListenerControl {
  fun start(bindingId: String)
  fun stop()

  companion object {
    val NO_OP: GeminiListenerControl = object : GeminiListenerControl {
      override fun start(bindingId: String) = Unit
      override fun stop() = Unit
    }
  }
}

/**
 * Owns the local Gemini surface lifecycle: enablement, nonsecret owner binding ID, durable
 * offline-safe unlink with external revocation tracking, independent catalog acknowledgement,
 * and atomic admission gating on Disable.
 */
class GeminiController(
  private val config: RuntimeConfig,
  private val feed: RuntimeFeed,
  val catalogFingerprint: String,
  private val listener: GeminiListenerControl = GeminiListenerControl.NO_OP,
) {
  private val lock = Any()
  private val openForAdmission = AtomicBoolean(false)

  private var enabled: Boolean = Files.exists(config.geminiEnabledFile)
  private var bindingId: String? = null
  private var linkedAt: Instant? = null
  private var revocationPending: Boolean = Files.exists(config.geminiRevocationPendingFile)
  private var listenerState: GeminiListenerState = GeminiListenerState.Disabled
  private var catalogUnconfirmed: Boolean = readText(config.geminiCatalogFile) != catalogFingerprint
  private var lastRootListingAt: Instant? = null
  private var lastOperationAt: Instant? = null

  init {
    readBinding()?.let { (id, at) ->
      bindingId = id
      linkedAt = at
    }
    publish()
  }

  /** Atomic gate checked by the Gemini pipeline before admitting any new Delivery. */
  val admissionOpen: Boolean get() = openForAdmission.get()

  /** Current nonsecret local binding ID, or null when unlinked. */
  val currentBindingId: String? get() = synchronized(lock) { bindingId }

  fun status(): GeminiStatus = synchronized(lock) { buildStatus() }

  /** Called at Runtime startup. Starts the Gemini listener only if explicitly enabled and not pending revocation. */
  fun startIfEnabled() = synchronized(lock) {
    if (!config.geminiConfigured || !enabled || revocationPending) {
      openForAdmission.set(false)
      listenerState = GeminiListenerState.Disabled
      publish()
      return
    }
    val id = bindingId ?: generateAndPersistBinding()
    startListenerLocked(id)
  }

  /**
   * Enables Gemini locally. Generates a fresh nonsecret binding ID if none exists, persists
   * enablement across restarts, opens admission, and starts the listener.
   */
  fun enable() = synchronized(lock) {
    require(config.geminiConfigured) {
      "Gemini is not configured on this machine. Set gemini_socket and gemini_gateway_uid in config.toml."
    }
    require(!revocationPending) {
      "External revocation is still pending from the previous Unlink. Revoke the old grant and sessions " +
        "at the gateway and issuer, verify old credentials fail, then confirm revocation before relinking."
    }
    val id = bindingId ?: generateAndPersistBinding()
    writeDurably(config.geminiEnabledFile, "enabled\n")
    enabled = true
    startListenerLocked(id)
  }

  /**
   * Atomically closes admission BEFORE shutting down the listener and sessions, then persists
   * disabled state. Already admitted Operations continue to completion in the Runtime-owned scope.
   */
  fun disable() = synchronized(lock) {
    openForAdmission.set(false)
    Files.deleteIfExists(config.geminiEnabledFile)
    enabled = false
    stopListenerLocked()
  }

  /**
   * Immediately and durably invalidates the local owner binding BEFORE reporting complete, even
   * if the gateway is offline. Marks external revocation pending until explicitly confirmed.
   */
  fun unlink() = synchronized(lock) {
    openForAdmission.set(false)
    writeDurably(config.geminiRevocationPendingFile, Instant.now().toString() + "\n")
    Files.deleteIfExists(config.geminiBindingFile)
    Files.deleteIfExists(config.geminiEnabledFile)
    bindingId = null
    linkedAt = null
    enabled = false
    revocationPending = true
    stopListenerLocked()
  }

  /** Clears the external revocation pending marker after the operator revokes the old grant and sessions. */
  fun confirmRevocation() = synchronized(lock) {
    Files.deleteIfExists(config.geminiRevocationPendingFile)
    revocationPending = false
    publish()
  }

  /** Stores the current rendered Gemini catalog fingerprint independently of ChatGPT's connector file. */
  fun acknowledgeCatalog() = synchronized(lock) {
    writeDurably(config.geminiCatalogFile, catalogFingerprint + "\n")
    catalogUnconfirmed = false
    publish()
  }

  /** Stops the listener for Runtime Stop without erasing persisted enablement or binding. */
  fun stop() = synchronized(lock) {
    openForAdmission.set(false)
    stopListenerLocked()
  }

  /** Updates last Gemini Operation and Root listing timestamps from completed Activity entries. */
  fun observeEntry(entry: ActivityEntry) = synchronized(lock) {
    if (entry.origin != Origin.Gemini) return
    val settled = entry.outcome !is ActivityOutcome.InFlight
    if (!settled) return
    var changed = false
    val at = entry.at
    if (lastOperationAt == null || at.isAfter(lastOperationAt)) {
      lastOperationAt = at
      changed = true
    }
    if (entry.tool == "list_directory" && entry.arguments == "path=." && entry.outcome is ActivityOutcome.Ok) {
      if (lastRootListingAt == null || at.isAfter(lastRootListingAt)) {
        lastRootListingAt = at
        changed = true
      }
    }
    if (changed) publish()
  }

  private fun startListenerLocked(id: String) {
    openForAdmission.set(true)
    try {
      listener.start(id)
      listenerState = GeminiListenerState.Listening
    } catch (failure: Throwable) {
      // Isolate listener failures: never crash the Runtime or ChatGPT surface.
      openForAdmission.set(false)
      listenerState = GeminiListenerState.Failed(failure.message ?: failure.toString())
    }
    publish()
  }

  private fun stopListenerLocked() {
    try {
      listener.stop()
    } catch (_: Throwable) {
      // Best-effort cleanup; admission is already closed.
    }
    listenerState = GeminiListenerState.Disabled
    publish()
  }

  private fun generateAndPersistBinding(): String {
    val id = UUID.randomUUID().toString()
    val now = Instant.now()
    writeDurably(config.geminiBindingFile, "$id\t$now\n")
    bindingId = id
    linkedAt = now
    return id
  }

  private fun readBinding(): Pair<String, Instant>? {
    val raw = readText(config.geminiBindingFile) ?: return null
    val parts = raw.split('\t')
    val id = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val at = parts.getOrNull(1)?.trim()?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: Instant.EPOCH
    return id to at
  }

  private fun readText(path: java.nio.file.Path): String? = try {
    Files.readString(path).trim().takeIf { it.isNotEmpty() }
  } catch (_: IOException) {
    null
  }

  private fun publish() {
    feed.publish(RuntimeEvent.Change.GeminiChanged(buildStatus()))
  }

  private fun buildStatus(): GeminiStatus = GeminiStatus(
    configured = config.geminiConfigured,
    enabled = enabled,
    listener = listenerState,
    bindingId = bindingId,
    linkedAt = linkedAt,
    revocationPending = revocationPending,
    catalogUnconfirmed = catalogUnconfirmed,
    lastRootListingAt = lastRootListingAt,
    lastOperationAt = lastOperationAt,
    socketPath = config.geminiSocket?.toString(),
  )
}

package io.github.kzagoris.proxenos.gui

import io.github.kzagoris.proxenos.coreapi.*
import io.github.kzagoris.proxenos.frontend.listingPrompt
import io.github.kzagoris.proxenos.frontend.rootListing
import java.time.Instant

// The five pages of the approved Guided flow; connection readings remain independent.
enum class SetupStep(val label: String) { Welcome("Welcome"), Tunnel("Tunnel"), Workspace("Workspace"), ChatGPT("ChatGPT"), TryIt("Try it") }

/** Which remote client(s) the guided setup walks the user through connecting. */
enum class SetupClient(val label: String) {
  ChatGpt("ChatGPT"),
  Gemini("Gemini"),
  Both("Both");

  val includesChatGpt: Boolean get() = this == ChatGpt || this == Both
  val includesGemini: Boolean get() = this == Gemini || this == Both
}

/** Step label adapted to the chosen client(s), preserving the original labels for ChatGPT. */
fun SetupStep.labelFor(client: SetupClient): String = when (this) {
  SetupStep.Tunnel -> when (client) {
    SetupClient.ChatGpt -> "Tunnel"
    SetupClient.Gemini -> "Gateway"
    SetupClient.Both -> "Connection"
  }
  SetupStep.ChatGPT -> when (client) {
    SetupClient.ChatGpt -> "ChatGPT"
    SetupClient.Gemini -> "Gemini"
    SetupClient.Both -> "Apps"
  }
  else -> label
}

/** Setup can use this Workspace: its Root is not Broken and it is not withheld at None. */
val WorkspaceState.usable: Boolean get() = !broken && workspace.accessLevel != AccessLevel.None

data class SetupProgress(
  val step: SetupStep = SetupStep.Welcome,
  val tunnelPart: Int = 0,
  val tunnelId: String = "",
  val furthest: SetupStep = SetupStep.Welcome,
  val associated: Boolean = false,
  val workspace: String? = null,
  val waitingSince: Long? = null,
  val waitingStart: String? = null,
  val waitingRoot: String? = null,
  val waitingName: String? = null,
  val completed: Boolean = false,
  val client: SetupClient = SetupClient.ChatGpt,
) {
  fun selected(snapshot: RuntimeEvent.Snapshot?): WorkspaceState? =
    snapshot?.workspaces?.find { it.workspace.id.value == workspace }

  /** The Root listing of the Workspace chosen, unrenamed and unmoved since the wait began (ADR 0012). */
  fun evidence(snapshot: RuntimeEvent.Snapshot?, origin: Origin? = null): ActivityEntry? {
    snapshot ?: return null
    val selected = selected(snapshot) ?: return null
    val since = waitingSince ?: return null
    val root = waitingRoot ?: return null
    if (waitingName != selected.workspace.name) return null
    val instant = Instant.ofEpochMilli(since)
    return when {
      origin != null -> snapshot.rootListing(selected.workspace.name, root, instant, origin)
      client == SetupClient.ChatGpt -> snapshot.rootListing(selected.workspace.name, root, instant, Origin.ChatGpt)
      client == SetupClient.Gemini -> snapshot.rootListing(selected.workspace.name, root, instant, Origin.Gemini)
      else -> snapshot.rootListing(selected.workspace.name, root, instant, Origin.ChatGpt)
        ?: snapshot.rootListing(selected.workspace.name, root, instant, Origin.Gemini)
    }
  }

  fun prompt(snapshot: RuntimeEvent.Snapshot?): String = listingPrompt(
    selected(snapshot)?.workspace?.name.orEmpty(),
    if (client == SetupClient.Gemini) Origin.Gemini else Origin.ChatGpt,
  )
}

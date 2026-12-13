package io.github.kzagoris.proxenos.frontend

import io.github.kzagoris.proxenos.coreapi.AccessLevel
import io.github.kzagoris.proxenos.coreapi.CommandReply
import io.github.kzagoris.proxenos.coreapi.ConnectingWords
import io.github.kzagoris.proxenos.coreapi.GeminiListenerState
import io.github.kzagoris.proxenos.coreapi.Operation
import io.github.kzagoris.proxenos.coreapi.OperationSpec
import io.github.kzagoris.proxenos.coreapi.Origin
import io.github.kzagoris.proxenos.coreapi.Outcome
import io.github.kzagoris.proxenos.coreapi.RuntimeState
import io.github.kzagoris.proxenos.coreapi.StopPhase
import io.github.kzagoris.proxenos.coreapi.TunnelComplaint
import io.github.kzagoris.proxenos.coreapi.Workspace
import io.github.kzagoris.proxenos.coreapi.WorkspaceState

/**
 * The sentences a frontend is obliged to carry, each at a place it could otherwise quietly lie.
 * Kept together, as plain paragraphs, so what every frontend says can be read and checked in one
 * place. What stays with each frontend is how it draws them: layout, the keys or buttons that act
 * on them, and their colour. Where a sentence names the frontend, it takes that name as `self`
 * ("this dashboard", "this window").
 */
object Wording {
  const val NONE_EXPLANATION: String =
    "None withholds this Workspace from ChatGPT: it is absent from discovery, and calls naming it are answered as though it does not exist. " +
      "It stops nothing already running and leaves the tunnel and the Runtime running."

  fun raiseToCommand(workspace: Workspace): List<String> =
    listOf("Raise '${workspace.name}' to Command?") + commandAuthority(workspace)

  /**
   * What Command authorises. Said when raising to it, and kept in the Workspace's detail, which
   * is the only place it survives once that confirmation is gone.
   */
  fun commandAuthority(workspace: Workspace): List<String> = listOf(
    "Commands run with the full authority of your Linux account. They are not bounded by the Root " +
      "${workspace.root}: a command can read ~/.ssh, and anything else your account can reach.",
    "There is no per-call prompt. Once it is set, this level authorises every command while nobody is watching.",
  )

  /** The stop confirmation names the command, the Workspace, the start and the elapsed. */
  fun stopCommand(command: String, workspace: String?, started: String, elapsed: String): List<String> = listOf(
    "Stop `$command` in '${workspace ?: "—"}'? It started $started and has been running $elapsed.",
    "It ran with the full authority of your Linux account. Stopping it sends TERM to its process tree and group, " +
      "waits out the grace, then sends SIGKILL.",
    "Its result will be Uncertain: what it did to this machine is unknown, and nothing is rolled back.",
  )

  const val ALREADY_STOPPING: String = "already stopping — there is no second, harder stop"

  /** A stop confirmed for a command that has already ended: nothing is confirmed as though it ran. */
  const val ALREADY_ENDED: String = "That command has already ended; there is nothing to stop."

  /** What the 64 KiB bound has dropped from a running command's buffer. */
  fun dropped(bytes: Int): String = "$bytes bytes dropped from its middle by the 64 KiB bound"

  /**
   * What is known once the stop has run its course — not that everything ended: survivors are
   * never rounded off to "stopped", and the entry is where the reaping names them.
   */
  fun stopped(command: String): String =
    "The stop ran its course for `$command`: TERM, the grace, then SIGKILL. Its result is Uncertain and nothing was rolled back; " +
      "its entry in Activity says whether anything outlived the kill."

  /** Where the one kill has got to, for a command that is still running. */
  fun stopping(phase: StopPhase): String = when (phase) {
    StopPhase.Terminating -> "stopping (TERM sent, SIGKILL after the grace) · $ALREADY_STOPPING"
    StopPhase.Killing -> "stopping (SIGKILL sent, waiting to reap it) · $ALREADY_STOPPING"
  }

  /**
   * Lowering a level does not stop running work. A promoted command's result can no longer be
   * collected either, and both are said: one without the other implies the wrong thing.
   */
  fun lowered(command: String, workspace: String, level: AccessLevel, started: String, promoted: Boolean): String =
    buildString {
      append("'$workspace' is at $level now, and that did not stop `$command`, started $started: lowering a level stops no running work, ")
      append("and it is still running with the full authority of your Linux account.")
      if (promoted) append(" Its result can no longer be collected either: get_result needs Command, so ChatGPT cannot collect what it did.")
    }

  /** What an Undelivered entry means, where it is selected. */
  const val UNDELIVERED: String =
    "Undelivered: this Operation completed on this machine and its answer never reached ChatGPT. ChatGPT saw a failure " +
      "and does not know the change was made. Nothing is replayed or retried: what it did stays done, and nothing here does it again."

  /** What an Uncertain entry means, where it is selected: never "failed", which would promise nothing changed. */
  const val UNCERTAIN: String =
    "Uncertain: what this Operation did on this machine cannot be known — it was stopped, cancelled or timed out, or its Root went " +
      "Broken partway. Unlike a failure, it does not promise that nothing changed, and nothing was rolled back."

  /** What an Unclaimed entry means, where it is selected. */
  const val UNCLAIMED: String =
    "Unclaimed: this Promoted Operation completed and nobody collected its outcome, so ChatGPT has not heard what it did. " +
      "A later get_result settles it. Below Command nothing can collect it, and only Acknowledging it settles it."

  /** What Acknowledge records, beside the act that records it. */
  const val ACKNOWLEDGE: String =
    "Acknowledge records that you have seen this outcome, as a fact of its own in Activity. It changes nothing else."

  /**
   * One catalog entry against one Workspace as it now stands: whether a call naming it would be
   * admitted, and why — in terms of the level the pipeline checks, never a guess at what the call
   * would then do.
   */
  fun admission(spec: OperationSpec, state: WorkspaceState): Pair<Boolean, String> {
    val workspace = state.workspace
    val level = workspace.accessLevel
    val required = spec.requiredLevel
    return when {
      required == null -> true to when {
        state.broken -> "needs no level; '${workspace.name}' is Broken, so it is left out of what this lists"
        level == AccessLevel.None -> "needs no level; '${workspace.name}' is at None, withheld, so it is left out of what this lists"
        else -> "needs no level; '${workspace.name}' is listed, at $level"
      }

      state.broken -> false to "needs $required; '${workspace.name}' is Broken — its Root is no longer the directory registered, " +
        "so a call naming it is refused until it is re-confirmed"

      level >= required -> true to "needs $required; '${workspace.name}' is at $level"
      level == AccessLevel.None -> false to "needs $required; '${workspace.name}' is at None, withheld — a call naming it is " +
        "answered as though no such Workspace existed"

      else -> false to "needs $required; '${workspace.name}' is at $level, so a call is refused and changes nothing"
    }
  }

  /** What else a catalog entry carries, beyond whether it is permitted. */
  fun notes(spec: OperationSpec, workspace: Workspace): List<String> = when {
    spec.name == RUN_COMMAND -> commandAuthority(workspace)
    spec.name == GET_RESULT -> listOf(
      "The level is re-checked on every call: below Command, a command already running can no longer be collected.",
    )

    spec.arguments.any { it.name == Operation.KEY_ARGUMENT } -> listOf("Tried from here, it is given a fresh request_id of its own.")
    else -> emptyList()
  }

  /** What a TryOperation came back with: the pipeline's own words, which is what ChatGPT would have been told. */
  fun tried(tool: String, workspace: String, outcome: Outcome<*>, promotedLocation: String? = null): String = when (outcome) {
    is Outcome.Ok -> {
      val promoted =
        (outcome.value as? CommandReply.Promoted)?.let {
          " It outran its call and was Promoted as Handle ${it.handle.value}${promotedLocation?.let { location -> ": $location" }.orEmpty()}."
        }
      "Tried $tool against '$workspace': ok. What it returned is in Activity.${promoted.orEmpty()}"
    }

    is Outcome.Failed -> "Tried $tool against '$workspace': failed. ${outcome.message}"
    is Outcome.Uncertain -> "Tried $tool against '$workspace': uncertain. ${outcome.message}"
  }

  fun overlap(root: String, overlaps: List<Overlap>): List<String> = buildList {
    add("$root overlaps a Root already registered:")
    for ((workspace, relation) in overlaps) add(
      when (relation) {
        Relation.Same -> "  it is the Root of '${workspace.name}' (${workspace.root}), at ${workspace.accessLevel}"
        Relation.Inside -> "  it is inside '${workspace.name}' (${workspace.root}), at ${workspace.accessLevel}"
        Relation.Contains -> "  it contains '${workspace.name}' (${workspace.root}), at ${workspace.accessLevel}"
      },
    )
    add(
      "There is no union and no intersection: each Workspace is governed by its own Access Level alone, " +
        "so a file under both is reachable at whichever level the call names.",
    )
  }

  fun reconfirm(workspace: Workspace): List<String> = listOf(
    "Re-confirm '${workspace.name}' at ${workspace.root}?",
    "It was at ${workspace.accessLevel}. It lands at Read${if (workspace.accessLevel == AccessLevel.Read) "" else ", not ${workspace.accessLevel}"}, " +
      "because the thing on disk changed identity: the directory there is no longer the one that was registered, " +
      "so a level granted to that one does not carry over to this. Raise it again once you have checked what it is.",
  )

  fun stopRuntime(): List<String> = listOf(
    "Stop the Runtime?",
    "Every running Operation is ended and left Uncertain, and nothing is rolled back. Registrations survive, " +
      "but nothing is exposed and no frontend can attach until the Runtime is started again.",
  )

  /** Boot startup is a local installation choice, independent of the current Runtime. */
  const val NO_AUTOSTART: String =
    "Automatic startup is off by default. Enable Start Runtime at boot in the Runtime detail to start " +
      "before login; otherwise open a frontend or start the Runtime after a reboot."

  const val STARTUP_DISABLED = "Automatic startup is off. The Runtime was left unchanged."
  const val STARTUP_FAILED = "Could not configure automatic startup."

  const val BOOT_STARTUP: String =
    "Run Proxenos when this machine boots, before you log in, using your saved Workspace Access Levels. " +
      "Your saved Connect or Disconnect choice and Gemini enablement are preserved (Gemini exposure before login " +
      "is subject to gateway availability)."

  const val BOOT_ACCOUNT: String =
    "Enabling this keeps your account's background user manager running before login and after logout; " +
      "its other enabled user services can also start. Disabling Proxenos startup leaves that account setting enabled."

  const val BOOT_STORAGE: String =
    "The installed release and its configuration must be accessible before login. " +
      "Storage unlocked only when you log in cannot provide boot startup."

  const val CHATGPT_MCP_STEPS: String =
    "1. Use ChatGPT on the web at https://chatgpt.com in your browser.\n" +
      "2. Open Plugins from the main sidebar, choose Add, then Add custom MCP server.\n" +
      "3. Set Connection: Tunnel. Enter the ID of the tunnel you created in OpenAI Platform, " +
      "the same tunnel ID you saved in Proxenos during tunnel setup.\n" +
      "4. Set Authentication: No authentication. Review the warning, create the plugin, and review the discovered tools.\n" +
      "5. Click Connect for your plugin when ChatGPT prompts you."

  const val CHATGPT_CONNECTION_GUIDE: String = "https://developers.openai.com/plugins/deploy/connect-chatgpt"

  /**
   * The Unconfirmed detail: the literal steps, and plainly that nothing here can check them — so
   * [acknowledge], the frontend's name for the act that records it, records the user's word and
   * says so.
   */
  fun unconfirmed(acknowledge: String): List<String> = listOf(
    "Connector Unconfirmed: this Runtime cannot verify that ChatGPT is using this Runtime's current tool list. " +
      "For an existing connector, open its Manage page in ChatGPT, choose Refresh tools, review the tools, and test in a new conversation.",
    "If no connector exists or Refresh tools fails, delete the app in ChatGPT if present, then follow these steps: ${CHATGPT_MCP_STEPS.replace('\n', ' ')}",
    "Use No authentication, not the OAuth default: this MCP endpoint does not implement OAuth. " +
      "The Runtime uses the runtime key saved on this machine to connect to the tunnel.",
    "Nothing on this machine can check whether these were done. $acknowledge records your word that they were; it is not a measurement.",
  )

  const val CONNECTOR_ACKNOWLEDGED: String =
    "Recorded your word that the connector's tool list is current. That is not a measurement: nothing here checked it."

  /**
   * The first-run credential panel. The tunnel's words verbatim and the three things only the
   * user can check — and never which of them it is, because a deleted tunnel and a rejected key
   * are the same 401.
   */
  fun connecting(since: String, words: ConnectingWords): List<String> = buildList {
    add(
      "No poll has succeeded since $since, one long-poll wait and more. It stays Connecting: " +
        "the tunnel client carries on polling by itself, and Connecting does not turn into anything else.",
    )
    words.failureCategory?.let { add("The tunnel's control-plane health says: failure_category \"$it\"") }
    add(complaint(words.complaint))
    add(
      "Only you can check these, and nothing here can tell which it is: the tunnel ID matches the tunnel you created; " +
        "the runtime key has not been revoked; the key belongs to that tunnel.",
    )
  }

  /** The tunnel's own words, quoted field by field, and never a diagnosis of ours. */
  fun complaint(complaint: TunnelComplaint?): String {
    val said = listOfNotNull(
      complaint?.statusCode?.let { "status_code $it" },
      complaint?.errorCode?.let { "error_code \"$it\"" },
      complaint?.message?.let { "message \"$it\"" },
      complaint?.mitigation?.let { "mitigation \"$it\"" },
    )
    return if (said.isEmpty()) "The tunnel said nothing about why." else "The tunnel said: ${said.joinToString(" · ")}"
  }

  /** What any cancelled confirmation or prompt leaves. */
  const val CANCELLED: String = "Cancelled; nothing was changed."

  /** Verbatim. */
  const val CONNECTED_CAVEAT: String =
    "Connected means the tunnel between this machine and OpenAI is up. It does not mean ChatGPT still has a " +
      "connector pointed at it: deleting the connector in ChatGPT leaves this reading unchanged, and its catalog " +
      "is a snapshot that must be updated explicitly."

  /** Disconnect changes only the link, never registrations or running work. */
  const val DISCONNECT: String =
    "Disconnect takes the link down: the Runtime keeps running, every Access Level is unchanged, " +
      "and no running Operation is stopped."

  const val SETUP_WIZARD: String =
    "Run the setup wizard (bin/wizard in the distribution, scripts/wizard in a checkout) " +
      "to check the setup and write the tunnel ID and runtime key."

  /** [self]'s side of the link to the Runtime — never the Runtime's own life. */
  fun attached(self: String): String =
    "Attached: $self holds the Runtime's stream. The Runtime runs whether or not a frontend is attached."

  /** The two transient readings before Attached: dialling, and waiting for a start to answer. */
  fun attaching(self: String): String = "Attaching: $self is dialling the Runtime's control socket."
  fun starting(self: String): String =
    "Starting: the Runtime was asked to start, and $self is waiting for it to answer."

  /** The Tunnel's reading, as the status line, the GUI and `tui status --json` all say it. */
  fun tunnel(state: RuntimeState): String = when (state) {
    RuntimeState.Connected -> "Connected"
    RuntimeState.Connecting -> "Connecting"
    is RuntimeState.Failed -> "Failed"
    RuntimeState.Disconnected -> "Disconnected"
  }

  /** The Connector's reading: the user's word on the catalog, never a measurement (ADR 0007). */
  fun connector(unconfirmed: Boolean): String = if (unconfirmed) "Unconfirmed" else "Confirmed"

  /**
   * A stage below one that is not running. The link is the Runtime's to hold and the catalog is
   * the Runtime's to serve, so with no Runtime there is nothing to measure — and a red reading
   * would be a claim nothing has measured.
   */
  const val CANT_TELL: String = "Can't tell"
  const val CANT_TELL_TUNNEL: String =
    "Can't tell: the link is the Runtime's to hold, so there is nothing to measure until the Runtime is running."
  const val CANT_TELL_CONNECTOR: String =
    "Can't tell: there is no catalog to compare until the Runtime is running and serving one."

  /** ADR 0007: what Confirmed can be — the user's word, never a measurement. */
  const val CONNECTOR_CONFIRMED: String =
    "Confirmed by your word. Nothing on this machine can check the connector: a connector made again and one never made read the same here."

  /** Exhaustive label for every Operation Origin. */
  fun origin(origin: Origin): String = when (origin) {
    Origin.ChatGpt -> "ChatGPT"
    Origin.Gemini -> "Gemini"
    Origin.Frontend -> "Frontend"
  }

  /** Local Gemini listener state wording. A bound socket proves local readiness only. */
  fun geminiListener(state: GeminiListenerState): String = when (state) {
    GeminiListenerState.Disabled -> "Disabled"
    GeminiListenerState.Listening -> "Listening"
    is GeminiListenerState.Failed -> "Failed"
  }

  /** Which remote clients a Workspace Access Level change applies to. */
  fun affectedClients(openaiConfigured: Boolean, geminiEnabled: Boolean): String = when {
    openaiConfigured && geminiEnabled -> "Applies to both ChatGPT and Gemini."
    geminiEnabled -> "Applies to Gemini."
    openaiConfigured -> "Applies to ChatGPT."
    else -> "No remote client is currently active."
  }

  /** Complete exposure shown before confirming local Gemini enablement. */
  fun enableGeminiExposure(workspaces: List<WorkspaceState>): List<String> = buildList {
    add("Enable Gemini Chat access on this Runtime?")
    add(
      "Enabling Gemini authorizes one owner (via your local HTTPS gateway) to use all current and future " +
        "Workspaces at their actual Access Levels. Gemini Chat History may retain returned file contents and outputs, " +
        "and previously returned data cannot be recalled.",
    )
    add(
      "Any Workspace at Command grants the full authority of your Linux account (wider than its Root). " +
        "If Start Runtime at boot is also enabled, Gemini exposes Workspaces before login subject to gateway availability.",
    )
    if (workspaces.isEmpty()) {
      add("Current Workspaces: none registered.")
    } else {
      add("Current Workspaces:")
      workspaces.forEach { state ->
        val brokenNote = if (state.broken) " (Broken)" else ""
        add("  ${state.workspace.name}: ${state.workspace.root} — ${state.workspace.accessLevel}$brokenNote")
      }
    }
  }

  const val GEMINI_CATALOG_ACKNOWLEDGED: String =
    "Recorded your word that Gemini's custom app reflects this Runtime's current catalog. Nothing here checked Gemini."

  const val GEMINI_UNLINKED: String =
    "Local Gemini owner binding invalidated and listener closed. External revocation remains pending until you " +
      "revoke the grant and sessions at the gateway and issuer and confirm revocation."

  const val GEMINI_REVOCATION_CONFIRMED: String =
    "External revocation confirmed. You may now enable Gemini to generate a fresh binding ID."
}

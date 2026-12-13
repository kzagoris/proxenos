package io.github.kzagoris.proxenos.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import io.github.kzagoris.proxenos.coreapi.GeminiListenerState
import io.github.kzagoris.proxenos.coreapi.RuntimeState
import io.github.kzagoris.proxenos.frontend.Attachment
import io.github.kzagoris.proxenos.frontend.Reason
import io.github.kzagoris.proxenos.frontend.Wording
import io.github.kzagoris.proxenos.frontend.StartupAction
import io.github.kzagoris.proxenos.frontend.StartupState
import io.github.kzagoris.proxenos.gui.res.*
import org.jetbrains.compose.resources.DrawableResource

private const val SELF = "this window"

private fun Stage.icon(): DrawableResource = when (this) {
  Stage.Runtime -> Res.drawable.power_settings_new
  Stage.Tunnel -> Res.drawable.link
  Stage.Connector -> Res.drawable.extension
  Stage.Gemini -> Res.drawable.smart_toy
}

/** What the Runtime stage says beyond its word: this window's link, or why there is none. */
@Composable
internal fun RuntimeWords(state: GuiState) {
  val muted = MaterialTheme.colorScheme.onSurfaceVariant
  when (val attachment = state.attachment) {
    Attachment.Starting -> Text(Wording.starting(SELF), color = muted)
    Attachment.Attaching -> Text(Wording.attaching(SELF), color = muted)
    is Attachment.Attached -> Text(Wording.attached(SELF), color = muted)
    is Attachment.Absent -> {
      (attachment.reason as? Reason.StartFailed)?.let { Text(it.words) }
      Text("This window holds no stream from a Runtime, so it shows nothing of what is exposed.", color = muted)
    }
  }
}

@Composable
internal fun ConnectionPane(state: GuiState, send: (GuiIntent) -> Unit, compact: Boolean) {
  val colours = MaterialTheme.colorScheme
  val rows = remember { Stage.entries.associateWith { FocusRequester() } }
  var focused by remember { mutableStateOf<Stage?>(null) }
  // GUI-SPEC §5: ↑/↓/Home/End move and selection follows. In the compact list a selection would
  // replace the list with its detail, so there they move focus alone.
  val keys = Modifier.listKeys(Stage.entries, { focused }) { to ->
    rows.getValue(to).requestFocus()
    if (!compact) send(GuiIntent.ShowStage(to))
  }
  val list = @Composable { modifier: Modifier ->
    BoxWithConstraints(modifier) {
      val narrow = maxWidth < 220.dp
      Column(Modifier.fillMaxWidth().then(keys).padding(Look.pad), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Stage.entries.forEach { stage ->
          val selected = !compact && (state.stage ?: Stage.Runtime) == stage
          Row(
            Modifier.fillMaxWidth().height(if (narrow) 56.dp else Look.row + 4.dp).clip(RoundedCornerShape(Look.corner))
              .background(if (selected) colours.secondaryContainer else Color.Transparent)
              .focusRequester(rows.getValue(stage))
              .onFocusChanged { if (it.isFocused) focused = stage else if (focused == stage) focused = null }
              .selectable(selected) { send(GuiIntent.ShowStage(stage)) }.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            if (narrow) Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Ic(stage.icon(), colours.onSurfaceVariant)
                Text(stage.name, style = MaterialTheme.typography.bodyMedium)
              }
              StatusWord(state.reading(stage))
            } else {
              Ic(stage.icon(), colours.onSurfaceVariant)
              Text(stage.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
              StatusWord(state.reading(stage))
            }
          }
        }
      }
    }
  }
  when {
    compact && state.stage == null -> list(Modifier.fillMaxWidth())
    compact -> StageDetail(state, state.stage!!, send, Modifier.fillMaxSize())
    // Just above the compact breakpoint the sidebar takes 228 dp: the list gives way to the detail.
    else -> BoxWithConstraints(Modifier.fillMaxSize()) {
      val listWidth = minOf(320.dp, maxWidth * 0.4f)
      Row(Modifier.fillMaxSize()) {
        list(Modifier.width(listWidth).fillMaxHeight().hairlineEnd(colours.outlineVariant))
        StageDetail(state, state.stage ?: Stage.Runtime, send, Modifier.weight(1f).fillMaxHeight())
      }
    }
  }
}

@Composable
private fun StageDetail(state: GuiState, stage: Stage, send: (GuiIntent) -> Unit, modifier: Modifier) {
  val muted = MaterialTheme.colorScheme.onSurfaceVariant
  Column(modifier.verticalScroll(rememberScrollState()).padding(Look.pad), verticalArrangement = Arrangement.spacedBy(Look.gap * 1.5f)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      Text(stage.name, style = MaterialTheme.typography.headlineSmall)
      StatusWord(state.reading(stage))
    }
    if (state.setup != null) Btn("Continue setup", { send(GuiIntent.OpenSetup) }, primary = true)
    Section("Reading")
    val snapshot = state.snapshot
    when (stage) {
      Stage.Runtime -> {
        RuntimeWords(state)
        if (snapshot != null) Btn("Stop Runtime…", { send(GuiIntent.AskStop) }, enabled = state.canStop)
        else Btn("Start Runtime", { send(GuiIntent.StartRuntime) }, enabled = state.canStart, primary = true,
          icon = Res.drawable.power_settings_new)
        Text("Closing this window leaves the Runtime running: it never stops, disconnects or withholds anything.",
          style = MaterialTheme.typography.bodySmall, color = muted)
        Section("Start Runtime at boot")
        val startup = state.startup
        Text("Automatic startup · ${startup?.label ?: "Checking…"}")
        startup?.let { Text(it.words, color = muted) }
        Text(Wording.BOOT_STARTUP)
        Text(Wording.BOOT_ACCOUNT, style = MaterialTheme.typography.bodySmall, color = muted)
        Text(Wording.BOOT_STORAGE, style = MaterialTheme.typography.bodySmall, color = muted)
        startup?.launcher?.let { Text("Registered installation: $it", style = MaterialTheme.typography.bodySmall, color = muted) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (startup?.canEnable == true && startup.state != StartupState.On)
            Btn("Enable", { send(GuiIntent.ConfigureStartup(StartupAction.Enable)) }, enabled = !state.startupBusy)
          if (startup?.canDisable == true)
            Btn("Disable", { send(GuiIntent.ConfigureStartup(StartupAction.Disable)) }, enabled = !state.startupBusy)
          if (startup?.canUseInstallation == true)
            Btn("Use this installation", { send(GuiIntent.ConfigureStartup(StartupAction.UseInstallation)) }, enabled = !state.startupBusy)
          Btn("Refresh", { send(GuiIntent.RefreshStartup) }, enabled = !state.startupBusy)
        }
        if (state.startupBusy) Text("Updating automatic startup…", color = muted)
      }
      Stage.Tunnel -> {
        if (snapshot != null && !snapshot.openaiConfigured) {
          Text("OpenAI tunnel is not configured on this Gemini-only Runtime.", color = muted)
        } else {
          when (val tunnel = snapshot?.runtime?.state) {
            null -> Text(Wording.CANT_TELL_TUNNEL, color = muted)
            RuntimeState.Connected -> Text("The last successful poll is recent: the link is up.")
            is RuntimeState.Failed -> Text(Wording.complaint(tunnel.complaint))
            RuntimeState.Connecting -> snapshot.connectingWords?.let { words ->
              Section("First-run credentials")
              Wording.connecting(clock.format(snapshot.runtime.enteredAt), words).forEach { Text(it) }
              Text(Wording.SETUP_WIZARD)
            } ?: Text("No poll has succeeded yet since ${clock.format(snapshot.runtime.enteredAt)}.", color = muted)
            RuntimeState.Disconnected -> Text(
              "You took the link down. Disconnect is not Stop and not Access Level None: the Runtime keeps running " +
                "and every Access Level is unchanged.",
            )
          }
          if (snapshot != null) {
            Text(Wording.DISCONNECT)
            if (snapshot.runtime.state == RuntimeState.Disconnected)
              Btn("Connect", { send(GuiIntent.ConnectTunnel) }, enabled = state.canConnect, icon = Res.drawable.link)
            else Btn("Disconnect", { send(GuiIntent.DisconnectTunnel) }, enabled = state.canDisconnect, icon = Res.drawable.link_off)
          }
          // Whatever the link reads, restoring it would not show whether ChatGPT still has a connector.
          Text(Wording.CONNECTED_CAVEAT, color = muted)
        }
      }
      Stage.Connector -> when {
        snapshot == null -> Text(Wording.CANT_TELL_CONNECTOR, color = muted)
        !snapshot.openaiConfigured -> Text("OpenAI connector is not configured on this Gemini-only Runtime.", color = muted)
        snapshot.connectorUnconfirmed -> {
          Wording.unconfirmed("I updated the connector").forEach { Text(it) }
          Btn("I updated the connector", { send(GuiIntent.AcknowledgeConnector) }, enabled = state.canAcknowledgeConnector)
        }
        else -> Text(Wording.CONNECTOR_CONFIRMED)
      }
      Stage.Gemini -> when {
        snapshot == null -> Text("Can't tell until the Runtime is running.", color = muted)
        !snapshot.gemini.configured -> Text(
          "Gemini is not configured. Set gemini_socket and gemini_gateway_uid in config.toml and follow docs/GEMINI_GATEWAY.md.",
          color = muted,
        )
        else -> {
          val g = snapshot.gemini
          Text("Listener: ${Wording.geminiListener(g.listener)} · A bound socket proves local readiness only.")
          (g.listener as? GeminiListenerState.Failed)?.let { Text("Listener error: ${it.reason}") }
          g.socketPath?.let { Text("Socket: $it", style = MaterialTheme.typography.bodySmall, color = muted) }
          Text("Owner binding ID: ${g.bindingId ?: "unlinked"}", style = MaterialTheme.typography.bodySmall, color = muted)
          Text(
            "Last Gemini Root listing: ${g.lastRootListingAt?.let(clock::format) ?: "none"} · " +
              "Last Gemini Operation: ${g.lastOperationAt?.let(clock::format) ?: "none"}",
            style = MaterialTheme.typography.bodySmall, color = muted,
          )
          if (g.revocationPending) {
            Text(Wording.GEMINI_UNLINKED)
            Btn("Confirm external revocation", { send(GuiIntent.ConfirmGeminiRevocation) }, enabled = state.canConfirmGeminiRevocation)
          }
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!g.enabled) {
              Btn("Enable Gemini…", { send(GuiIntent.AskEnableGemini) }, enabled = state.canEnableGemini, primary = true)
            } else {
              Btn("Disable Gemini", { send(GuiIntent.DisableGemini) }, enabled = state.canDisableGemini)
            }
            if (g.bindingId != null || g.enabled) {
              Btn("Unlink Gemini", { send(GuiIntent.UnlinkGemini) }, enabled = state.canUnlinkGemini)
            }
          }
          Section("Gemini catalog")
          if (g.catalogUnconfirmed) {
            Text("Unconfirmed: refresh or recreate your custom app in Gemini web, then confirm below.")
            Btn("I updated Gemini tools", { send(GuiIntent.AcknowledgeGeminiCatalog) }, enabled = state.canAcknowledgeGeminiCatalog)
          } else {
            Text(Wording.GEMINI_CATALOG_ACKNOWLEDGED, color = muted)
          }
        }
      }
    }
  }
}

package io.github.kzagoris.proxenos.gui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.kzagoris.proxenos.coreapi.AccessLevel
import io.github.kzagoris.proxenos.coreapi.ActivityEntry
import io.github.kzagoris.proxenos.coreapi.ActivityEntryId
import io.github.kzagoris.proxenos.coreapi.ActivityOutcome
import io.github.kzagoris.proxenos.coreapi.Origin
import io.github.kzagoris.proxenos.coreapi.RunningOperation
import io.github.kzagoris.proxenos.coreapi.RuntimeEvent
import io.github.kzagoris.proxenos.coreapi.RuntimeStart
import io.github.kzagoris.proxenos.coreapi.RuntimeStartId
import io.github.kzagoris.proxenos.coreapi.RuntimeState
import io.github.kzagoris.proxenos.coreapi.RuntimeStatus
import io.github.kzagoris.proxenos.coreapi.Workspace
import io.github.kzagoris.proxenos.coreapi.WorkspaceId
import io.github.kzagoris.proxenos.coreapi.WorkspaceState
import io.github.kzagoris.proxenos.frontend.Attachment
import io.github.kzagoris.proxenos.frontend.RUN_COMMAND
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds

private val previewAt = Instant.parse("2026-12-03T10:24:00Z")
private val previewStart = RuntimeStart(RuntimeStartId("preview-start"), previewAt.minusSeconds(3600))
private val previewNotes = Workspace(WorkspaceId("preview-notes"), "notes", "/home/alex/notes", AccessLevel.Read)
private val previewSource = Workspace(WorkspaceId("preview-source"), "proxenos", "/home/alex/Projects/proxenos", AccessLevel.Command)
private val previewArchive =
  Workspace(WorkspaceId("preview-archive"), "archive", "/home/alex/archive", AccessLevel.None)

private val previewActivities = listOf(
  previewEntry("preview-list", "list_files", "path=.", ActivityOutcome.Ok("README.md\nnotes\nsrc")),
  previewEntry("preview-read", "read_file", "path=README.md", ActivityOutcome.Ok("# Proxenos")),
  previewEntry(
    "preview-write",
    "write_file",
    "path=notes/todo.md",
    ActivityOutcome.Uncertain("The command was cancelled after the write began."),
  ),
  previewEntry("preview-command", RUN_COMMAND, "command=gradle test", ActivityOutcome.InFlight),
)

private val previewSnapshot = RuntimeEvent.Snapshot(
  workspaces = listOf(
    WorkspaceState(previewNotes, broken = false),
    WorkspaceState(previewSource, broken = false),
    WorkspaceState(previewArchive, broken = true),
  ),
  runtime = RuntimeStatus(RuntimeState.Connected, previewAt.minusSeconds(600)),
  running = listOf(
    RunningOperation(
      ActivityEntryId("preview-command"),
      Origin.ChatGpt,
      previewSource.name,
      RUN_COMMAND,
      "command=gradle test",
      previewAt.minusSeconds(12),
      promoted = true,
    ),
  ),
  activity = previewActivities,
  start = previewStart,
  connectorUnconfirmed = true,
)

private fun previewEntry(
  id: String,
  tool: String,
  arguments: String,
  outcome: ActivityOutcome,
): ActivityEntry = ActivityEntry(
  id = ActivityEntryId(id),
  at = previewAt.minusSeconds(id.length.toLong()),
  runtimeStart = previewStart.id,
  origin = Origin.ChatGpt,
  workspace = if (tool == RUN_COMMAND) previewSource.name else previewNotes.name,
  tool = tool,
  arguments = arguments,
  elapsed = if (outcome == ActivityOutcome.InFlight) null else 240.milliseconds,
  outcome = outcome,
  deliveries = 0,
  acknowledgedAt = null,
)

@Composable
private fun attachedPreview(
  destination: Destination = Destination.Workspaces,
  workspace: WorkspaceId? = previewNotes.id,
  activity: ActivityEntryId? = null,
  dark: Boolean = false,
  compact: Boolean = false,
) {
  ProxenosTheme(dark) {
    Box(if (compact) Modifier.size(480.dp, 720.dp) else Modifier.size(1100.dp, 760.dp)) {
      Shell(
        GuiState(
          attachment = Attachment.Attached(previewSnapshot),
          destination = destination,
          workspace = workspace,
          activity = activity,
        ),
        send = {},
      )
    }
  }
}

@Preview(name = "Workspaces", widthDp = 1100, heightDp = 760)
@Composable
fun ProxenosWorkspacesPreview() {
  attachedPreview()
}

@Preview(name = "Activity - dark", widthDp = 1100, heightDp = 760)
@Composable
fun ProxenosActivityPreview() {
  attachedPreview(
    destination = Destination.Activity,
    workspace = null,
    activity = ActivityEntryId("preview-write"),
    dark = true,
  )
}

@Preview(name = "Connection", widthDp = 1100, heightDp = 760)
@Composable
fun ProxenosConnectionPreview() {
  attachedPreview(
    destination = Destination.Connection,
    workspace = null,
  )
}

@Preview(name = "Workspaces - compact", widthDp = 480, heightDp = 720)
@Composable
fun ProxenosCompactPreview() {
  attachedPreview(workspace = null, compact = true)
}

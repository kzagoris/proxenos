package io.github.kzagoris.proxenos.core

import io.github.kzagoris.proxenos.coreapi.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir

class GeminiCoreTest {
  @TempDir
  lateinit var temporary: Path

  private fun minimalPng(): ByteArray {
    // Minimal 33-byte PNG signature + IHDR chunk header recognized by assetMetadata.
    val bytes = ByteArray(40)
    val sig = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    sig.copyInto(bytes, 0)
    "IHDR".toByteArray(Charsets.US_ASCII).copyInto(bytes, 12)
    return bytes
  }

  private fun config(
    stateDir: Path = temporary.resolve("state"),
    reservationQuota: Int = 64,
    commandBudget: kotlin.time.Duration = 200.milliseconds,
  ): RuntimeConfig = RuntimeConfig(
    stateDirectory = Files.createDirectories(stateDir),
    controlSocket = temporary.resolve("control.sock"),
    commandBudget = commandBudget,
    geminiCommandBudget = commandBudget,
    geminiSocket = temporary.resolve("gemini.sock"),
    geminiGatewayUid = 1000,
    geminiReservationQuota = reservationQuota,
    deliveryRecordQuota = 4,
    deliveryKeyQuota = 8,
  )

  private suspend fun setupWorkspace(
    registry: WorkspaceRegistry,
    name: String = "proj",
    level: AccessLevel = AccessLevel.Command,
  ): Path {
    val root = Files.createDirectories(temporary.resolve(name))
    val ws = registry.perform(ManagementAct.Register(root.toString(), name))
    registry.perform(ManagementAct.SetLevel(ws.id, level))
    return root
  }

  @Test
  fun `Gemini and ChatGPT key spaces are partitioned and Gemini cannot evict ChatGPT records`() = runBlocking {
    val cfg = config()
    val feed = RuntimeFeed()
    val registry = WorkspaceRegistry(cfg.registryFile, feed)
    val activity = Activity(cfg.activityFile, cfg.activityRetention, feed)
    val pipeline = WorkspaceOperationsPipeline(registry, activity, cfg)
    val root = setupWorkspace(registry)

    val chatGpt = pipeline.operationsFor(Origin.ChatGpt)
    val gemini = pipeline.operationsFor(Origin.Gemini, bindingId = { "binding-1" })

    // Same request_id executes independently on ChatGPT and Gemini.
    val cgWrite = Operation.WriteFile("proj", "cg.txt", "from-chatgpt", deliveryKey = "shared-key")
    val gmWrite = Operation.WriteFile("proj", "gm.txt", "from-gemini", deliveryKey = "shared-key")
    assertIs<Outcome.Ok<FileWritten>>(chatGpt.perform(cgWrite))
    assertIs<Outcome.Ok<FileWritten>>(gemini.perform(gmWrite))
    assertEquals("from-chatgpt", Files.readString(root.resolve("cg.txt")))
    assertEquals("from-gemini", Files.readString(root.resolve("gm.txt")))

    // Flood Gemini past deliveryRecordQuota (4) and deliveryKeyQuota (8).
    for (i in 1..12) {
      assertIs<Outcome.Ok<FileWritten>>(
        gemini.perform(Operation.WriteFile("proj", "g-$i.txt", "v$i", deliveryKey = "gem-$i")),
      )
    }

    // ChatGPT's original record is still intact and answers as a recorded repeat without re-running.
    val repeated = assertIs<Outcome.Ok<FileWritten>>(chatGpt.perform(cgWrite))
    assertTrue(repeated.recorded)
    pipeline.stop()
  }

  @Test
  fun `durable Gemini reservations refuse post-restart repeats, release on failure, and fail closed at capacity`() = runBlocking {
    val stateDir = Files.createDirectories(temporary.resolve("state-res"))
    val cfg1 = config(stateDir = stateDir, reservationQuota = 2)
    val feed1 = RuntimeFeed()
    val registry1 = WorkspaceRegistry(cfg1.registryFile, feed1)
    val activity1 = Activity(cfg1.activityFile, cfg1.activityRetention, feed1)
    val pipeline1 = WorkspaceOperationsPipeline(registry1, activity1, cfg1)
    val root = setupWorkspace(registry1, level = AccessLevel.Write)
    val gemini1 = pipeline1.operationsFor(Origin.Gemini, bindingId = { "bind-A" })

    // 1. Confirmed failure (missing parent dir) releases its reservation.
    val failedOp = Operation.WriteFile("proj", "missing/file.txt", "nope", deliveryKey = "fail-key")
    assertIs<Outcome.Failed>(gemini1.perform(failedOp))

    // 2. Two successful mutations fill quota=2.
    assertIs<Outcome.Ok<FileWritten>>(
      gemini1.perform(Operation.WriteFile("proj", "one.txt", "1", deliveryKey = "k1")),
    )
    assertIs<Outcome.Ok<FileWritten>>(
      gemini1.perform(Operation.WriteFile("proj", "two.txt", "2", deliveryKey = "k2")),
    )

    // 3. Third mutation fails closed on capacity exhaustion without changing disk.
    val overCap = assertIs<Outcome.Failed>(
      gemini1.perform(Operation.WriteFile("proj", "three.txt", "3", deliveryKey = "k3")),
    )
    assertIs<Failure.ReservationStoreUnavailable>(overCap.reason)
    assertFalse(Files.exists(root.resolve("three.txt")))
    pipeline1.stop()

    // 4. Restart Runtime: k1 is refused with KeyReservedAfterRestart + inspect Activity wording.
    val cfg2 = config(stateDir = stateDir, reservationQuota = 10)
    val feed2 = RuntimeFeed()
    val registry2 = WorkspaceRegistry(cfg2.registryFile, feed2)
    val activity2 = Activity(cfg2.activityFile, cfg2.activityRetention, feed2)
    val pipeline2 = WorkspaceOperationsPipeline(registry2, activity2, cfg2)
    val gemini2 = pipeline2.operationsFor(Origin.Gemini, bindingId = { "bind-A" })

    val afterRestart = assertIs<Outcome.Failed>(
      gemini2.perform(Operation.WriteFile("proj", "one.txt", "1", deliveryKey = "k1")),
    )
    assertIs<Failure.KeyReservedAfterRestart>(afterRestart.reason)
    assertContains(afterRestart.message, "Activity")

    // Released failed key can run cleanly after restart.
    Files.createDirectories(root.resolve("missing"))
    assertIs<Outcome.Ok<FileWritten>>(gemini2.perform(failedOp))
    pipeline2.stop()
  }

  @Test
  fun `Handle ownership isolates Gemini, ChatGPT, and rotated bindings before workspace checks`() = runBlocking {
    val stateDir = Files.createDirectories(temporary.resolve("state-handle"))
    val cfg = config(stateDir = stateDir, commandBudget = 150.milliseconds)
    val feed = RuntimeFeed()
    val registry = WorkspaceRegistry(cfg.registryFile, feed)
    val activity = Activity(cfg.activityFile, cfg.activityRetention, feed)
    val pipeline = WorkspaceOperationsPipeline(registry, activity, cfg)
    setupWorkspace(registry, "proj", AccessLevel.Command)
    setupWorkspace(registry, "other", AccessLevel.Command)

    val binding = AtomicReference("bind-1")
    val gemini = pipeline.operationsFor(Origin.Gemini, bindingId = { binding.get() })
    val chatGpt = pipeline.operationsFor(Origin.ChatGpt)

    val promoted = assertIs<CommandReply.Promoted>(
      assertIs<Outcome.Ok<CommandReply>>(
        gemini.perform(Operation.RunCommand("proj", "sleep 0.5; echo done", deliveryKey = "cmd-1")),
      ).value,
    )

    // Foreign client (ChatGPT) gets NoSuchHandle even when naming a different workspace.
    val cgWrongWs = assertIs<Outcome.Failed>(chatGpt.perform(Operation.GetResult("other", promoted.handle.value)))
    assertIs<Failure.NoSuchHandle>(cgWrongWs.reason)
    val cgSameWs = assertIs<Outcome.Failed>(chatGpt.perform(Operation.GetResult("proj", promoted.handle.value)))
    assertIs<Failure.NoSuchHandle>(cgSameWs.reason)

    // Rotated Gemini binding also gets NoSuchHandle.
    binding.set("bind-2")
    val rotated = assertIs<Outcome.Failed>(gemini.perform(Operation.GetResult("proj", promoted.handle.value)))
    assertIs<Failure.NoSuchHandle>(rotated.reason)

    // Original Gemini binding collects the result cleanly.
    binding.set("bind-1")
    val collected = withTimeout(5.seconds) {
      var result: Collected? = null
      while (result !is Collected.Reached) {
        delay(50.milliseconds)
        result = assertIs<Outcome.Ok<Collected>>(
          gemini.perform(Operation.GetResult("proj", promoted.handle.value)),
        ).value
      }
      result
    }
    assertEquals("done\n", assertIs<Outcome.Ok<CommandResult>>(collected.outcome).value.output)
    pipeline.stop()
  }

  @Test
  fun `delayed Gemini write and inline import survive caller cancellation on Disable, mark Undelivered, and settle on repeat`() = runBlocking {
    val cfg = config()
    val feed = RuntimeFeed()
    val registry = WorkspaceRegistry(cfg.registryFile, feed)
    val activity = Activity(cfg.activityFile, cfg.activityRetention, feed)
    val locks = PathLocks()
    val pipeline = WorkspaceOperationsPipeline(registry, activity, Operation.SEARCH_BUDGET, locks)
    val root = setupWorkspace(registry, "proj", AccessLevel.Write)

    val open = AtomicBoolean(true)
    val gemini = pipeline.operationsFor(Origin.Gemini, bindingId = { "bind-1" }, admissionOpen = { open.get() })

    // 1. Delayed write_file held on path lock while caller is cancelled (simulating listener shutdown).
    val target = root.resolve("delayed.txt")
    val writeOp = Operation.WriteFile("proj", "delayed.txt", "persisted-through-shutdown", deliveryKey = "w-delayed")
    locks.withPathLock(target.toString()) {
      val call = async(Dispatchers.IO) { gemini.perform(writeOp) }
      withTimeout(5.seconds) { while (activity.entries().none { it.tool == "write_file" }) delay(10.milliseconds) }
      // Close admission & cancel caller coroutine while work is waiting on lock.
      open.set(false)
      call.cancelAndJoin()
      assertTrue(call.isCancelled)
    }
    // Work finishes in Runtime-owned scope and writes the file to disk!
    withTimeout(5.seconds) {
      while (!Files.exists(target) || activity.entries().single { it.tool == "write_file" }.outcome !is ActivityOutcome.Undelivered) {
        delay(20.milliseconds)
      }
    }
    assertEquals("persisted-through-shutdown", Files.readString(target))
    val writeEntry = activity.entries().single { it.tool == "write_file" }
    assertIs<ActivityOutcome.Undelivered>(writeEntry.outcome)

    // New Delivery is blocked while disabled.
    val blocked = assertIs<Outcome.Failed>(gemini.perform(Operation.ListWorkspaces))
    assertEquals(Failure.ListenerDisabled, blocked.reason)

    // Re-enable and repeat the same request_id: settles Undelivered and returns recorded result.
    open.set(true)
    val repeated = assertIs<Outcome.Ok<FileWritten>>(gemini.perform(writeOp))
    assertTrue(repeated.recorded)
    assertIs<ActivityOutcome.Ok>(activity.entries().single { it.id == writeEntry.id }.outcome)

    // 2. Inline PNG import also survives caller cancellation and settles on repeat.
    val png = minimalPng()
    val imgTarget = root.resolve("pic.png")
    val importOp = Operation.ImportAttachment(
      "proj", "pic.png",
      AttachmentReference(mimeType = "image/png", inlineBase64 = Base64.getEncoder().encodeToString(png)),
      deliveryKey = "imp-delayed",
    )
    locks.withPathLock(imgTarget.toString()) {
      val call = async(Dispatchers.IO) { gemini.perform(importOp) }
      withTimeout(5.seconds) { while (activity.entries().none { it.tool == "import_attachment" }) delay(10.milliseconds) }
      call.cancelAndJoin()
    }
    withTimeout(5.seconds) {
      while (!Files.exists(imgTarget) || activity.entries().single { it.tool == "import_attachment" }.outcome !is ActivityOutcome.Undelivered) {
        delay(20.milliseconds)
      }
    }
    assertContentEquals(png, Files.readAllBytes(imgTarget))
    val repeatImport = assertIs<Outcome.Ok<AssetImported>>(gemini.perform(importOp))
    assertTrue(repeatImport.recorded)
    assertIs<ActivityOutcome.Ok>(activity.entries().single { it.tool == "import_attachment" }.outcome)
    pipeline.stop()
  }

  @Test
  fun `GeminiController starts disabled, persists enablement, unlinks durably offline, and requires revocation confirmation`() {
    val stateDir = Files.createDirectories(temporary.resolve("state-ctrl"))
    val cfg = config(stateDir = stateDir)
    val feed = RuntimeFeed()
    var startedWith: String? = null
    var stopCount = 0
    val listener = object : GeminiListenerControl {
      override fun start(bindingId: String) { startedWith = bindingId }
      override fun stop() { stopCount++ }
    }

    val ctrl = GeminiController(cfg, feed, "gem-fp-1", listener)
    assertFalse(ctrl.status().enabled)
    assertEquals(GeminiListenerState.Disabled, ctrl.status().listener)
    assertTrue(ctrl.status().catalogUnconfirmed)

    ctrl.enable()
    val firstBinding = assertNotNull(ctrl.currentBindingId)
    assertEquals(firstBinding, startedWith)
    assertTrue(ctrl.status().enabled)
    assertEquals(GeminiListenerState.Listening, ctrl.status().listener)
    assertTrue(ctrl.admissionOpen)

    ctrl.acknowledgeCatalog()
    assertFalse(ctrl.status().catalogUnconfirmed)

    // Unlink immediately invalidates binding and marks revocationPending even offline.
    ctrl.unlink()
    assertNull(ctrl.currentBindingId)
    assertFalse(ctrl.admissionOpen)
    assertTrue(ctrl.status().revocationPending)
    assertEquals(GeminiListenerState.Disabled, ctrl.status().listener)
    assertTrue(stopCount >= 1)

    // Relinking is refused until external revocation is confirmed.
    assertFailsWith<IllegalArgumentException> { ctrl.enable() }

    ctrl.confirmRevocation()
    assertFalse(ctrl.status().revocationPending)

    ctrl.enable()
    val secondBinding = assertNotNull(ctrl.currentBindingId)
    assertNotEquals(firstBinding, secondBinding)
  }

  @Test
  fun `unknown Origin in Activity is guarded when folding and survives prune verbatim`() {
    val file = temporary.resolve("activity-unknown")
    val activity = Activity(file)
    val known = activity.open(Origin.Gemini, "proj", "list_workspaces", "", ownerBinding = "b1")
    activity.complete(known, ActivityOutcome.Ok("1 Workspace"))

    val futureLine = "open\tid=future-1\tat=${java.time.Instant.now()}\tstart=${activity.start.value}\torigin=FutureClient\tworkspace=proj\ttool=read_file\targs=path=a"
    Files.writeString(file, Files.readString(file) + futureLine + "\n")

    val reloaded = Activity(file)
    val entries = reloaded.entries()
    assertEquals(listOf(known), entries.map { it.id })
    assertEquals(Origin.Gemini, entries.single().origin)
    // Raw future line survives prune untouched and is never classified as Frontend.
    reloaded.prune()
    assertContains(Files.readString(file), futureLine)
  }
}

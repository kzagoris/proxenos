package io.github.kzagoris.proxenos.core

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.text.Charsets.UTF_8

/**
 * Durable key reservations for Gemini mutations (ADR 0004).
 *
 * An operator-managed HTTPS gateway can outlive a Runtime restart. Before any new Gemini mutation
 * takes effect, a keyed SHA-256 digest of `(ownerBinding, request_id)` is fsynced here, serialized
 * with the in-memory Delivery store. Reply bodies stay in memory only.
 *
 * - Reservations loaded from an earlier Runtime start refuse repeats after restart with an
 *   explicit instruction to inspect Activity before acting again — never reconstructing success.
 * - Confirmed `Outcome.Failed` releases its reservation.
 * - Storage errors and capacity exhaustion fail closed before any mutation begins.
 */
internal class GeminiReservations(
  private val file: Path?,
  private val quota: Int = DEFAULT_QUOTA,
) {
  private val lock = Any()
  private val priorStart = LinkedHashSet<String>()
  private val currentStart = LinkedHashSet<String>()
  private var loadFailure: String? = null

  init {
    if (file != null) {
      try {
        file.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        val lines = try {
          Files.readAllLines(file, UTF_8)
        } catch (_: NoSuchFileException) {
          emptyList()
        }
        lines.map { it.trim() }.filter { it.isNotEmpty() }.forEach { priorStart.add(it) }
      } catch (failure: IOException) {
        loadFailure = failure.message ?: failure.toString()
      }
    }
  }

  sealed interface ReserveResult {
    data class Reserved(val digest: String) : ReserveResult
    data object ReservedBeforeRestart : ReserveResult
    data class Unavailable(val detail: String) : ReserveResult
  }

  fun reserve(bindingId: String, key: String): ReserveResult = synchronized(lock) {
    loadFailure?.let { return ReserveResult.Unavailable("Durable reservation store could not be loaded: $it") }
    val digest = digestOf(bindingId, key)
    if (digest in priorStart) return ReserveResult.ReservedBeforeRestart
    if (digest in currentStart) return ReserveResult.Reserved(digest)
    if (priorStart.size + currentStart.size >= quota) {
      return ReserveResult.Unavailable(
        "Durable Gemini reservation store reached its limit of $quota entries. " +
          "Inspect Activity, stop the Runtime, and archive or clear the reservation store (or unlink Gemini) before resuming.",
      )
    }
    if (file != null) {
      try {
        val line = ByteBuffer.wrap((digest + "\n").toByteArray(UTF_8))
        FileChannel.open(file, CREATE, WRITE, APPEND).use { channel ->
          while (line.hasRemaining()) channel.write(line)
          channel.force(false)
        }
      } catch (failure: IOException) {
        return ReserveResult.Unavailable("Could not durably reserve Gemini request_id: ${failure.message ?: failure}")
      }
    }
    currentStart.add(digest)
    ReserveResult.Reserved(digest)
  }

  /** Releases a reservation from this Runtime start after a confirmed `Outcome.Failed` with no effects. */
  fun release(digest: String) = synchronized(lock) {
    if (!currentStart.remove(digest)) return
    if (file != null) {
      try {
        val all = buildString {
          priorStart.forEach { appendLine(it) }
          currentStart.forEach { appendLine(it) }
        }
        writeDurably(file, all)
      } catch (_: IOException) {
        // Keeping the digest on disk after a failed release fails safe (refuses post-restart) rather than re-running.
      }
    }
  }

  companion object {
    const val DEFAULT_QUOTA: Int = 4096

    internal fun digestOf(bindingId: String, key: String): String {
      val digest = MessageDigest.getInstance("SHA-256")
      digest.update("proxenos-gemini-reservation\u0000".toByteArray(UTF_8))
      digest.update(bindingId.toByteArray(UTF_8))
      digest.update(byteArrayOf(0))
      digest.update(key.toByteArray(UTF_8))
      return HexFormat.of().formatHex(digest.digest())
    }
  }
}

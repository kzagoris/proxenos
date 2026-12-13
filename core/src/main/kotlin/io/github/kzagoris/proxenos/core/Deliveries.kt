package io.github.kzagoris.proxenos.core

import io.github.kzagoris.proxenos.coreapi.*
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.text.Charsets.UTF_8
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred

/**
 * What tells one arrival of a mutation from a repeat of it (ADR 0004): the
 * caller-supplied key, the Operation it arrived with, and the reply that was sent.
 *
 * **Partitioned key spaces (ADR 0004 amendment):**
 * - [Namespace.Default] serves ChatGPT and Frontend with unchanged in-memory retention.
 * - [Namespace.Gemini] gives each Gemini owner binding its own independent record and key caps so
 *   Gemini traffic can never evict ChatGPT records, and serializes claims with [GeminiReservations]
 *   so every new Gemini mutation durably reserves a keyed digest before taking effect.
 */
internal class Deliveries(
  /** 10 minutes past the **reply**, not past the outcome. Configuration so a test need not wait them out. */
  private val retention: Duration = RETENTION,
  private val recordCap: Int = RECORD_CAP,
  private val keyCap: Int = KEY_CAP,
  private val reservations: GeminiReservations = GeminiReservations(file = null),
) {
  private val lock = Any()
  private val partitions = HashMap<Namespace, Partition>()

  /** Partition boundary for the Delivery key space. */
  sealed interface Namespace {
    /** ChatGPT and Frontend shared namespace (legacy ADR 0004 behavior). */
    data object Default : Namespace

    /** Per-owner-binding Gemini namespace, isolated from ChatGPT and from prior bindings. */
    data class Gemini(val bindingId: String) : Namespace
  }

  private class Partition {
    /** Insertion order is age, which is what "evicted oldest-first" means. */
    val records = LinkedHashMap<String, Record>()

    /** Keys whose record has gone. Outlives it so that reuse is refused rather than re-run. */
    val expired = LinkedHashSet<String>()
  }

  /** One key's first Delivery: what it asked for, where it is recorded, and what it was answered. */
  class Record(
    val key: String,
    val op: Operation<*>,
    val namespace: Namespace = Namespace.Default,
    val reservationDigest: String? = null,
  ) {
    /** Completed as soon as the entry is opened, which is microseconds after the claim. */
    val entry: CompletableDeferred<ActivityEntryId> = CompletableDeferred()
    val reply: CompletableDeferred<Outcome<*>> = CompletableDeferred()

    /** When the reply was given. Null while the first Delivery is in flight, which never expires. */
    @Volatile
    var repliedAt: TimeMark? = null
  }

  /** What a key's arrival turns out to be. */
  sealed interface Claim {
    /** The first Delivery of this key: it does the work, and answers [Record.reply] when it has. */
    data class First(val record: Record) : Claim

    /** The key arrived before with these same arguments: answer the first's reply. */
    data class Repeat(val record: Record) : Claim

    /** The key arrived before with different arguments. */
    data class Conflict(val key: String) : Claim

    /** The key's record has expired, and reusing it is refused. */
    data class Expired(val key: String) : Claim

    /** A Gemini mutation key was durably reserved before a Runtime restart (ADR 0004). */
    data class ReservedBeforeRestart(val key: String) : Claim

    /** Durable Gemini reservation storage failed or reached capacity; fail closed. */
    data class StorageUnavailable(val detail: String) : Claim
  }

  /** Legacy overload for tests and default namespace callers. */
  fun claim(key: String, op: Operation<*>): Claim = claim(Namespace.Default, key, op)

  /** Atomic, so two Deliveries of one key cannot both be the first. */
  fun claim(namespace: Namespace, key: String, op: Operation<*>): Claim = synchronized(lock) {
    val partition = partitions.getOrPut(namespace) { Partition() }
    expire(partition)
    val sanitized = sanitizeForRecord(op)
    val existing = partition.records[key]
    when {
      existing != null -> if (existing.op == sanitized) Claim.Repeat(existing) else Claim.Conflict(key)
      key in partition.expired -> Claim.Expired(key)
      else -> {
        var digest: String? = null
        if (namespace is Namespace.Gemini) {
          when (val reserved = reservations.reserve(namespace.bindingId, key)) {
            is GeminiReservations.ReserveResult.Reserved -> digest = reserved.digest
            GeminiReservations.ReserveResult.ReservedBeforeRestart -> return Claim.ReservedBeforeRestart(key)
            is GeminiReservations.ReserveResult.Unavailable -> return Claim.StorageUnavailable(reserved.detail)
          }
        }
        Claim.First(Record(key, sanitized, namespace, digest).also { partition.records[key] = it })
      }
    }
  }

  /**
   * The first Delivery's reply. A `failed` releases the key (and any durable Gemini reservation) —
   * nothing changed, so there is nothing to protect — and every other reply is kept for [retention] from now.
   */
  fun replied(record: Record, reply: Outcome<*>) {
    synchronized(lock) {
      val partition = partitions[record.namespace]
      if (reply is Outcome.Failed) {
        if (partition != null && partition.records[record.key] === record) {
          partition.records.remove(record.key)
        }
        record.reservationDigest?.let { reservations.release(it) }
      } else {
        record.repliedAt = TimeSource.Monotonic.markNow()
        if (partition != null) evictOverCap(partition)
      }
    }
    // Outside the lock: whoever is waiting on it resumes, and need not wait for this.
    record.reply.complete(reply)
  }

  private fun expire(partition: Partition) {
    val gone = partition.records.values.filter { it.repliedAt?.let { at -> at.elapsedNow() >= retention } == true }
    gone.forEach { forget(partition, it) }
  }

  /** Oldest-first, and only records that have a reply: one in flight is protecting a mutation. */
  private fun evictOverCap(partition: Partition) {
    val excess = partition.records.size - recordCap
    if (excess <= 0) return
    partition.records.values.filter { it.repliedAt != null }.take(excess).forEach { forget(partition, it) }
  }

  private fun forget(partition: Partition, record: Record) {
    partition.records.remove(record.key)
    partition.expired.remove(record.key)
    partition.expired.add(record.key)
    while (partition.expired.size > keyCap) partition.expired.remove(partition.expired.first())
  }

  /**
   * Retain only digest and comparison metadata for inline attachment bytes so raw binary payloads
   * are never held in Delivery records.
   */
  private fun sanitizeForRecord(op: Operation<*>): Operation<*> {
    if (op !is Operation.ImportAttachment || op.file.inlineBase64 == null) return op
    val raw = op.file.inlineBase64!!
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(UTF_8)))
    return op.copy(file = op.file.copy(inlineBase64 = "sha256:$digest:${raw.length}"))
  }

  companion object {
    val RETENTION: Duration = 10.minutes
    const val RECORD_CAP: Int = 1024
    const val KEY_CAP: Int = 4096
  }
}

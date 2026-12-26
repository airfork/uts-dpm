package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ReportData
import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.security.VerifiedSession
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal const val MAX_REPORT_WEIGHT = 32L * 1024 * 1024

/** Owner-scoped, insertion-ordered snapshots. No database or file fallback on a miss. */
internal class ReportCache(private val clock: Clock) {
  private class Entry(val owner: VerifiedSession, val data: ReportData) {
    val expiresAt: Instant = Instant.parse(data.preview.expiresAt)
    var releasing = false
  }

  private val entries = linkedMapOf<UUID, Entry>()

  @Synchronized
  fun put(owner: VerifiedSession, data: ReportData) {
    if (data.weight !in 0..MAX_REPORT_WEIGHT) throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY)
    val entry = Entry(owner, data)
    if (entry.expiresAt <= clock.instant()) stale()
    prune()
    var weight = entries.values.sumOf { it.data.weight }
    while (entries.size >= 128 || weight + data.weight > 2 * MAX_REPORT_WEIGHT) {
      val oldest = entries.values.firstOrNull { !it.releasing }
          ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
      weight -= oldest.data.weight
      entries.remove(oldest.data.preview.snapshotId)
    }
    entries[data.preview.snapshotId] = entry
  }

  @Synchronized
  fun prune() {
    val now = clock.instant()
    entries.values.removeIf { !it.releasing && it.expiresAt <= now }
  }

  @Synchronized
  fun get(owner: VerifiedSession, id: UUID, filter: ReportFilter): ReportData {
    val entry = entries[id] ?: stale()
    if (entry.owner != owner || entry.data.preview.filter != filter || entry.expiresAt <= clock.instant()) stale()
    return entry.data
  }

  // Eviction during generation makes the result stale. Only pin at the final
  // handoff, without holding the cache monitor during network I/O.
  fun release(owner: VerifiedSession, data: ReportData, write: () -> Unit) {
    val entry = synchronized(this) {
      val id = data.preview.snapshotId
      if (get(owner, id, data.preview.filter) !== data) stale()
      entries.getValue(id).also {
        if (it.releasing) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
        it.releasing = true
      }
    }
    try {
      write()
    } finally {
      synchronized(this) { entry.releasing = false }
    }
  }

  private fun stale(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT)
}

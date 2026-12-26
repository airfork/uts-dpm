package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ReportData
import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.dtos.ReportPreview
import com.tunjicus.utsdpm.dtos.ReportRow
import com.tunjicus.utsdpm.security.VerifiedSession
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.web.server.ResponseStatusException

class ReportCacheTest {
  private val now = Instant.parse("2026-12-25T23:59:59Z")
  private val clock = mock<Clock> { on { instant() }.thenReturn(now) }
  private val cache = ReportCache(clock)
  private val owner = VerifiedSession(3, 5)
  private val filter = ReportFilter("USERS")
  private val maximum = 32L * 1024 * 1024

  private fun data(weight: Long = maximum) = ReportData(
      ReportPreview(UUID.randomUUID(), filter, scope = "ALL", asOf = now.toString(),
          expiresAt = now.plusSeconds(300).toString(), count = 1, filename = "users.xlsx",
          columns = emptyList(), sample = emptyList()),
      listOf(ReportRow(1, "Ada", "Green", 12)), "ADMIN", mapOf(1 to 0L), 0L, weight,
  )

  private fun rejected(status: Int, block: () -> Unit) {
    assertThat(assertThrows<ResponseStatusException> { block() }.statusCode.value()).isEqualTo(status)
  }

  @Test
  fun `only the same owner credential revision and exact filter can use a snapshot`() {
    val report = data()
    cache.put(owner, report)
    val id = report.preview.snapshotId
    rejected(409) { cache.get(owner.copy(accountId = 4), id, filter) }
    rejected(409) { cache.get(owner.copy(credentialRevision = 6), id, filter) }
    rejected(409) { cache.get(owner, id, ReportFilter("DPMS", "SERVICE", "ALL")) }
    rejected(409) { ReportCache(clock).get(owner, id, filter) }
    assertThat(cache.get(owner, id, filter)).isSameAs(report)
  }

  @Test
  fun `access does not extend lifetime and idle pruning removes expired rows`() {
    val report = data()
    val id = report.preview.snapshotId
    cache.put(owner, report)
    whenever(clock.instant()).thenReturn(now.plusSeconds(300).minusNanos(1))
    assertThat(cache.get(owner, id, filter)).isSameAs(report)
    whenever(clock.instant()).thenReturn(now.plusSeconds(300))
    rejected(409) { cache.release(owner, report) {} }
    cache.prune()
    whenever(clock.instant()).thenReturn(now)
    rejected(409) { cache.get(owner, id, filter) }
  }

  @Test
  fun `single snapshot limit does not evict existing reports and total weight evicts oldest`() {
    val a = data()
    val b = data()
    cache.put(owner, a)
    cache.put(owner, b)
    rejected(422) { cache.put(owner, data(maximum + 1)) }
    assertThat(cache.get(owner, a.preview.snapshotId, filter)).isSameAs(a)
    cache.put(owner, data(1))
    rejected(409) { cache.release(owner, a) {} }
    assertThat(cache.get(owner, b.preview.snapshotId, filter)).isSameAs(b)
  }

  @Test
  fun `release pins only the current entry until output returns even on disconnect`() {
    val a = data()
    val b = data()
    cache.put(owner, a)
    cache.put(owner, b)
    assertThrows<java.io.IOException> {
      cache.release(owner, a) {
        cache.put(owner, data())
        rejected(409) { cache.get(owner, b.preview.snapshotId, filter) }
        assertThat(cache.get(owner, a.preview.snapshotId, filter)).isSameAs(a)
        throw java.io.IOException("Disconnected")
      }
    }
    cache.put(owner, data())
    rejected(409) { cache.get(owner, a.preview.snapshotId, filter) }
  }
}

package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.dtos.ReportPreview
import com.tunjicus.utsdpm.security.JwtProvider
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.security.VerifiedSession
import java.time.Clock
import java.util.UUID
import java.util.concurrent.Semaphore
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

@Service
class DataGenService(
    private val query: ReportQuery,
    private val workbook: ReportWorkbook,
    private val jwt: JwtProvider,
    private val clock: Clock,
    private val db: JdbcTemplate,
    transactions: PlatformTransactionManager,
) {
  private val cache = ReportCache(clock)
  private val captures = Semaphore(2)
  private val downloads = Semaphore(1)
  private val read = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    isReadOnly = true
  }
  private val release = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  @Scheduled(fixedDelay = 30_000)
  fun prune() = cache.prune()

  fun preview(owner: UserPrincipal, filter: ReportFilter): ReportPreview = captures.withPermit {
    val data = query.capture(owner, UUID.randomUUID(), filter, clock.instant())
    cache.put(owner.session(), data)
    data.preview
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  fun download(
      owner: UserPrincipal, id: UUID, filter: ReportFilter, token: String,
      write: (filename: String, bytes: ByteArray) -> Unit,
  ) = downloads.withPermit {
    val session = owner.session()
    val data = cache.get(session, id, filter)
    if (data.rows.isEmpty()) throw ResponseStatusException(HttpStatus.CONFLICT)
    read.executeWithoutResult { query.authorize(owner, data) }
    verify(token, session)

    // No connection or lock is retained while POI generates the workbook.
    val bytes = workbook.generate(filter.report, data.rows)
    release.executeWithoutResult {
      db.execute("set local lock_timeout = '5s'")
      db.execute("select pg_advisory_xact_lock(11706,1)")
      // Include phantoms (even direct inserts) and conflict with account edits.
      db.execute("lock table users in share mode")
      // Do not take row locks too. An approval may already hold a row lock
      // and need ROW EXCLUSIVE for its subsequent UPDATE.

      // A writer may have committed while we waited. Read a fresh statement
      // snapshot and keep the locks until the servlet has flushed the file.
      query.authorize(owner, data)
      verify(token, session)
      cache.release(session, data) { write(data.preview.filename, bytes) }
    }
  }

  private fun UserPrincipal.session() = VerifiedSession(accountId, credentialRevision)

  private fun verify(token: String, session: VerifiedSession) {
    if (jwt.verifiedSession(token) != session) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
  }

  private inline fun <T> Semaphore.withPermit(action: () -> T): T {
    if (!tryAcquire()) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
    return try {
      action()
    } finally {
      release()
    }
  }
}

package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.security.UserPrincipal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
class AdminJobService(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val impacts: AdminImpactService,
) {
  private data class Receipt(val job: AdminJob, val fingerprint: String)

  private fun lockWriter() = db.execute("select pg_advisory_xact_lock(11706,1)")

  private fun lockAccounts(owner: UserPrincipal, roster: Boolean, deleting: Boolean = false) {
    // Manual and decision actions acquire receipt locks before user locks.
    // Deletion cascades through those receipts, so take the same order here.
    if (deleting) db.execute("lock table manual_receipts, submission_receipts in exclusive mode")
    if (roster) {
      db.queryForList("select id from users order by id for update", Int::class.javaObjectType)
    } else {
      db.queryForList("select id from users where id=? for update", Int::class.javaObjectType, owner.accountId)
    }
    authorize(owner)
  }

  private fun authorize(owner: UserPrincipal) {
    if (db.queryForObject("""
        select exists(select from users u join user_roles ur on ur.user_id=u.id join roles r using (role_id)
          where u.id=? and u.enabled and u.changed and u.credential_revision=? and r.name='ADMIN')
    """, Boolean::class.java, owner.accountId, owner.credentialRevision) != true)
      throw AccessDeniedException("Administration unavailable")
  }

  fun register(owner: UserPrincipal, id: UUID, input: AdminInput): AdminJob {
    lockWriter()
    val actor = owner.accountId
    // Other submission types reserve request keys before taking account locks.
    val reserved = db.update("""
        insert into submission_request_keys (owner_id, request_id) values (?, ?) on conflict do nothing
    """, actor, id)
    if (reserved == 0) {
      val prior = find(actor, id)
      lockAccounts(owner, roster = prior?.job?.status == "REGISTERED")
      if (prior == null || prior.job.input != input) conflict()
      return review(actor, prior)
    }

    lockAccounts(owner, roster = true)
    val scope = "${input.kind}:${input.audience}:${input.targetId}"
    if (db.queryForObject("""
        select exists(select from admin_jobs where owner_id=? and scope=? and acknowledged_at is null)
    """, Boolean::class.java, actor, scope) == true) conflict()
    if (input.kind == "DELETE" && input.targetId == actor) invalidReplacement()
    val preview = impacts.review(input) ?: run {
      if (input.kind == "DELETE" && db.queryForObject(
          "select exists(select from users where id=?)", Boolean::class.java, input.targetId) == true)
        invalidReplacement()
      throw NoSuchElementException()
    }
    val impact = preview.impact
    val noChange = when (input.kind) {
      "RESET" -> impact.changed == 0 && impact.hidden == 0
      "EMAIL" -> impact.total == 0
      else -> false
    }
    val now = Timestamp.from(clock.instant())
    val receipt = db.query("""
        insert into admin_jobs
          (owner_id, request_id, input, scope, fingerprint, status, created_at, resolved_at, reason)
        values (?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?) returning *
    """, ::read, actor, id, mapper.writeValueAsString(input), scope, preview.fingerprint,
        if (noChange) "REJECTED" else "REGISTERED", now, now.takeIf { noChange },
        "NO_CHANGE".takeIf { noChange }).single()
    return receipt.job.copy(impact = impact.takeUnless { noChange })
  }

  @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
  fun list(owner: UserPrincipal): List<AdminJob> {
    authorize(owner)
    return db.query("""
        select j.* from admin_jobs j where j.owner_id=? and (
          j.acknowledged_at is null or j.seq in (
            select seq from admin_jobs where owner_id=? order by seq desc limit 25
          ) or exists (
            select from balance_messages m where m.owner_id=j.owner_id and m.request_id=j.request_id
              and m.status <> 'ACCEPTED'
          )
        ) order by j.seq desc
    """, ::read, owner.accountId, owner.accountId).map { it.job.copy(impact = null) }
  }

  private fun locked(owner: UserPrincipal, id: UUID, review: Boolean = false, execute: Boolean = false): Receipt {
    lockWriter()
    val receipt = find(owner.accountId, id)
    val needsRoster = (review || execute) && receipt?.job?.status == "REGISTERED"
    lockAccounts(owner, needsRoster, deleting = needsRoster && execute && receipt.job.input.kind == "DELETE")
    return receipt ?: throw NoSuchElementException()
  }

  @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
  fun lookup(owner: UserPrincipal, id: UUID): AdminJob {
    authorize(owner)
    val receipt = find(owner.accountId, id) ?: throw NoSuchElementException()
    return detail(owner.accountId, receipt.job)
  }

  fun revalidate(owner: UserPrincipal, id: UUID) = review(owner.accountId, locked(owner, id, review = true))

  fun execute(owner: UserPrincipal, id: UUID, confirmation: String) =
      review(owner.accountId, locked(owner, id, execute = true), confirmation)

  fun cancel(owner: UserPrincipal, id: UUID): AdminJob {
    val job = locked(owner, id).job
    if (job.status != "REGISTERED") return detail(owner.accountId, job)
    return reject(owner.accountId, id, "CANCELED")
  }

  fun acknowledge(owner: UserPrincipal, id: UUID) {
    if (locked(owner, id).job.status == "REGISTERED") conflict()
    db.update("""
        update admin_jobs set acknowledged_at=?
        where owner_id=? and request_id=? and acknowledged_at is null
    """, Timestamp.from(clock.instant()), owner.accountId, id)
  }

  fun retry(owner: UserPrincipal, id: UUID, retry: AdminRetry): AdminJob {
    val job = locked(owner, id).job
    if (job.status != "APPLIED" || job.input.kind != "EMAIL") conflict()
    val updated = db.update("""
        update balance_messages set status='UNATTEMPTED', attempt=attempt+1
        where owner_id=? and request_id=? and reference=? and attempt=? and status='FAILED'
    """, owner.accountId, id, retry.reference, retry.attempt)
    val result = detail(owner.accountId, job)
    if (updated == 0) {
      if (result.messages.orEmpty().none { it.reference == retry.reference }) throw NoSuchElementException()
      conflict()
    }
    return result
  }

  private fun review(actor: Int, receipt: Receipt, confirmation: String? = null): AdminJob {
    val job = receipt.job
    if (job.status != "REGISTERED") return detail(actor, job)
    val id = job.requestId
    val preview = impacts.review(job.input)
    if (preview == null || preview.fingerprint != receipt.fingerprint) return reject(actor, id, "STALE")
    val impact = preview.impact
    if (confirmation == null) return job.copy(impact = impact)
    val expected = when (job.input.kind) {
      "RESET" -> "RESET"
      "EMAIL" -> "SEND"
      "DELETE" -> checkNotNull(impact.target?.email)
      else -> error("Unknown admin operation")
    }
    require(confirmation.isNotBlank() && confirmation == expected)
    val now = clock.instant()
    val timestamp = Timestamp.from(now)
    if (job.input.kind == "EMAIL") {
      // Select only the reviewed, locked accounts. Never persist the address.
      val count = db.update("""
          insert into balance_messages
            (reference, owner_id, request_id, recipient_id, points, address_revision, captured_at)
          select gen_random_uuid(), ?, ?, id, points, address_revision, ?
          from users where enabled and id = any (?::integer[]) order by id
      """, actor, id, timestamp, impact.rows.map { it.id }.toTypedArray())
      check(count == impact.total)
    } else {
      impacts.apply(job.input, preview, actor, id, now)
    }
    val summary = impact.copy(rows = emptyList(), target = null, replacement = null)
    val applied = db.query("""
        update admin_jobs set status='APPLIED', resolved_at=?, impact=?::jsonb
        where owner_id=? and request_id=? and status='REGISTERED' returning *
    """, ::read, timestamp, mapper.writeValueAsString(summary), actor, id).single()
    return detail(actor, applied.job)
  }

  private fun reject(actor: Int, id: UUID, reason: String) = db.query("""
      update admin_jobs set status='REJECTED', resolved_at=?, reason=?
      where owner_id=? and request_id=? and status='REGISTERED' returning *
  """, ::read, Timestamp.from(clock.instant()), reason, actor, id).single().job

  private fun detail(actor: Int, job: AdminJob): AdminJob {
    if (job.status != "APPLIED" || job.input.kind != "EMAIL") return job
    val messages = db.query("""
        select reference, recipient_id, status, attempt from balance_messages
        where owner_id=? and request_id=? order by recipient_id
    """, { row, _ ->
      AdminMessage(row.getObject("reference", UUID::class.java), row.getInt("recipient_id"),
          row.getString("status"), row.getInt("attempt"))
    }, actor, job.requestId)
    return job.copy(messages = messages)
  }

  private fun find(actor: Int, id: UUID) = db.query("""
      select * from admin_jobs where owner_id=? and request_id=?
  """, ::read, actor, id).singleOrNull()

  private fun read(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = Receipt(AdminJob(
      row.getObject("request_id", UUID::class.java), mapper.readValue<AdminInput>(row.getString("input")),
      row.getString("status"), row.getTimestamp("created_at").toInstant().toString(),
      row.getTimestamp("resolved_at")?.toInstant()?.toString(), row.getString("reason"),
      row.getString("impact")?.let { mapper.readValue<AdminImpact>(it) },
      acknowledged = row.getTimestamp("acknowledged_at") != null), row.getString("fingerprint"))

  private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT)
  private fun invalidReplacement(): Nothing = throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY)
}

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
class BalanceService(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
  private val operations = BalanceOperations(db)

  private fun lockWriter() = db.execute("select pg_advisory_xact_lock(11706,1)")

  private fun lockAccounts(owner: UserPrincipal, target: Int?) {
    val ids = db.queryForList("select id from users where id in (?, ?) order by id for update",
        Int::class.javaObjectType, owner.accountId, target ?: owner.accountId)
    // Take a fresh statement snapshot after waiting for the locks.
    if (db.queryForObject("""
        select exists(select from users u join user_roles ur on ur.user_id=u.id join roles r using (role_id)
          where u.id=? and u.enabled and u.changed and u.credential_revision=? and r.name='ADMIN')
    """, Boolean::class.java, owner.accountId, owner.credentialRevision) != true)
      throw AccessDeniedException("Balance unavailable")
    if (target != null && target !in ids) throw NoSuchElementException()
  }

  fun register(owner: UserPrincipal, id: UUID, input: BalanceInput): BalanceReceipt {
    lockWriter()
    val actor = owner.accountId
    val reserved = db.update("""
        insert into submission_request_keys (owner_id, request_id) values (?, ?) on conflict do nothing
    """, actor, id)
    if (reserved == 0) {
      val prior = find(actor, id)
      lockAccounts(owner, prior?.input?.recipientId)
      if (prior == null || prior.input != input) conflict()
      return prior
    }
    lockAccounts(owner, input.recipientId)
    if (outstanding(actor, input.recipientId).isNotEmpty()) conflict()
    val review = operations.review(input)
    val now = Timestamp.from(clock.instant())
    val status = if (review.rejection == null) SubmissionStatus.REGISTERED else SubmissionStatus.REJECTED
    return db.query("""
        insert into balance_receipts
          (owner_id, request_id, recipient_id, input, preview, pending_snapshot, registered_at,
           status, resolved_at, rejection)
        values (?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?) returning *
    """, ::read, actor, id, input.recipientId, mapper.writeValueAsString(input),
        review.preview?.let { mapper.writeValueAsString(it) }, mapper.writeValueAsString(review.pending),
        now, status.name, now.takeIf { review.rejection != null }, review.rejection).single()
  }

  fun state(owner: UserPrincipal, recipientId: Int): BalanceState {
    lockWriter()
    lockAccounts(owner, recipientId)
    val changes = db.query("""
        select request_id, actor_id, kind, occurred_at, balance_before, adjustment, balance_after,
               closed, reason, event_id, null::int as hidden, effect_id
        from balance_effects where recipient_id=?
        union all
        select request_id, actor_id, 'RESET', occurred_at, balance_before, -balance_before::int, 0,
               0, null, null, hidden, effect_id
        from reset_effects where recipient_id=?
        order by occurred_at desc, effect_id desc
    """, { row, _ ->
      BalanceChange(row.getObject("request_id", UUID::class.java), row.getInt("actor_id"),
          row.getString("kind"), row.getTimestamp("occurred_at").toInstant().toString(),
          row.getInt("balance_before"), row.getInt("adjustment"), row.getInt("balance_after"),
          row.getInt("closed"), row.getString("reason"), row.getObject("event_id", Int::class.javaObjectType),
          row.getObject("hidden", Int::class.javaObjectType))
    }, recipientId, recipientId)
    return BalanceState(outstanding(owner.accountId, recipientId), changes)
  }

  fun lookup(owner: UserPrincipal, id: UUID): BalanceReceipt {
    lockWriter()
    val receipt = find(owner.accountId, id)
    lockAccounts(owner, receipt?.input?.recipientId)
    return receipt ?: throw NoSuchElementException()
  }

  fun acknowledge(owner: UserPrincipal, id: UUID) {
    val receipt = lookup(owner, id)
    if (receipt.status == SubmissionStatus.REGISTERED) conflict()
    db.update("""
        update balance_receipts set acknowledged_at=?
        where owner_id=? and request_id=? and acknowledged_at is null
    """, Timestamp.from(clock.instant()), owner.accountId, id)
  }

  fun execute(owner: UserPrincipal, id: UUID) = resolve(owner, id, cancel = false)
  fun cancel(owner: UserPrincipal, id: UUID) = resolve(owner, id, cancel = true)

  private fun resolve(owner: UserPrincipal, id: UUID, cancel: Boolean): BalanceReceipt {
    val receipt = lookup(owner, id)
    if (receipt.status != SubmissionStatus.REGISTERED) return receipt
    val actor = owner.accountId
    val review = if (cancel) null else operations.review(receipt.input)
    val rejection = when {
      review == null -> "CANCELED"
      review.rejection != null -> review.rejection
      review.preview != receipt.preview -> "STALE_REVIEW"
      !samePending(actor, id, review.pending) -> "STALE_REVIEW"
      else -> null
    }
    val now = Timestamp.from(clock.instant())
    if (rejection == null) operations.apply(actor, receipt, checkNotNull(review), now)
    val status = if (rejection == null) SubmissionStatus.APPLIED else SubmissionStatus.REJECTED
    return db.query("""
        update balance_receipts set status=?, resolved_at=?, rejection=?
        where owner_id=? and request_id=? and status='REGISTERED' returning *
    """, ::read, status.name, now, rejection, actor, id).single()
  }

  private fun samePending(actor: Int, id: UUID, pending: List<PendingRevision>) =
      db.queryForObject("""
          select pending_snapshot=?::jsonb from balance_receipts where owner_id=? and request_id=?
      """, Boolean::class.java, mapper.writeValueAsString(pending), actor, id) == true

  private fun outstanding(actor: Int, recipientId: Int) = db.query("""
      select * from balance_receipts where owner_id=? and recipient_id=? and acknowledged_at is null
  """, ::read, actor, recipientId)

  private fun find(actor: Int, id: UUID) = db.query("""
      select * from balance_receipts where owner_id=? and request_id=?
  """, ::read, actor, id).singleOrNull()

  private fun read(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = BalanceReceipt(
      row.getObject("request_id", UUID::class.java), SubmissionStatus.valueOf(row.getString("status")),
      mapper.readValue<BalanceInput>(row.getString("input")),
      row.getString("preview")?.let { mapper.readValue<BalancePreview>(it) }, row.getString("rejection"),
      row.getTimestamp("resolved_at")?.toInstant()?.toString())

  private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT)
}

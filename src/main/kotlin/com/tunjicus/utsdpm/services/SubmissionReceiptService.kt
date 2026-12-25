package com.tunjicus.utsdpm.services

import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

enum class Decision { APPROVE, REVERSE }
enum class SubmissionStatus { REGISTERED, REJECTED, APPLIED }

// Typed payload equality is exact. The outstanding-event key intentionally
// excludes reviewed revisions and the decision so edits cannot unlock a retry.
data class SubmissionAction(
    val eventId: Int,
    val recipientId: Int,
    val eventRevision: Long,
    val accountRevision: Long,
    val decision: Decision,
)

data class SubmissionReceipt(
    val ownerId: Int,
    val requestId: UUID,
    val action: SubmissionAction,
    val status: SubmissionStatus,
    val resolvedAt: Instant?,
    val reason: String?,
    val balanceAfter: Int?,
) {
  val accountId get() = ownerId
  val eventId get() = action.eventId
}

@Service
class SubmissionReceiptService(
    private val db: JdbcTemplate,
    transactions: PlatformTransactionManager,
    private val clock: Clock,
) {
  private val tx = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
  }

  // This commit is independent even if a caller later loses its transaction.
  // A competing ID receives the original request's reference and frozen input.
  fun register(ownerId: Int, requestId: UUID, action: SubmissionAction): SubmissionReceipt =
      requireNotNull(tx.execute registration@{ transaction ->
        val reserved = db.update("""
            insert into submission_request_keys (owner_id, request_id) values (?, ?)
            on conflict do nothing
        """, ownerId, requestId)
        if (reserved == 0) {
          // Cleanup can erase private data but must never free an ID for reuse.
          val original = requireNotNull(locked(ownerId, requestId)) { "Request no longer available" }
          authorize(original)
          require(original.action == action) { "Request content changed" }
          return@registration original
        }

        db.update("""
            insert into submission_receipts
                (owner_id, request_id, event_id, recipient_id, event_revision, account_revision, decision, registered_at)
            values (?, ?, ?, ?, ?, ?, ?, ?)
            on conflict do nothing
        """, ownerId, requestId, action.eventId, action.recipientId, action.eventRevision,
            action.accountRevision, action.decision.name, Timestamp.from(clock.instant()))
        val receipt = locked(ownerId, requestId) ?: db.query("""
            select * from submission_receipts where owner_id=? and event_id=? and status='REGISTERED'
            for update
        """, ::readReceipt, ownerId, action.eventId).singleOrNull()
            // A concurrent resolution can retire the unique key between statements.
            // Never proceed with an unregistered ID.
            ?: throw IllegalStateException("Registration unavailable. Check the original request.")
        authorize(receipt)
        // Only the winning event registration consumes a request ID.
        if (receipt.requestId != requestId) transaction.setRollbackOnly()
        receipt
      })

  fun lookup(ownerId: Int, requestId: UUID): SubmissionReceipt? =
      tx.execute { locked(ownerId, requestId)?.also { authorize(it) } }

  // Registration and completion can both lose their replies. Return either
  // state until the owner has actually seen and acknowledged a final result.
  fun outstanding(ownerId: Int): List<SubmissionReceipt> {
    // Resolve each reference in its own transaction, so holding one request's
    // account locks never precedes locking the next request.
    val ids = db.queryForList("""
        select request_id from submission_receipts where owner_id=? and acknowledged_at is null
        order by registered_at, request_id
    """, UUID::class.java, ownerId)
    return ids.filterNotNull().mapNotNull { requestId ->
      try {
        tx.execute { _ ->
          db.query("""
              select * from submission_receipts
              where owner_id=? and request_id=? and acknowledged_at is null for update
          """, ::readReceipt, ownerId, requestId).singleOrNull()?.also { receipt -> authorize(receipt) }
        }
      } catch (_: AccessDeniedException) {
        null
      }
    }
  }

  fun acknowledge(ownerId: Int, requestId: UUID): Boolean =
      tx.execute {
        val receipt = locked(ownerId, requestId) ?: return@execute false
        authorize(receipt)
        if (receipt.status == SubmissionStatus.REGISTERED) return@execute false
        db.update("""
            update submission_receipts set acknowledged_at=?
            where owner_id=? and request_id=? and acknowledged_at is null
        """, Timestamp.from(clock.instant()), ownerId, requestId)
        true
      } == true

  fun execute(ownerId: Int, requestId: UUID, action: SubmissionAction): SubmissionReceipt =
      requireNotNull(tx.execute resolve@{
        val receipt = locked(ownerId, requestId) ?: throw NoSuchElementException("Register first")
        val recipient = authorize(receipt)
        require(receipt.action == action) { "Request content changed" }
        if (receipt.status != SubmissionStatus.REGISTERED) return@resolve receipt
        decide(receipt, recipient)
        checkNotNull(locked(ownerId, requestId))
      })

  private fun locked(ownerId: Int, requestId: UUID) = db.query("""
      select * from submission_receipts where owner_id=? and request_id=? for update
  """, ::readReceipt, ownerId, requestId).singleOrNull()

  private fun readReceipt(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) =
      SubmissionReceipt(
          row.getInt("owner_id"), row.getObject("request_id", UUID::class.java),
          SubmissionAction(row.getInt("event_id"), row.getInt("recipient_id"),
              row.getLong("event_revision"), row.getLong("account_revision"),
              Decision.valueOf(row.getString("decision"))),
          SubmissionStatus.valueOf(row.getString("status")),
          row.getTimestamp("resolved_at")?.toInstant(), row.getString("reason"),
          row.getObject("balance_after", Int::class.javaObjectType))

  private data class Account(
      val id: Int, val managerId: Int, val enabled: Boolean, val changed: Boolean,
      val revision: Long, val addressRevision: Long, val points: Int,
  )

  // Lock order: request, distinct accounts by ID (including self-review),
  // membership and role, then event. Catalog locks belong after the event.
  private fun authorize(receipt: SubmissionReceipt): Account {
    val accounts = db.query("""
        select id, managerid, enabled, changed, revision, address_revision, points
        from users where id in (?, ?) order by id for no key update
    """, { row, _ ->
      Account(row.getInt("id"), row.getInt("managerid"), row.getBoolean("enabled"),
          row.getBoolean("changed"), row.getLong("revision"), row.getLong("address_revision"),
          row.getInt("points"))
    }, receipt.ownerId, receipt.action.recipientId).associateBy { it.id }
    val actor = accounts[receipt.ownerId]
    val target = accounts[receipt.action.recipientId]
    val role = db.queryForList("""
        select r.name from user_roles ur join roles r using (role_id)
        where ur.user_id=? for update of ur for share of r
    """, String::class.java, receipt.ownerId).singleOrNull()
    val assigned = role == "MANAGER" && target?.managerId == receipt.ownerId &&
        receipt.action.decision == Decision.APPROVE
    if (actor == null || !actor.enabled || !actor.changed || target == null ||
        (role != "ADMIN" && !assigned)) throw AccessDeniedException("Review unavailable")
    // Authorize the relationship, including on replay. Revision and eligibility
    // checks are intentionally reserved for first execution.
    val ownedEvent = db.queryForList("""
        select user_dpm_id from user_dpms where user_dpm_id=? and user_id=? for update
    """, Int::class.javaObjectType, receipt.eventId, target.id)
    if (ownedEvent.isEmpty()) throw AccessDeniedException("Review unavailable")
    return target
  }

  private fun decide(receipt: SubmissionReceipt, recipient: Account) {
    val action = receipt.action
    val reverse = action.decision == Decision.REVERSE
    val points = db.queryForList("""
        select points::integer from user_dpms
        where user_dpm_id=? and user_id=? and revision=? and approved=? and not ignored
          and (disposition is null or disposition=?) for update
    """, Int::class.javaObjectType, action.eventId, recipient.id, action.eventRevision, reverse,
        if (reverse) "APPROVED" else "PENDING").singleOrNull()
    val now = Timestamp.from(clock.instant())
    if (points == null || action.accountRevision != recipient.revision) {
      reject(receipt, now, "STALE_REVIEW")
      return
    }
    val delta = if (reverse) -points else points
    val after = recipient.points + delta
    if (after !in Short.MIN_VALUE..Short.MAX_VALUE) {
      reject(receipt, now, "BALANCE_OUT_OF_RANGE")
      return
    }
    db.update("update users set points=? where id=?", after, recipient.id)
    db.update("update user_dpms set approved=true, ignored=?, disposition=? where user_dpm_id=?",
        reverse, if (reverse) "REVERSED" else "APPROVED", action.eventId)
    db.update("""
        insert into decision_effects
          (actor_id, request_id, recipient_id, event_id, decision, decided_at,
           recorded_points, balance_before, adjustment, balance_after)
        values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    """, receipt.ownerId, receipt.requestId, recipient.id, action.eventId, action.decision.name,
        now, points, recipient.points, delta, after)
    db.update("""
        insert into mail_outbox (reference, event_id, recipient_id, decision, address_revision)
        values (?, ?, ?, ?, ?)
    """, UUID.randomUUID(), action.eventId, recipient.id, action.decision.name, recipient.addressRevision)
    db.update("""
        update submission_receipts set status='APPLIED', balance_after=?, resolved_at=?
        where owner_id=? and request_id=?
    """, after, now, receipt.ownerId, receipt.requestId)
  }

  private fun reject(receipt: SubmissionReceipt, now: Timestamp, reason: String) {
    db.update("""
        update submission_receipts set status='REJECTED', reason=?, resolved_at=?
        where owner_id=? and request_id=?
    """, reason, now, receipt.ownerId, receipt.requestId)
  }
}

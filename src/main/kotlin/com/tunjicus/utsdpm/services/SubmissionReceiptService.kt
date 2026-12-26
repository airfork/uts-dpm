package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.annotation.JsonInclude
import java.security.MessageDigest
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

enum class Decision { APPROVE, DENY, REVERSE }
enum class SubmissionStatus { REGISTERED, REJECTED, APPLIED }

// Typed payload equality is exact. The outstanding-event key intentionally
// excludes reviewed revisions and the decision so edits cannot unlock a retry.
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SubmissionAction(
    val eventId: Int,
    val recipientId: Int,
    val eventRevision: Long,
    val accountRevision: Long,
    val decision: Decision,
    val agedOut: Boolean? = false,
    val proposedPoints: Int? = null,
)

data class DecisionSnapshot(
    val driver: String,
    val distinguishingLabel: String?,
    val typeName: String,
    val date: String,
    val block: String,
    val points: Int?,
    val suggestion: Int?,
    val balance: Int?,
)

data class SubmissionReceipt(
    val ownerId: Int,
    val requestId: UUID,
    val action: SubmissionAction,
    val status: SubmissionStatus,
    val resolvedAt: Instant?,
    val reason: String?,
    val balanceAfter: Int?,
    val outcome: String?,
    val finalPoints: Int?,
    val snapshot: DecisionSnapshot?,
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
      requireNotNull(tx.execute registration@{
        require(action.agedOut != null)
        require(action.proposedPoints == null ||
            (action.decision == Decision.APPROVE && action.proposedPoints in -50..50))
        val reserved = db.update("""
            insert into submission_request_keys (owner_id, request_id) values (?, ?)
            on conflict do nothing
        """, ownerId, requestId)
        if (reserved == 0) {
          // Cleanup can erase private data but must never free an ID for reuse.
          val target = originalId(ownerId, requestId, action)
          val original = requireNotNull(locked(ownerId, target)) { "Request no longer available" }
          authorize(original)
          if (target == requestId) require(original.action == action) { "Request content changed" }
          return@registration original
        }

        // A no-op update locks and returns the pending winner atomically.
        // A separate select after a conflict could miss a concurrent resolution.
        val receipt = db.query("""
            insert into submission_receipts
                (owner_id, request_id, event_id, recipient_id, event_revision, account_revision, decision,
                 registered_at, aged_out, proposed_points)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (owner_id, event_id) where status='REGISTERED'
            do update set event_id=excluded.event_id
            returning *
        """, ::readReceipt, ownerId, requestId, action.eventId, action.recipientId, action.eventRevision,
            action.accountRevision, action.decision.name, Timestamp.from(clock.instant()),
            action.agedOut, action.proposedPoints).single()
        authorize(receipt)
        if (receipt.requestId != requestId) {
          require(receipt.action.recipientId == action.recipientId)
          db.update("""
              insert into decision_redirects (owner_id, request_id, original_id, action_digest)
              values (?, ?, ?, ?)
          """, ownerId, requestId, receipt.requestId, digest(requestId, action))
          return@registration receipt
        }
        // Freeze recovery details only after locking both the account and
        // the event. Later edits and competing registrations cannot alter them.
        db.query("""
            update submission_receipts r
            set driver=trim(trim(u.firstname) || ' ' || trim(u.lastname)),
                distinguishing_label=case when exists (
                    select from users other where other.id<>u.id and
                    lower(trim(trim(other.firstname) || ' ' || trim(other.lastname))) =
                    lower(trim(trim(u.firstname) || ' ' || trim(u.lastname)))
                ) then 'Account #' || u.id end,
                type_name=d.type_name, service_date=d.date, block=d.block,
                recorded_points=d.points, original_suggestion=d.original_suggestion, balance_before=u.points
            from users u join user_dpms d on u.id=d.user_id
            where r.owner_id=? and r.request_id=? and r.event_id=d.user_dpm_id and r.recipient_id=u.id
            returning r.*
        """, ::readReceipt, ownerId, requestId).single()
      })

  fun lookup(ownerId: Int, requestId: UUID): SubmissionReceipt? =
      tx.execute { locked(ownerId, originalId(ownerId, requestId))?.also { authorize(it) } }

  // Follow redirects only for lookup and registration. Execution and
  // acknowledgement must lock the caller's exact ID, never a competing one.
  private fun originalId(ownerId: Int, requestId: UUID, retry: SubmissionAction? = null): UUID =
      db.query("""
          select original_id, action_digest from decision_redirects where owner_id=? and request_id=?
      """, { row, _ ->
        if (retry != null) {
          require(row.getBytes("action_digest").contentEquals(digest(requestId, retry))) {
            "Request content changed"
          }
        }
        row.getObject("original_id", UUID::class.java)
      }, ownerId, requestId).singleOrNull() ?: requestId

  // Fixed field order, with no free text and an explicit absent proposal.
  private fun digest(requestId: UUID, action: SubmissionAction): ByteArray {
    val fields = listOf(requestId, action.eventId, action.recipientId, action.eventRevision,
        action.accountRevision, action.decision.name, action.agedOut, action.proposedPoints)
    return MessageDigest.getInstance("SHA-256").digest(fields.joinToString("|").toByteArray())
  }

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

  fun acknowledge(ownerId: Int, requestId: UUID, allowReversal: Boolean = true): Boolean =
      tx.execute {
        val receipt = locked(ownerId, requestId) ?: return@execute false
        authorize(receipt)
        if (receipt.status == SubmissionStatus.REGISTERED) return@execute false
        if (!allowReversal && receipt.action.decision == Decision.REVERSE) return@execute false
        db.update("""
            update submission_receipts set acknowledged_at=?
            where owner_id=? and request_id=? and acknowledged_at is null
        """, Timestamp.from(clock.instant()), ownerId, requestId)
        true
      } == true

  // The public route executes by ID only. Reversals remain available to the
  // existing internal API only with an explicit matching reversal action.
  fun execute(ownerId: Int, requestId: UUID, action: SubmissionAction? = null): SubmissionReceipt =
      requireNotNull(tx.execute resolve@{
        val receipt = locked(ownerId, requestId) ?: throw NoSuchElementException("Register first")
        val recipient = authorize(receipt)
        if (action == null && receipt.action.decision == Decision.REVERSE)
          throw AccessDeniedException("Review unavailable")
        require(action == null || receipt.action == action) { "Request content changed" }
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
              Decision.valueOf(row.getString("decision")),
              row.getObject("aged_out", Boolean::class.javaObjectType),
              row.getObject("proposed_points", Int::class.javaObjectType)),
          SubmissionStatus.valueOf(row.getString("status")),
          row.getTimestamp("resolved_at")?.toInstant(), row.getString("reason"),
          row.getObject("balance_after", Int::class.javaObjectType), row.getString("outcome"),
          row.getObject("final_points", Int::class.javaObjectType),
          row.getString("driver")?.let { driver ->
            DecisionSnapshot(driver, row.getString("distinguishing_label"), row.getString("type_name"),
                row.getObject("service_date", java.time.LocalDate::class.java).toString(),
                row.getString("block"), row.getObject("recorded_points", Int::class.javaObjectType),
                row.getObject("original_suggestion", Int::class.javaObjectType),
                row.getObject("balance_before", Int::class.javaObjectType))
          })

  private data class Account(
      val id: Int, val managerId: Int, val enabled: Boolean, val changed: Boolean,
      val revision: Long, val addressRevision: Long, val points: Int?,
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
          row.getObject("points", Int::class.javaObjectType))
    }, receipt.ownerId, receipt.action.recipientId).associateBy { it.id }
    val actor = accounts[receipt.ownerId]
    val target = accounts[receipt.action.recipientId]
    val role = db.queryForList("""
        select r.name from user_roles ur join roles r using (role_id)
        where ur.user_id=? for update of ur for share of r
    """, String::class.java, receipt.ownerId).singleOrNull()
    val assigned = role == "MANAGER" && target?.managerId == receipt.ownerId &&
        (receipt.action.decision == Decision.APPROVE || receipt.action.decision == Decision.DENY)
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

  private data class Event(
      val revision: Long, val points: Int?, val createdAt: Instant, val approved: Boolean,
      val ignored: Boolean, val disposition: String?,
  ) {
    val outcome: String? get() = when {
      disposition == "DENIED" || disposition == "REVERSED" -> disposition
      ignored -> "CLOSED"
      approved && (disposition == null || disposition == "APPROVED") -> "APPROVED"
      approved -> "CLOSED"
      disposition == null || disposition == "PENDING" -> null
      else -> "CLOSED"
    }
  }

  private fun decide(receipt: SubmissionReceipt, recipient: Account) {
    val action = receipt.action
    val reverse = action.decision == Decision.REVERSE
    // authorize() already holds these locks. A changed event can still tell
    // the losing reviewer which disposition actually won.
    val event = db.query("""
        select revision, points, created_at, approved, ignored, disposition
        from user_dpms where user_dpm_id=? and user_id=?
    """, { row, _ ->
      Event(row.getLong("revision"), row.getObject("points", Int::class.javaObjectType),
          row.getTimestamp("created_at").toInstant(), row.getBoolean("approved"),
          row.getBoolean("ignored"), row.getString("disposition"))
    }, action.eventId, recipient.id).single()
    val instant = clock.instant()
    val now = Timestamp.from(instant)
    val expectedOutcome = if (reverse) "APPROVED" else null
    if (event.outcome != expectedOutcome || event.revision != action.eventRevision ||
        recipient.revision != action.accountRevision ||
        (!reverse && action.agedOut != event.createdAt.isBefore(HistoryWindow.cutoff(instant)))) {
      reject(receipt, now, "STALE_REVIEW", event)
      return
    }
    if (recipient.points == null || event.points == null) {
      reject(receipt, now, "IMPACT_UNAVAILABLE", event)
      return
    }
    val recorded = action.proposedPoints ?: event.points
    val delta = when (action.decision) {
      Decision.APPROVE -> recorded
      Decision.DENY -> 0
      Decision.REVERSE -> -recorded
    }
    val after = recipient.points + delta
    if (after !in Short.MIN_VALUE..Short.MAX_VALUE) {
      reject(receipt, now, "BALANCE_OUT_OF_RANGE", event)
      return
    }
    val outcome = when (action.decision) {
      Decision.APPROVE -> "APPROVED"
      Decision.DENY -> "DENIED"
      Decision.REVERSE -> "REVERSED"
    }
    db.persistDecision(receipt.ownerId, receipt.requestId, action, recipient.addressRevision,
        now, recorded, recipient.points, delta, after, outcome)
    db.update("""
        update submission_receipts set status='APPLIED', balance_after=?, resolved_at=?, outcome=?, final_points=?
        where owner_id=? and request_id=?
    """, after, now, outcome, recorded, receipt.ownerId, receipt.requestId)
  }

  private fun reject(receipt: SubmissionReceipt, now: Timestamp, reason: String, event: Event) {
    db.update("""
        update submission_receipts set status='REJECTED', reason=?, resolved_at=?, outcome=?, final_points=?
        where owner_id=? and request_id=?
    """, reason, now, event.outcome, event.points.takeIf { event.outcome != null },
        receipt.ownerId, receipt.requestId)
  }
}

// Both review protocols already hold account and event locks. Use the caller's
// transaction so the balance, decision, outbox and private receipt commit together.
internal fun JdbcTemplate.persistDecision(
    actorId: Int, requestId: UUID, action: SubmissionAction, addressRevision: Long,
    now: Timestamp, recorded: Int, before: Int, delta: Int, after: Int, outcome: String,
) {
  val deny = action.decision == Decision.DENY
  val reverse = action.decision == Decision.REVERSE
  if (!deny) update("update users set points=? where id=?", after, action.recipientId)
  update("update user_dpms set points=?, approved=?, ignored=?, disposition=? where user_dpm_id=?",
      recorded, !deny, reverse || deny, outcome, action.eventId)
  update("""
      insert into decision_effects
        (actor_id, request_id, recipient_id, event_id, decision, decided_at,
         recorded_points, balance_before, adjustment, balance_after)
      values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
  """, actorId, requestId, action.recipientId, action.eventId, action.decision.name,
      now, recorded, before, delta, after)
  if (!deny) update("""
      insert into mail_outbox (reference, event_id, recipient_id, decision, address_revision)
      values (?, ?, ?, ?, ?)
  """, UUID.randomUUID(), action.eventId, action.recipientId, action.decision.name, addressRevision)
}

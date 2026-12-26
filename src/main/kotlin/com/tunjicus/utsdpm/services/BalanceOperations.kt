package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.*
import java.sql.Timestamp
import java.time.LocalDate
import org.springframework.jdbc.core.JdbcTemplate

internal data class PendingRevision(val id: Int, val revision: Long)

internal data class BalanceReview(
    val preview: BalancePreview? = null,
    val pending: List<PendingRevision> = emptyList(),
    val rejection: String? = null,
    val addressRevision: Long = 0,
)

// Called only inside BalanceService after locking the actor and recipient.
internal class BalanceOperations(private val db: JdbcTemplate) {
  private data class Account(
      val revision: Long, val addressRevision: Long, val name: String, val points: Int?, val fullTime: Boolean,
  )

  private fun account(id: Int) = db.query("""
      with names as (
        select id, trim(trim(firstname) || ' ' || trim(lastname)) as name from users
      )
      select u.revision, u.address_revision, u.points, u.fulltime, n.name,
             exists(select from names o where o.id<>n.id and lower(o.name)=lower(n.name)) ambiguous
      from users u join names n using(id) where u.id=?
  """, { row, _ ->
    val name = row.getString("name")
    val label = when {
      name.isBlank() -> "Account #$id"
      row.getBoolean("ambiguous") -> "$name (Account #$id)"
      else -> name
    }
    Account(row.getLong("revision"), row.getLong("address_revision"), label,
        row.getObject("points", Int::class.javaObjectType), row.getBoolean("fulltime"))
  }, id).single()

  private val pendingFilter = """
      user_id=? and approved is not true and ignored is not true
      and (disposition is null or disposition='PENDING')
  """

  private fun lockPending(id: Int) = db.query("""
      select user_dpm_id, revision from user_dpms where $pendingFilter order by user_dpm_id for update
  """, { row, _ -> PendingRevision(row.getInt(1), row.getLong(2)) }, id)

  private fun lockEvent(input: BalanceInput) = db.query("""
      select user_dpm_id, date, type_name, block, points, revision, approved, ignored, disposition,
             exists(select from decision_effects e where e.event_id=d.user_dpm_id
                    and e.recipient_id=d.user_id and e.decision='REVERSE') as reversed
      from user_dpms d where user_dpm_id=? and user_id=? for update
  """, { row, _ ->
    val approved = !row.getBoolean("reversed") && row.getBoolean("approved") && !row.getBoolean("ignored") &&
        row.getString("disposition") in listOf(null, "APPROVED")
    val points = row.getObject("points", Int::class.javaObjectType)
    val event = if (!approved || points == null) null else BalanceEvent(
        row.getInt("user_dpm_id"), row.getObject("date", LocalDate::class.java).toString(),
        row.getString("type_name"), row.getString("block"), points)
    row.getLong("revision") to event
  }, input.eventId, input.recipientId).singleOrNull()

  fun review(input: BalanceInput): BalanceReview {
    val account = account(input.recipientId)
    val unavailable = BalanceReview(rejection = "IMPACT_UNAVAILABLE")
    val stale = BalanceReview(rejection = "STALE_REVIEW")
    if (account.revision != input.accountRevision) return stale
    val before = account.points ?: return unavailable
    var pending = emptyList<PendingRevision>()
    var event: BalanceEvent? = null
    val delta = when (input.kind) {
      BalanceKind.ADJUST -> requireNotNull(input.delta)
      BalanceKind.FULL_TIME -> {
        if (account.fullTime) return unavailable
        pending = lockPending(input.recipientId)
        -before
      }
      BalanceKind.PART_TIME -> {
        if (!account.fullTime) return unavailable
        0
      }
      BalanceKind.REVERSE -> {
        val (revision, approved) = lockEvent(input) ?: return unavailable
        if (revision != input.eventRevision) return stale
        event = approved ?: return unavailable
        -approved.points
      }
    }
    val after = before + delta
    if (after !in Short.MIN_VALUE..Short.MAX_VALUE) return BalanceReview(rejection = "BALANCE_OUT_OF_RANGE")
    return BalanceReview(BalancePreview(account.name, before, delta, after, pending.size, event),
        pending, addressRevision = account.addressRevision)
  }

  fun apply(actor: Int, receipt: BalanceReceipt, review: BalanceReview, now: Timestamp) {
    val input = receipt.input
    val target = input.recipientId
    val preview = checkNotNull(review.preview)
    when (input.kind) {
      BalanceKind.ADJUST -> db.update("update users set points=? where id=?", preview.after, target)
      BalanceKind.PART_TIME -> db.update("update users set fulltime=false where id=?", target)
      BalanceKind.FULL_TIME -> {
        db.update("update users set fulltime=true, points=0 where id=?", target)
        check(db.update("""
            update user_dpms set ignored=true, disposition='CLOSED', closed_by=?, closed_at=?
            where $pendingFilter
        """, actor, now, target) == preview.pending)
      }
      BalanceKind.REVERSE -> {
        val approved = checkNotNull(preview.event)
        val action = SubmissionAction(approved.id, target, checkNotNull(input.eventRevision),
            input.accountRevision, Decision.REVERSE)
        db.persistDecision(actor, receipt.requestId, action, review.addressRevision, now,
            approved.points, preview.before, preview.delta, preview.after, "REVERSED")
      }
    }
    db.update("""
        insert into balance_effects
          (actor_id, request_id, recipient_id, kind, occurred_at, balance_before,
           adjustment, balance_after, closed, reason, event_id)
        values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    """, actor, receipt.requestId, target, input.kind.name, now, preview.before, preview.delta,
        preview.after, preview.pending, input.reason, input.eventId)
  }
}

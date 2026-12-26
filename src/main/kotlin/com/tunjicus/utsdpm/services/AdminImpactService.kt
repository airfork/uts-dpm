package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.AdminImpact
import com.tunjicus.utsdpm.dtos.AdminInput
import com.tunjicus.utsdpm.dtos.AdminRow
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

data class AdminScope(val impact: AdminImpact, val fingerprint: String)

// AdminJobService owns the transaction, writer lock, ordered user locks and receipt.
@Service
@Transactional(propagation = Propagation.MANDATORY)
class AdminImpactService(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
  private data class Account(
      val row: AdminRow, val revision: Long, val email: String, val manager: Int,
      val fullTime: Boolean, val enabled: Boolean, val reviewer: Boolean,
  ) {
    fun target() = row.copy(email = email.trim())
  }

  private fun accounts() = db.query("""
      with names as (
        select id, trim(trim(firstname) || ' ' || trim(lastname)) as name from users
      ), labels as (
        select *, count(*) over (partition by lower(name)) > 1 as ambiguous from names
      )
      select u.id, u.username, u.revision, u.managerid, u.fulltime, u.enabled, u.points,
             l.name, l.ambiguous, r.name in ('ADMIN', 'MANAGER') as reviewer
      from users u join labels l using(id)
      left join user_roles ur on ur.user_id=u.id left join roles r using(role_id)
      order by u.id
  """) { row, _ ->
    val id = row.getInt("id")
    val name = row.getString("name")
    val label = when {
      name.isBlank() -> "Account #$id"
      row.getBoolean("ambiguous") -> "$name (Account #$id)"
      else -> name
    }
    Account(AdminRow(id, label, row.getInt("points")), row.getLong("revision"), row.getString("username"),
        row.getInt("managerid"), row.getBoolean("fulltime"), row.getBoolean("enabled"), row.getBoolean("reviewer"))
  }

  fun review(input: AdminInput): AdminScope? {
    val users = accounts()
    return when (input.kind) {
      "RESET" -> reset(input, users.filterNot { it.fullTime })
      "DELETE" -> deletion(input, users)
      "EMAIL" -> email(input, users.filter { it.enabled })
      else -> error("Unknown job")
    }
  }

  private data class Event(
      val id: Int, val revision: Long, val recipient: Int, val pending: Boolean, val created: Instant, val author: Int?,
  )

  private val visible = "d.approved and d.ignored is not true and (d.disposition is null or d.disposition='APPROVED')"
  private val pending = "d.approved is not true and d.ignored is not true and (d.disposition is null or d.disposition='PENDING')"

  private fun events(filter: String, vararg parameters: Any) = db.query("""
      select d.user_dpm_id, d.revision, d.user_id, ($pending) as pending, d.created_at, d.author_id
      from user_dpms d join users u on u.id=d.user_id
      where $filter order by d.user_dpm_id for update of d
  """, { row, _ ->
    Event(row.getInt(1), row.getLong(2), row.getInt(3), row.getBoolean(4), row.getTimestamp(5).toInstant(),
        row.getObject(6, Int::class.javaObjectType))
  }, *parameters)

  // Bind both the exact review and the identities behind the counts. A replacement
  // event or an edit followed by restoration must invalidate the old confirmation.
  private fun scope(input: AdminInput, impact: AdminImpact, users: List<Account>, events: List<Event> = emptyList()): AdminScope {
    val facts = listOf(input, impact, users.map { listOf(it.row.id, it.revision) },
        events.map { listOf(it.id, it.revision, it.recipient) })
    val digest = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(facts))
    return AdminScope(impact, HexFormat.of().formatHex(digest))
  }

  private fun email(input: AdminInput, enabled: List<Account>): AdminScope? {
    val recipients = when (input.audience) {
      "ALL" -> enabled
      "FULL_TIME" -> enabled.filter { it.fullTime }
      "PART_TIME" -> enabled.filterNot { it.fullTime }
      "INDIVIDUAL" -> listOf(enabled.find { it.row.id == input.targetId } ?: return null)
      else -> error("Unknown audience")
    }
    val target = if (input.audience == "INDIVIDUAL") recipients.single().target() else null
    val impact = AdminImpact(rows = recipients.map { it.row }, total = recipients.size, target = target)
    return scope(input, impact, recipients)
  }

  private fun reset(input: AdminInput, users: List<Account>): AdminScope {
    val events = events("not u.fulltime and (($visible) or ($pending))")
    val cutoff = HistoryWindow.cutoff(clock)
    val byRecipient = events.groupBy { it.recipient }
    val rows = users.map { user ->
      val records = byRecipient[user.row.id].orEmpty()
      val awaiting = records.count { it.pending }
      user.row.copy(hidden = records.size - awaiting, pending = awaiting,
          recent = records.count { !it.pending && it.created >= cutoff })
    }
    val zero = rows.count { it.points == 0 }
    val impact = AdminImpact(rows, rows.size, changed = rows.size - zero, zero = zero,
        hidden = rows.sumOf { it.hidden }, recent = rows.sumOf { it.recent }, pending = rows.sumOf { it.pending })
    return scope(input, impact, users, events)
  }

  private fun deletion(input: AdminInput, users: List<Account>): AdminScope? {
    val target = users.find { it.row.id == input.targetId } ?: return null
    if (target.email.isBlank()) return null
    val id = target.row.id
    val reports = users.filter { it.manager == id && it.row.id != id }
    val replacement = if (reports.isEmpty()) {
      if (input.replacementId != null) return null
      null
    } else users.find { it.row.id == input.replacementId && it.row.id != id && it.enabled && it.reviewer } ?: return null

    // Legacy deletion reassigned create_id to the acting admin. Detach those live
    // references too, but only count submissions by their immutable author.
    val events = events("d.user_id=? or d.create_id=? or d.author_id=? or (u.managerid=? and ($pending))",
        id, id, id, id)
    val pendingCounts = events.filter { it.pending }.groupingBy { it.recipient }.eachCount()
    val rows = reports.map { it.row.copy(pending = pendingCounts[it.row.id] ?: 0) }
    val deleted = events.count { it.recipient == id }
    val surviving = events.count { it.recipient != id && it.author == id }
    val impact = AdminImpact(rows, rows.size, pending = rows.sumOf { it.pending }, deleted = deleted,
        surviving = surviving, target = target.target(), replacement = replacement?.row)
    return scope(input, impact, listOfNotNull(target, replacement) + reports, events)
  }

  fun apply(input: AdminInput, scope: AdminScope, actorId: Int, requestId: UUID, now: Instant) {
    when (input.kind) {
      "RESET" -> applyReset(scope.impact, actorId, requestId, Timestamp.from(now))
      "DELETE" -> {
        check(input.targetId == scope.impact.target?.id && input.targetId != actorId)
        delete(scope.impact)
      }
      else -> error("Unknown action")
    }
  }

  private fun applyReset(impact: AdminImpact, actorId: Int, requestId: UUID, now: Timestamp) {
    check(db.update("""
        insert into reset_effects(actor_id, request_id, recipient_id, occurred_at, balance_before, hidden)
        select ?, ?, u.id, ?, u.points, count(d.user_dpm_id)
        from users u left join user_dpms d on d.user_id=u.id and $visible
        where not u.fulltime group by u.id
    """, actorId, requestId, now) == impact.total)
    check(db.update("""
        update user_dpms d set ignored=true, disposition='HIDDEN', reset_by=?, reset_at=?
        from users u where d.user_id=u.id and not u.fulltime and $visible
    """, actorId, now) == impact.hidden)
    check(db.update("update users set points=0 where not fulltime") == impact.total)
  }

  private fun delete(impact: AdminImpact) {
    val id = checkNotNull(impact.target).id
    impact.replacement?.let {
      check(db.update("update users set managerid=? where managerid=? and id<>?", it.id, id, id) == impact.total)
    }

    // Cascades handle owned requests, recipient receipts, redirects, resets and access links.
    // Transfer labels and rejected manual inputs can mention an account without a live FK.
    db.update("delete from transfer_receipts where jsonb_exists(labels, ?)", id.toString())
    db.update("delete from manual_receipts where recipient_id is null and input->>'recipientId'=?", id.toString())
    db.update("""
        update balance_messages set points=null,
          status=case when status in ('UNATTEMPTED','FAILED') then 'HELD' else status end
        where recipient_id=?
    """, id)
    db.update("delete from mail_outbox where recipient_id=?", id)
    db.update("delete from decision_effects where recipient_id=?", id)
    db.update("delete from balance_effects where recipient_id=?", id)
    check(db.update("delete from user_dpms where user_id=?", id) == impact.deleted)
    db.update("update user_dpms set create_id=null where create_id=?", id)
    check(db.update("delete from users where id=?", id) == 1)
  }
}

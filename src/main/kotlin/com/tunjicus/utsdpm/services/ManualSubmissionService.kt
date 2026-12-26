package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.ManualInput
import com.tunjicus.utsdpm.dtos.ManualReceipt
import com.tunjicus.utsdpm.dtos.ManualStatus
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
@Transactional(propagation = Propagation.REQUIRES_NEW)
class ManualSubmissionService(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
  private val timeFormat = DateTimeFormatter.ofPattern("HHmm")

  fun register(owner: Int, id: UUID, input: ManualInput): ManualReceipt {
    // Account deletion locks the receipt table exclusively before users.
    // Acquire the INSERT's table lock early to preserve that order.
    db.execute("lock table manual_receipts in row exclusive mode")
    val reserved = db.update("""
        insert into submission_request_keys (owner_id, request_id) values (?, ?)
        on conflict do nothing
    """, owner, id)
    val payload = mapper.writeValueAsString(input)
    if (reserved == 0) {
      // Resolve prior outcomes before checking current catalog facts. Only
      // registration and lookup follow redirects, never execution.
      val original = db.queryForList("""
          select original_id from manual_redirects
          where owner_id=? and request_id=? and input=?::jsonb
      """, UUID::class.java, owner, id, payload).singleOrNull() ?: id
      val prior = locked(owner, original) ?: conflict()
      authorize(owner, prior.input.recipientId)
      if (original == id && prior.input != input) conflict()
      return prior
    }

    val driver = authorize(owner, input.recipientId)
    // Every status change and acknowledgement also holds the owner and
    // recipient locks. Don't take a competing request lock in reverse order.
    val competing = db.query("""
        select * from manual_receipts
        where owner_id=? and recipient_id=? and acknowledged_at is null and status <> 'REJECTED'
          and input->>'date'=? and input->>'typeId'=? and upper(input->>'block')=upper(?)
          and input->>'startTime'=? and input->>'endTime'=?
    """, ::read, owner, input.recipientId, input.date, input.typeId.toString(), input.block,
        input.startTime, input.endTime).singleOrNull()
    if (competing != null) {
      db.update("""
          insert into manual_redirects (owner_id, request_id, input, original_id)
          values (?, ?, ?::jsonb, ?)
      """, owner, id, payload, competing.requestId)
      return competing
    }

    val label = if (driver != null && db.queryForObject("""
        select exists(select from users where id <> ?
            and lower(trim(trim(firstname) || ' ' || trim(lastname)))=lower(?))
    """, Boolean::class.java, input.recipientId, driver) == true) "Account #${input.recipientId}" else null
    val selection = catalog(input)
    val reason = when {
      driver == null -> "UNAVAILABLE_RECIPIENT"
      selection == null -> "STALE_TYPE"
      else -> null
    }
    val status = if (reason == null) ManualStatus.REGISTERED else ManualStatus.REJECTED
    val receipt = ManualReceipt(id, status, input, driver ?: "Unavailable", label,
        selection?.type ?: "Unavailable", selection?.group ?: "Unavailable",
        selection?.suggestion, reason = reason)
    db.update("""
        insert into manual_receipts
            (owner_id, request_id, input, recipient_id, driver, distinguishing_label,
             type_name, group_name, suggestion, registered_at, status, reason)
        values (?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    """, owner, id, payload, driver?.let { input.recipientId }, receipt.driver, label,
        receipt.typeName, receipt.groupName, receipt.suggestion, Timestamp.from(clock.instant()),
        status.name, reason)
    return receipt
  }

  fun outstanding(owner: Int): List<ManualReceipt> {
    authorize(owner, owner)
    return db.query("""
        select * from manual_receipts where owner_id=? and acknowledged_at is null
        order by registered_at, request_id
    """, ::read, owner)
  }

  fun lookup(owner: Int, id: UUID): ManualReceipt {
    val original = db.queryForList("""
        select original_id from manual_redirects where owner_id=? and request_id=?
    """, UUID::class.java, owner, id).singleOrNull() ?: id
    return requireReceipt(owner, original)
  }

  private fun requireReceipt(owner: Int, id: UUID): ManualReceipt {
    val receipt = locked(owner, id) ?: throw NoSuchElementException()
    authorize(owner, receipt.input.recipientId)
    return receipt
  }

  fun acknowledge(owner: Int, id: UUID) {
    if (!requireReceipt(owner, id).terminal()) conflict()
    db.update("""
        update manual_receipts set acknowledged_at=?
        where owner_id=? and request_id=? and acknowledged_at is null
    """, Timestamp.from(clock.instant()), owner, id)
  }

  fun cancel(owner: Int, id: UUID): ManualReceipt {
    val receipt = requireReceipt(owner, id)
    if (receipt.terminal()) return receipt
    return save(owner, receipt.copy(status = ManualStatus.REJECTED, reason = "CANCELLED"))
  }

  fun execute(owner: Int, id: UUID, override: Boolean): ManualReceipt {
    val receipt = requireReceipt(owner, id)
    if (receipt.terminal()) return receipt
    if (override && receipt.status != ManualStatus.DUPLICATE) conflict()
    if (!override && receipt.status == ManualStatus.DUPLICATE) return receipt

    val input = receipt.input
    val selection = catalog(input) ?: return save(owner,
        receipt.copy(status = ManualStatus.REJECTED, reason = "STALE_TYPE"))
    val date = LocalDate.parse(input.date)
    if (!override && db.queryForObject("""
        select exists(select from user_dpms
            where user_id=? and date=? and dpm_id=? and upper(trim(block))=upper(?)
              and not ignored and (disposition is null or disposition in ('PENDING','APPROVED')))
    """, Boolean::class.java, input.recipientId, date, input.typeId, input.block) == true) {
      return save(owner, receipt.copy(status = ManualStatus.DUPLICATE))
    }

    val eventId = db.queryForObject("""
        insert into user_dpms
            (create_id, user_id, dpm_id, date, block, location, start_time, end_time, notes,
             points, original_suggestion, created_at, source, disposition)
        values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'MANUAL', 'PENDING')
        returning user_dpm_id
    """, Int::class.java, owner, input.recipientId, input.typeId, date, input.block, input.location,
        LocalTime.parse(input.startTime, timeFormat), LocalTime.parse(input.endTime, timeFormat),
        input.notes, selection.suggestion, selection.suggestion, Timestamp.from(clock.instant()))
    return save(owner, receipt.copy(status = ManualStatus.APPLIED, eventId = eventId))
  }

  private fun ManualReceipt.terminal() =
      status == ManualStatus.REJECTED || status == ManualStatus.APPLIED

  private fun save(owner: Int, receipt: ManualReceipt): ManualReceipt {
    check(db.update("""
        update manual_receipts set status=?, event_id=?, reason=?
        where owner_id=? and request_id=?
    """, receipt.status.name, receipt.eventId, receipt.reason, owner, receipt.requestId) == 1)
    return receipt
  }

  private fun locked(owner: Int, id: UUID) = db.query("""
      select * from manual_receipts where owner_id=? and request_id=? for no key update
  """, ::read, owner, id).singleOrNull()

  private fun read(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = ManualReceipt(
      row.getObject("request_id", UUID::class.java), ManualStatus.valueOf(row.getString("status")),
      mapper.readValue(row.getString("input"), ManualInput::class.java),
      row.getString("driver"), row.getString("distinguishing_label"),
      row.getString("type_name"), row.getString("group_name"),
      row.getObject("suggestion", Int::class.javaObjectType),
      row.getObject("event_id", Int::class.javaObjectType), row.getString("reason"))

  // Lock the accounts in stable order, including self-submission. FOR UPDATE
  // also serializes the duplicate check with inserts via the user_id FK.
  // Only the author needs a working login and a current staff role.
  private fun authorize(owner: Int, recipient: Int): String? {
    val names = db.query("""
        select id, trim(trim(firstname) || ' ' || trim(lastname)) as name
        from users where id in (?, ?) and (id <> ? or (enabled and changed))
        order by id for update
    """, { row, _ -> row.getInt("id") to row.getString("name") }, owner, recipient, owner).toMap()
    val role = db.queryForList("""
        select r.name from user_roles ur join roles r using (role_id)
        where ur.user_id=? for share of ur, r
    """, String::class.java, owner).singleOrNull()
    if (owner !in names || role !in setOf("SUPERVISOR", "MANAGER", "ADMIN", "ANALYST")) {
      throw AccessDeniedException("Submission unavailable")
    }
    return names[recipient]
  }

  private data class Selection(val group: String, val type: String, val suggestion: Int)

  private fun catalog(input: ManualInput): Selection? {
    val group = db.queryForList("""
        select group_name from dpm_groups where dpm_group_id=? and revision=? and active for share
    """, String::class.java, input.groupId, input.groupRevision).singleOrNull() ?: return null
    return db.query("""
        select name, points from dpms
        where dpm_id=? and dpm_group_id=? and revision=? and active and points between -50 and 50
        for share
    """, { row, _ -> Selection(group, row.getString("name"), row.getInt("points")) },
        input.typeId, input.groupId, input.typeRevision).singleOrNull()
  }

  private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT)
}

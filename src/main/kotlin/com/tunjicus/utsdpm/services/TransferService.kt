package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.tunjicus.utsdpm.dtos.TransferInput
import com.tunjicus.utsdpm.dtos.TransferReceipt
import com.tunjicus.utsdpm.security.UserPrincipal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
class TransferService(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
  private val named = NamedParameterJdbcTemplate(db)

  fun register(owner: UserPrincipal, id: UUID, input: TransferInput): TransferReceipt {
    lockWriter()
    // Share the owner's request namespace with manual entry and decisions.
    // Reserve before locking users, just like those two workflows.
    val reserved = db.update("""
        insert into submission_request_keys (owner_id, request_id) values (?, ?)
        on conflict do nothing
    """, owner.accountId, id)
    if (reserved == 0) {
      lockAccounts(owner)
      val prior = find(owner, id) ?: conflict()
      if (prior.input != input) conflict()
      return prior
    }

    val ids = input.accountIds()
    lockAccounts(owner, ids)
    val status = if (current(owner, input)) SubmissionStatus.REGISTERED else SubmissionStatus.REJECTED
    val receipt = TransferReceipt(id, status, input, labels(ids))
    db.update("""
        insert into transfer_receipts (owner_id, request_id, input, labels, registered_at, status)
        values (?, ?, ?::jsonb, ?::jsonb, ?, ?)
    """, owner.accountId, id, mapper.writeValueAsString(input), mapper.writeValueAsString(receipt.labels),
        Timestamp.from(clock.instant()), status.name)
    return receipt
  }

  @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
  fun outstanding(owner: UserPrincipal): List<TransferReceipt> {
    authorize(owner)
    return db.query("""
        select * from transfer_receipts where owner_id=? and acknowledged_at is null
        order by registered_at, request_id
    """, ::read, owner.accountId)
  }

  @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
  fun lookup(owner: UserPrincipal, id: UUID): TransferReceipt {
    authorize(owner)
    return find(owner, id) ?: throw NoSuchElementException()
  }

  fun acknowledge(owner: UserPrincipal, id: UUID) {
    lockWriter()
    lockAccounts(owner)
    val receipt = find(owner, id) ?: throw NoSuchElementException()
    if (receipt.status == SubmissionStatus.REGISTERED) conflict()
    db.update("""
        update transfer_receipts set acknowledged_at=?
        where owner_id=? and request_id=? and acknowledged_at is null
    """, Timestamp.from(clock.instant()), owner.accountId, id)
  }

  fun cancel(owner: UserPrincipal, id: UUID) = resolve(owner, id, cancel = true)

  fun execute(owner: UserPrincipal, id: UUID) = resolve(owner, id, cancel = false)

  private fun resolve(owner: UserPrincipal, id: UUID, cancel: Boolean): TransferReceipt {
    lockWriter()
    val receipt = find(owner, id)
    val apply = !cancel && receipt?.status == SubmissionStatus.REGISTERED
    lockAccounts(owner, if (apply) checkNotNull(receipt).input.accountIds() else emptySet())
    if (receipt == null) throw NoSuchElementException()
    if (receipt.status != SubmissionStatus.REGISTERED) return receipt
    val status = if (apply && current(owner, receipt.input)) {
      transfer(receipt.input)
      SubmissionStatus.APPLIED
    } else SubmissionStatus.REJECTED
    check(db.update("""
        update transfer_receipts set status=? where owner_id=? and request_id=? and status='REGISTERED'
    """, status.name, owner.accountId, id) == 1)
    return receipt.copy(status = status)
  }

  // Serialize membership changes (including new accounts) and all transfer
  // transitions. Account locks also conflict with event recipient FK checks
  // and the account locks held by decisions, manual submissions and AutoGen.
  private fun lockWriter() = db.execute("select pg_advisory_xact_lock(11706,1)")

  private fun lockAccounts(owner: UserPrincipal, ids: Set<Int> = emptySet()) {
    named.queryForList("select id from users where id in (:ids) order by id for update",
        mapOf("ids" to (ids + owner.accountId)), Int::class.javaObjectType)
    // A writer may have committed while either lock was waiting. Always
    // take a fresh statement snapshot before checking authority and facts.
    authorize(owner)
  }

  private fun authorize(owner: UserPrincipal) {
    if (db.queryForObject("""
        select exists(select from users u join user_roles ur on ur.user_id=u.id join roles r using (role_id)
          where u.id=? and u.enabled and u.changed and u.credential_revision=? and r.name='ADMIN')
    """, Boolean::class.java, owner.accountId, owner.credentialRevision) != true)
      throw AccessDeniedException("Transfer unavailable")
  }

  private data class Account(
      val id: Int, val revision: Long, val managerId: Int, val pending: Int,
      val reviewer: Boolean, val enabled: Boolean,
  )

  private fun current(owner: UserPrincipal, input: TransferInput): Boolean {
    val accounts = named.query("""
        select u.id, u.revision, u.managerid, u.enabled, r.name in ('MANAGER','ADMIN') as reviewer,
               coalesce(p.pending, 0) as pending
        from users u left join user_roles ur on ur.user_id=u.id left join roles r using (role_id)
        left join (select user_id, count(*) as pending from user_dpms
                   where approved is not true and ignored is not true
                     and (disposition is null or disposition='PENDING') group by user_id) p on p.user_id=u.id
        where u.id in (:ids)
    """, mapOf("ids" to input.accountIds())) { row, _ ->
      Account(row.getInt("id"), row.getLong("revision"), row.getInt("managerid"),
          row.getInt("pending"), row.getBoolean("reviewer"), row.getBoolean("enabled"))
    }.associateBy { it.id }
    val source = accounts[input.sourceId] ?: return false
    if (source.revision != input.sourceRevision) return false
    if (input.role != null && (!input.all || owner.accountId == source.id || !source.reviewer)) return false

    val rows = input.rows
    if (rows.distinctBy { it.id }.size != rows.size) return false
    if (input.all && db.queryForObject("select count(*) from users where managerid=?",
            Int::class.java, source.id) != rows.size) return false
    if (rows.isEmpty())
      return input.role != null && input.replacementId == null && input.replacementRevision == null

    // A report who is an eligible reviewer can receive the assignment,
    // including their own. Only the source is excluded.
    val replacement = accounts[input.replacementId] ?: return false
    if (replacement.id == source.id || !replacement.enabled || !replacement.reviewer ||
        replacement.revision != input.replacementRevision) return false
    return rows.all { row ->
      val report = accounts[row.id] ?: return@all false
      report.managerId == source.id && report.revision == row.revision && report.pending == row.pending
    }
  }

  private fun transfer(input: TransferInput) {
    if (input.rows.isNotEmpty()) {
      check(named.update("""
          update users set managerid=:replacement where managerid=:source and id in (:ids)
      """, mapOf("replacement" to input.replacementId, "source" to input.sourceId,
          "ids" to input.rows.map { it.id })) == input.rows.size)
    }
    val role = input.role ?: return
    if (role == "Driver") {
      check(db.update("delete from user_roles where user_id=?", input.sourceId) == 1)
    } else {
      check(db.update("""
          update user_roles set role_id=(select role_id from roles where name=?) where user_id=?
      """, role.uppercase(), input.sourceId) == 1)
    }
  }

  private fun labels(ids: Set<Int>): Map<Int, String> {
    val names = named.query("""
        with names as (select id, trim(trim(firstname) || ' ' || trim(lastname)) as name from users),
             labels as (select *, count(*) over (partition by lower(name)) > 1 as ambiguous from names)
        select * from labels where id in (:ids)
    """, mapOf("ids" to ids)) { row, _ ->
      val id = row.getInt("id")
      val name = row.getString("name")
      id to when {
        name.isBlank() -> "Account #$id"
        row.getBoolean("ambiguous") -> "$name (Account #$id)"
        else -> name
      }
    }.toMap()
    return ids.associateWith { names[it] ?: "Account #$it" }
  }

  private fun find(owner: UserPrincipal, id: UUID) = db.query("""
      select * from transfer_receipts where owner_id=? and request_id=?
  """, ::read, owner.accountId, id).singleOrNull()

  private fun read(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = TransferReceipt(
      row.getObject("request_id", UUID::class.java), SubmissionStatus.valueOf(row.getString("status")),
      mapper.readValue<TransferInput>(row.getString("input")), mapper.readValue<Map<Int, String>>(row.getString("labels")))

  private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT)
}

package com.tunjicus.utsdpm.services

import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

data class MailNotice(
    val reference: UUID,
    val eventId: Int,
    val recipientId: Int,
    val address: String,
    val decision: Decision,
    val adjustment: Int,
    val typeName: String,
    val date: LocalDate,
    val block: String,
    val managerName: String?,
    val managerEmail: String?,
    val agedOut: Boolean,
)

@Service
class MailOutboxService(
    private val db: JdbcTemplate,
    transactions: PlatformTransactionManager,
    private val clock: Clock,
) {
  private val tx = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
  }

  /**
   * Returns false when no more work is available. The transport must block
   * until provider acceptance and throw on uncertainty. A timeout, process
   * loss or failed final commit leaves the claim unconfirmed, never pending.
   */
  fun dispatchNext(send: (MailNotice) -> Unit): Boolean {
    val reference = tx.execute {
      db.queryForList("""
          update mail_outbox set status='UNCONFIRMED', attempted_at=?
          where exists (select 1 from redesign_schema where version >= 2)
            and reference=(select reference from mail_outbox where status='PENDING'
                           order by reference limit 1 for update skip locked)
          returning reference
      """, UUID::class.java, Timestamp.from(clock.instant())).singleOrNull()
    } ?: return false

    tx.executeWithoutResult {
      val notice = eligible(reference)
      if (notice != null) send(notice)
      db.update("update mail_outbox set status=? where reference=?",
          if (notice == null) "SUPPRESSED" else "ACCEPTED", reference)
    }
    return true
  }

  // Lock the account before the event. Keep both locked through acceptance
  // to serialize address edits, deletion, reset and reversal with the send.
  private fun eligible(reference: UUID): MailNotice? {
    val active = db.queryForList("""
        select u.id from mail_outbox m join users u on u.id=m.recipient_id
        where m.reference=? and u.enabled and u.address_revision=m.address_revision
        for no key update of u
    """, Int::class.javaObjectType, reference)
    if (active.isEmpty()) return null

    return db.query("""
        select trim(u.username) as username, m.event_id, m.recipient_id, m.decision, e.adjustment,
               d.type_name, d.date, d.block, d.created_at,
               trim(manager.firstname || ' ' || manager.lastname) as manager_name,
               trim(manager.username) as manager_email
        from mail_outbox m
        join decision_effects e using (event_id, recipient_id, decision)
        join users u on u.id=m.recipient_id
        join user_dpms d on d.user_dpm_id=m.event_id and d.user_id=u.id
        left join users manager on manager.id=u.managerid and manager.enabled and exists (
            select 1 from user_roles ur join roles r using (role_id)
            where ur.user_id=manager.id and r.name in ('MANAGER','ADMIN'))
        where m.reference=? and d.approved and
            ((m.decision='APPROVE' and not d.ignored and d.disposition='APPROVED')
              or (m.decision='REVERSE' and d.ignored and d.disposition='REVERSED'))
        for update of d
    """, { row, _ ->
      MailNotice(reference, row.getInt("event_id"), row.getInt("recipient_id"),
          row.getString("username"), Decision.valueOf(row.getString("decision")),
          row.getInt("adjustment"), row.getString("type_name"),
          row.getObject("date", LocalDate::class.java), row.getString("block"),
          row.getString("manager_name"), row.getString("manager_email"),
          row.getTimestamp("created_at").toInstant() < HistoryWindow.cutoff(clock))
    }, reference).singleOrNull()
  }
}

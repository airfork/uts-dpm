package com.tunjicus.utsdpm.services

import java.sql.Timestamp
import java.time.Clock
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
          where reference=(select reference from mail_outbox where status='PENDING'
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
    val notice = db.query("""
        select u.username, m.event_id, m.recipient_id, m.decision, e.adjustment
        from mail_outbox m join users u on u.id=m.recipient_id
        join decision_effects e using (event_id, recipient_id, decision)
        where m.reference=? and u.enabled and u.address_revision=m.address_revision
        for update of u
    """, { row, _ ->
      MailNotice(reference, row.getInt("event_id"), row.getInt("recipient_id"),
          row.getString("username"), Decision.valueOf(row.getString("decision")),
          row.getInt("adjustment"))
    }, reference).singleOrNull() ?: return null
    val reverse = notice.decision == Decision.REVERSE
    val visible = db.queryForList("""
        select user_dpm_id from user_dpms where user_dpm_id=? and user_id=?
        and approved and ignored=? and disposition=? for update
    """, Int::class.javaObjectType, notice.eventId, notice.recipientId, reverse,
        if (reverse) "REVERSED" else "APPROVED")
    return notice.takeIf { visible.isNotEmpty() }
  }
}

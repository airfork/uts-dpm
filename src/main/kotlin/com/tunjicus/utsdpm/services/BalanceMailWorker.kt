package com.tunjicus.utsdpm.services

import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

@Service
@Profile("prod", "paired")
@ConditionalOnProperty(name = ["spring.jpa.hibernate.ddl-auto"], havingValue = "validate")
class BalanceMailWorker(
    private val db: JdbcTemplate,
    transactions: PlatformTransactionManager,
    private val email: EmailService,
) {
  private val log = LoggerFactory.getLogger(javaClass)
  private val tx = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
  }

  // Access and approval mail share the scheduler. Yield after one recipient,
  // even when a bulk job queues more messages than a single tick can send.
  @Scheduled(fixedDelay = 500)
  @Synchronized
  fun poll() {
    try {
      dispatchNext()
    } catch (_: Exception) {
      log.warn("Balance dispatch interrupted. Check unconfirmed messages before reconciliation.")
    }
  }

  @Synchronized
  fun drain() {
    while (dispatchNext()) {
      // The paired launcher's explicit drain waits for the entire queue.
    }
  }

  private fun dispatchNext(): Boolean {
    if (Thread.currentThread().isInterrupted) return false
    val reference = claim() ?: return false
    tx.executeWithoutResult {
      val notice = eligible(reference)
      val status = try {
        if (notice != null && email.sendBalance(notice)) "ACCEPTED" else "HELD"
      } catch (_: BalanceMailRejected) {
        "FAILED"
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return@executeWithoutResult
      } catch (_: Exception) {
        // Provider errors can contain private message contents. Leave the
        // durable claim intact and continue with other recipients.
        log.warn("Balance message acceptance unconfirmed.")
        return@executeWithoutResult
      }
      db.update("update balance_messages set status=? where reference=? and status='UNCONFIRMED'",
          status, reference)
    }
    return true
  }

  // Commit before transport. A crash or failed final commit cannot make this
  // recipient available again. Only the explicit FAILED retry queues a new attempt.
  private fun claim() = tx.execute {
    db.queryForList("""
        update balance_messages set status='UNCONFIRMED'
        where reference=(select reference from balance_messages where status='UNATTEMPTED'
                         order by captured_at, reference limit 1 for update skip locked)
        returning reference
    """, UUID::class.java).singleOrNull()
  }

  private fun eligible(reference: UUID): BalanceNotice? {
    // Deletion also locks users before messages. Keep the account and the
    // guard_account_access address lock through synchronous provider acceptance.
    val address = db.queryForList("""
        select trim(u.username) from users u join balance_messages m on m.recipient_id=u.id
        where m.reference=? and u.enabled and u.address_revision=m.address_revision
        for no key update of u
    """, String::class.java, reference).singleOrNull() ?: return null
    db.queryForList("select pg_advisory_xact_lock(11704, hashtext(lower(trim(?))))", address)
    return db.query("""
        select m.points, m.captured_at, trim(manager.firstname || ' ' || manager.lastname) as manager_name,
               trim(manager.username) as manager_email
        from balance_messages m join users u on u.id=m.recipient_id
        left join users manager on manager.id=u.managerid and manager.enabled and exists (
            select from user_roles ur join roles r using (role_id)
            where ur.user_id=manager.id and r.name in ('MANAGER','ADMIN'))
        where m.reference=? and m.status='UNCONFIRMED' and m.points is not null
          and not exists (select from users other where other.id<>u.id
                          and lower(trim(other.username))=lower(trim(u.username)))
        for update of m
    """, { row, _ ->
      BalanceNotice(address, row.getInt("points"), row.getTimestamp("captured_at").toInstant(),
          row.getString("manager_name"), row.getString("manager_email"))
    }, reference).singleOrNull()
  }
}

package com.tunjicus.utsdpm.services

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
@Profile("prod", "paired")
@ConditionalOnProperty(name = ["spring.jpa.hibernate.ddl-auto"], havingValue = "validate")
class ApprovalMailWorker(
    private val outbox: MailOutboxService,
    private val email: EmailService,
) {
  private val log = LoggerFactory.getLogger(javaClass)

  // The database is the queue. A new process picks up any committed PENDING rows.
  @Scheduled(fixedDelay = 2000)
  fun poll() {
    try {
      drain()
    } catch (_: Exception) {
      // Provider exceptions can include message contents and addresses.
      log.warn("DPM mail dispatch interrupted. Check unconfirmed outbox entries before reconciliation.")
    }
  }

  // A manual drain also waits for any in-flight scheduled dispatch in this process.
  @Synchronized
  fun drain() {
    while (!Thread.currentThread().isInterrupted && outbox.dispatchNext(email::sendDecision)) {
      // Each dispatch claims and resolves exactly one notice in independent transactions.
    }
  }
}

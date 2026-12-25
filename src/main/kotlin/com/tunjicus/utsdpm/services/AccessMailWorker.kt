package com.tunjicus.utsdpm.services

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
@Profile("prod", "paired")
@ConditionalOnProperty(name = ["spring.jpa.hibernate.ddl-auto"], havingValue = "validate")
class AccessMailWorker(private val access: AccessService) {
  private val log = LoggerFactory.getLogger(javaClass)

  @Scheduled(fixedDelay = 2000)
  fun poll() {
    try {
      access.drain()
    } catch (_: Exception) {
      log.warn("Access mail interrupted. Check unconfirmed entries before reconciliation.")
    }
  }
}

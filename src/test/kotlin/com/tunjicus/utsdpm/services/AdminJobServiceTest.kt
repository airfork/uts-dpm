package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.AdminInput
import com.tunjicus.utsdpm.dtos.ManualInput
import com.tunjicus.utsdpm.paired.PairedServer
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.awaitility.Awaitility.await
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.*
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminJobServiceTest {
  private val server = PairedServer(port = 0)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val service get() = server.context.getBean(AdminJobService::class.java)
  private val owner get() = UserPrincipal.fromUser(
      requireNotNull(server.context.getBean(UserRepository::class.java).findByIdAndEnabledTrue(1)))

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()

  @Test
  fun statusAndTerminalActionsDoNotWaitForUnrelatedMailTransport() {
    val admin = owner
    val id = UUID.randomUUID()
    service.register(admin, id, AdminInput("EMAIL", "FULL_TIME"))
    val canceled = service.cancel(admin, id)
    Executors.newSingleThreadExecutor().use { pool ->
      db.dataSource!!.connection.use { sender ->
        sender.autoCommit = false
        sender.createStatement().execute("select id from users where id=8 for no key update")
        try {
          pool.submit {
            assertThat(service.list(admin)).contains(canceled)
            assertThat(service.lookup(admin, id)).isEqualTo(canceled)
            assertThat(service.revalidate(admin, id)).isEqualTo(canceled)
            assertThat(service.execute(admin, id, "SEND")).isEqualTo(canceled)
            service.acknowledge(admin, id)
          }.get(10, TimeUnit.SECONDS)
        } finally {
          sender.rollback()
        }
      }
    }
  }

  @Test
  fun manualRegistrationWaitsForDeletionBeforeLockingUsers() {
    val manual = server.context.getBean(ManualSubmissionService::class.java)
    val input = ManualInput(8, 1, 0, 3, 0, "2026-12-25", "EB1", "OFF", "1000", "1100", "")
    Executors.newSingleThreadExecutor().use { pool ->
      db.dataSource!!.connection.use { deletion ->
        deletion.autoCommit = false
        deletion.createStatement().execute("lock table manual_receipts in exclusive mode")
        val future = pool.submit { manual.register(1, UUID.randomUUID(), input) }
        try {
          await().atMost(10, TimeUnit.SECONDS).until {
            db.queryForObject("""
                select exists(select from pg_locks where relation='manual_receipts'::regclass and not granted)
            """, Boolean::class.java) == true
          }
          deletion.createStatement().execute("select id from users where id in (1,8) order by id for update nowait")
        } finally {
          deletion.rollback()
        }
        future.get(10, TimeUnit.SECONDS)
      }
    }
  }

  @Test
  fun failedReceiptRollsBackQueueAndLeavesReviewAvailable() {
    val id = UUID.randomUUID()
    val review = service.register(owner, id, AdminInput("EMAIL", "ALL"))
    db.execute("alter table admin_jobs add constraint reject_apply check (status <> 'APPLIED') not valid")
    try {
      assertThatThrownBy { service.execute(owner, id, "SEND") }.isInstanceOf(DataIntegrityViolationException::class.java)
      assertThat(service.revalidate(owner, id)).isEqualTo(review)
      assertThat(db.queryForList("select * from balance_messages where request_id=?", id)).isEmpty()
    } finally {
      db.execute("alter table admin_jobs drop constraint reject_apply")
    }
    val applied = service.execute(owner, id, "SEND")
    assertThat(applied.status).isEqualTo("APPLIED")
    assertThat(applied.messages).hasSize(requireNotNull(review.impact).total)
    service.acknowledge(owner, id)
  }

  @Test
  fun unacknowledgedReceiptsSurviveListLimitAndTiesAreNewestFirst() {
    val original = UUID.randomUUID()
    service.register(owner, original, AdminInput("RESET"))
    service.cancel(owner, original)
    val recent = List(25) {
      val id = UUID.randomUUID()
      service.register(owner, id, AdminInput("EMAIL", "INDIVIDUAL", 8))
      service.cancel(owner, id)
      service.acknowledge(owner, id)
      id
    }
    assertThat(service.list(owner).map { it.requestId }).startsWith(*(recent.reversed() + original).toTypedArray())
    service.acknowledge(owner, original)
    assertThat(service.list(owner).map { it.requestId }).doesNotContain(original)
  }
}

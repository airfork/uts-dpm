package com.tunjicus.utsdpm.services

import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.security.access.AccessDeniedException
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.MountableFile

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SubmissionReceiptTest {
  private val pg = PostgreSQLContainer<Nothing>("postgres:16-alpine").apply {
    withUrlParam("sslmode", "disable")
  }
  private lateinit var db: JdbcTemplate

  private val clock = Clock.fixed(Instant.parse("2026-12-25T17:00:00Z"), ZoneId.of("America/New_York"))
  private fun connection() = JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password))
  private val id = UUID.randomUUID()
  private val action = SubmissionAction(70, 60, 0, 0, Decision.APPROVE)
  private val tx get() = DataSourceTransactionManager(requireNotNull(db.dataSource))
  private fun service() = SubmissionReceiptService(db, tx, clock)
  private fun mail() = MailOutboxService(db, tx, clock)
  private fun scalar(sql: String) = db.queryForObject(sql, Int::class.java)
  private fun state(decision: String = "APPROVE") =
      db.queryForObject("select status from mail_outbox where decision=?", String::class.java, decision)

  @BeforeAll
  fun migrate() {
    pg.start()
    val root = "/docker-entrypoint-initdb.d"
    pg.copyFileToContainer(MountableFile.forHostPath(File("db_scripts").absolutePath), root)
    val install = pg.execInContainer("psql", "-X", "-v", "ON_ERROR_STOP=1",
        "-U", pg.username, "-d", pg.databaseName, "-f", "$root/init.sql")
    assertThat(install.exitCode).withFailMessage("%s", install.stderr).isZero()
    db = connection()

    for (table in listOf("submission_request_keys", "submission_receipts", "decision_effects", "mail_outbox")) {
      assertThat(db.queryForObject("select to_regclass(?)::text", String::class.java, table)).isEqualTo(table)
      assertThat(db.queryForObject("select count(*) from $table", Int::class.java)).isZero()
    }
  }

  @AfterAll
  fun close() = pg.close()

  @BeforeEach
  fun seed() {
    db.execute("truncate submission_request_keys, submission_receipts, mail_outbox, decision_effects, user_dpms")
    db.update("delete from users where id in (50,60,61)")
    db.update("""
        insert into users (id,managerid,username,password,firstname,lastname,changed,points)
        values (50,1,'staff@example.invalid','x','Staff','A',true,0),
               (60,50,'driver@example.invalid','x','Driver','B',true,4)
    """)
    db.update("insert into user_roles values (50,2)")
    db.update("""
        insert into user_dpms (user_dpm_id,create_id,user_id,block,date,dpm_id,points,created_at,start_time,end_time)
        values (70,1,60,'EB2','2026-12-24',3,2,now(),'21:00','23:00')
    """)
  }

  private fun approve(): SubmissionReceipt {
    service().register(50, id, action)
    return service().execute(50, id, action)
  }

  @Test
  fun independentRegistrationAndLostResponseSurviveRestart() {
    TransactionTemplate(tx).executeWithoutResult {
      service().register(50, id, action)
      it.setRollbackOnly()
    }
    assertThat(service().acknowledge(50, id)).isFalse()
    assertThat(service().outstanding(50).single().action).isEqualTo(action)
    assertThat(service().outstanding(1)).isEmpty()
    assertThat(service().lookup(50, id)?.action).isEqualTo(action)
    val receipt = service().execute(50, id, action)
    // A reload after the commit may lose even the request ID.
    assertThat(service().outstanding(50)).containsExactly(receipt)
    assertThat(service().acknowledge(1, id)).isFalse()
    assertThat(service().outstanding(1)).isEmpty()
    assertThat(service().acknowledge(50, id)).isTrue()
    assertThat(service().acknowledge(50, id)).isTrue()
    assertThat(service().outstanding(50)).isEmpty()
    assertThat(receipt.accountId).isEqualTo(50)
    assertThat(receipt.eventId).isEqualTo(70)
    assertThat(receipt.balanceAfter).isEqualTo(6)
    assertThat(receipt.resolvedAt).isEqualTo(clock.instant())
    db.update("update users set points=10 where id=60")
    assertThat(service().register(50, id, action)).isEqualTo(receipt)
    assertThat(service().execute(50, id, action)).isEqualTo(receipt)
    assertThat(service().lookup(50, id)).isEqualTo(receipt)
    assertThat(scalar("select count(*) from decision_effects where actor_id=50 and balance_before=4 and adjustment=2")).isOne()
    assertThat(scalar("select points from users where id=60")).isEqualTo(10)
    assertThat(state()).isEqualTo("PENDING")
    assertThat(service().lookup(1, id)).isNull()
    assertThatThrownBy { service().execute(1, id, action) }.isInstanceOf(NoSuchElementException::class.java)
    val changed = action.copy(accountRevision = 1)
    assertThatThrownBy { service().register(50, id, changed) }.isInstanceOf(IllegalArgumentException::class.java)
    assertThatThrownBy { service().execute(50, id, changed) }.isInstanceOf(IllegalArgumentException::class.java)
  }

  @Test
  fun rejectionIsFinalEvenWhenDelayedCopyBecomesValid() {
    val stale = action.copy(accountRevision = 1)
    service().register(50, id, stale)
    val result = service().execute(50, id, stale)
    assertThat(result.status).isEqualTo(SubmissionStatus.REJECTED)
    assertThat(service().outstanding(50)).containsExactly(result)
    assertThat(service().acknowledge(50, id)).isTrue()
    assertThat(service().outstanding(50)).isEmpty()
    db.update("update users set points=5 where id=60")
    assertThat(service().execute(50, id, stale)).isEqualTo(result)
    assertThat(scalar("select count(*) from decision_effects")).isZero()
    assertThat(scalar("select count(*) from mail_outbox")).isZero()
    val fresh = UUID.randomUUID()
    service().register(50, fresh, stale)
    assertThat(service().execute(50, fresh, stale).balanceAfter).isEqualTo(7)
  }

  @Test
  fun unexpectedFailureBeforeReceiptRollsBackAllEffects() {
    service().register(50, id, action)
    db.execute("alter table submission_receipts add constraint inject_fault check (status <> 'APPLIED')")
    try {
      assertThatThrownBy { service().execute(50, id, action) }.isInstanceOf(DataAccessException::class.java)
    } finally {
      db.execute("alter table submission_receipts drop constraint inject_fault")
    }
    assertThat(service().lookup(50, id)?.status).isEqualTo(SubmissionStatus.REGISTERED)
    assertThat(scalar("select points from users where id=60")).isEqualTo(4)
    assertThat(scalar("select count(*) from user_dpms where approved")).isZero()
    assertThat(scalar("select count(*) from decision_effects")).isZero()
    assertThat(scalar("select count(*) from mail_outbox")).isZero()
    assertThat(service().execute(50, id, action).balanceAfter).isEqualTo(6)
  }

  @Test
  fun recheckAuthorityAndErasePrivateReceiptOnOwnerDeletion() {
    approve()
    fun denied() {
      assertThatThrownBy { service().lookup(50, id) }.isInstanceOf(AccessDeniedException::class.java)
      assertThatThrownBy { service().execute(50, id, action) }.isInstanceOf(AccessDeniedException::class.java)
    }
    db.update("update users set managerid=1 where id=60")
    denied()
    db.update("update users set managerid=50 where id=60")
    db.update("delete from user_roles where user_id=50")
    denied()
    db.update("insert into user_roles values (50,1)")
    db.update("update users set enabled=false where id=50")
    denied()
    db.update("update users set enabled=true, changed=false where id=50")
    denied()
    db.update("delete from users where id=50")
    assertThat(service().lookup(50, id)).isNull()
    assertThatThrownBy { service().execute(50, id, action) }.isInstanceOf(NoSuchElementException::class.java)
    db.update("""
        insert into users (id,managerid,username,password,firstname,lastname,changed)
        values (61,1,'staff@example.invalid','x','Staff','A',true)
    """)
    assertThat(service().lookup(61, id)).isNull()
    assertThat(scalar("select count(*) from submission_receipts")).isZero()
    assertThat(scalar("select count(*) from submission_request_keys")).isZero()
    assertThat(scalar("select actor_id from decision_effects")).isEqualTo(50)
  }

  private fun <T> race(work: (Int) -> T): List<T> =
      Executors.newFixedThreadPool(2).use { pool ->
        val start = CountDownLatch(2)
        (0..1).map { index ->
          pool.submit<T> {
            start.countDown()
            check(start.await(5, TimeUnit.SECONDS))
            work(index)
          }
        }.map { it.get(10, TimeUnit.SECONDS) }
      }

  @Test
  fun competingIdsAndConcurrentDeliveryResolveOnce() {
    val entries = race { service().register(50, UUID.randomUUID(), action.copy(eventRevision = it.toLong())) }
    assertThat(entries.distinct()).hasSize(1)
    val winner = entries.first()
    assertThat(scalar("select count(*) from submission_receipts")).isOne()
    assertThat(scalar("select count(*) from submission_request_keys")).isOne()
    if (winner.action.eventRevision == 1L) db.update("update user_dpms set block='B' where user_dpm_id=70")
    val results = race { service().execute(50, winner.requestId, winner.action) }
    assertThat(results.distinct()).hasSize(1)
    assertThat(results.first().balanceAfter).isEqualTo(6)
    assertThat(scalar("select count(*) from decision_effects")).isOne()
    val calls = java.util.concurrent.ConcurrentLinkedQueue<MailNotice>()
    assertThat(race { mail().dispatchNext { calls.add(it) } }).containsExactlyInAnyOrder(true, false)
    assertThat(calls).hasSize(1)
    assertThat(state()).isEqualTo("ACCEPTED")
  }

  @Test
  fun approvalAndReversalHaveIndependentVisibility() {
    approve()
    val reversal = action.copy(eventRevision = 1, accountRevision = 1, decision = Decision.REVERSE)
    assertThatThrownBy { service().register(50, id, reversal) }.isInstanceOf(IllegalArgumentException::class.java)
    assertThatThrownBy { service().register(50, UUID.randomUUID(), reversal) }
        .isInstanceOf(AccessDeniedException::class.java)
    service().register(1, id, reversal)
    assertThat(service().execute(1, id, reversal).balanceAfter).isEqualTo(4)
    val calls = mutableListOf<MailNotice>()
    while (mail().dispatchNext { calls.add(it) }) {}
    assertThat(calls.single().decision).isEqualTo(Decision.REVERSE)
    assertThat(calls.single().adjustment).isEqualTo(-2)
    assertThat(state()).isEqualTo("SUPPRESSED")
    assertThat(state("REVERSE")).isEqualTo("ACCEPTED")
  }

  @Test
  fun disabledSignInDoesNotPreventReceivingPoints() {
    db.update("update users set enabled=false where id=60")
    val current = action.copy(accountRevision = 1)
    service().register(50, id, current)
    assertThat(service().execute(50, id, current).balanceAfter).isEqualTo(6)
  }

  @Test
  fun eventDeletionRemovesPrivateBalanceAndPreservesSuppressionEvidence() {
    approve()
    db.update("delete from user_dpms where user_dpm_id=70")
    assertThat(service().lookup(50, id)).isNull()
    assertThat(scalar("select count(*) from submission_receipts")).isZero()
    assertThat(scalar("select count(*) from decision_effects")).isOne()
    assertThat(mail().dispatchNext { error("event deleted") }).isTrue()
    assertThat(state()).isEqualTo("SUPPRESSED")
  }

  @Test
  fun appliedRequestCannotBeReusedAfterEventDeletion() {
    assertThat(approve().status).isEqualTo(SubmissionStatus.APPLIED)
    db.update("delete from user_dpms where user_dpm_id=70")
    assertRetiredKey()
  }

  @Test
  fun rejectedRequestCannotBeReusedAfterRecipientDeletion() {
    val stale = action.copy(eventRevision = 1)
    service().register(50, id, stale)
    assertThat(service().execute(50, id, stale).status).isEqualTo(SubmissionStatus.REJECTED)
    db.update("delete from user_dpms where user_dpm_id=70")
    db.update("delete from users where id=60")
    assertRetiredKey()
  }

  private fun assertRetiredKey() {
    db.update("""
        insert into users (id,managerid,username,password,firstname,lastname,changed)
        values (61,50,'new@example.invalid','x','Driver','C',true)
    """)
    db.update("""
        insert into user_dpms (user_dpm_id,create_id,user_id,block,date,dpm_id,points,created_at,start_time,end_time)
        values (71,1,61,'EB3','2026-12-25',3,1,now(),'21:00','23:00')
    """)
    val next = action.copy(eventId = 71, recipientId = 61)
    assertThat(service().lookup(50, id)).isNull()
    assertThatThrownBy { service().register(50, id, next) }.isInstanceOf(IllegalArgumentException::class.java)
    assertThatThrownBy { service().execute(50, id, next) }.isInstanceOf(NoSuchElementException::class.java)
    assertThat(scalar("select count(*) from submission_receipts")).isZero()
    assertThat(scalar("select count(*) from submission_request_keys")).isOne()
    assertThat(scalar("select points from users where id=61")).isZero()
    assertThat(service().register(1, id, next).status).isEqualTo(SubmissionStatus.REGISTERED)
    assertThat(service().register(50, UUID.randomUUID(), next).status).isEqualTo(SubmissionStatus.REGISTERED)
  }

  @Test
  fun pauseBeforeDispatchSuppressesObsoleteNotices() {
    for (change in listOf(
        "update users set username='temp' where id=60; update users set username='driver@example.invalid' where id=60",
        "update users set enabled=false where id=60",
        "update user_dpms set ignored=true where user_dpm_id=70",
        "delete from user_dpms",
        "delete from user_dpms; delete from users where id=60")) {
      seed()
      approve()
      db.execute(change)
      assertThat(mail().dispatchNext { error("obsolete notice") }).isTrue()
      assertThat(state()).isEqualTo("SUPPRESSED")
    }
  }

  @Test
  fun dispatchRetainsBothLocksAndNeverReplaysAfterAcceptanceCommitFailure() {
    approve()
    db.execute("alter table mail_outbox add constraint inject_fault check (status <> 'ACCEPTED')")
    val calls = mutableListOf<MailNotice>()
    try {
      assertThatThrownBy {
        mail().dispatchNext {
          calls.add(it)
          for (row in listOf("users where id=60", "user_dpms where user_dpm_id=70")) {
            assertThatThrownBy { connection().execute("select * from $row for update nowait") }
                .rootCause().isInstanceOfSatisfying(java.sql.SQLException::class.java) { failure ->
                  assertThat(failure.sqlState).isEqualTo("55P03")
                }
          }
        }
      }.isInstanceOf(DataAccessException::class.java)
    } finally {
      db.execute("alter table mail_outbox drop constraint inject_fault")
    }
    assertThat(calls.single().address).isEqualTo("driver@example.invalid")
    assertThat(state()).isEqualTo("UNCONFIRMED")
    assertThat(mail().dispatchNext { error("ambiguous send replayed") }).isFalse()
  }

  @Test
  fun twoReviewersRaceButOnlyOneCanApply() {
    service().register(50, id, action)
    service().register(1, id, action)
    val results = race { service().execute(if (it == 0) 50 else 1, id, action) }
    assertThat(results.map { it.status }).containsExactlyInAnyOrder(SubmissionStatus.REJECTED, SubmissionStatus.APPLIED)
    assertThat(scalar("select points from users where id=60")).isEqualTo(6)
    assertThat(scalar("select count(*) from mail_outbox")).isOne()
  }

  @Test
  fun assignedRecipientCannotBeSubstitutedForAnOutOfScopeEvent() {
    db.update("update user_dpms set user_id=1 where user_dpm_id=70")
    assertThatThrownBy { service().register(50, id, action) }.isInstanceOf(AccessDeniedException::class.java)
    assertThat(scalar("select count(*) from submission_receipts")).isZero()
  }

  @Test
  fun conflictingConcurrentRegistrationFreezesOnePayload() {
    val attempts = race { index ->
      runCatching { service().register(50, id, action.copy(accountRevision = index.toLong())) }
    }
    val winner = attempts.single { it.isSuccess }.getOrThrow()
    assertThat(attempts.single { it.isFailure }.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
    assertThat(service().lookup(50, id)).isEqualTo(winner)
  }

  @Test
  fun lostAssignmentHidesOutstandingRequestAndForbidsExecution() {
    service().register(50, id, action)
    db.update("update users set managerid=1 where id=60")
    assertThat(service().outstanding(50)).isEmpty()
    assertThatThrownBy { service().execute(50, id, action) }.isInstanceOf(AccessDeniedException::class.java)
    assertThat(scalar("select points from users where id=60")).isEqualTo(4)
  }

  @Test
  fun balanceOverflowIsTerminalWithoutEffects() {
    db.update("update users set points=32767 where id=60")
    val high = action.copy(accountRevision = 1)
    service().register(50, id, high)
    val rejected = service().execute(50, id, high)
    assertThat(rejected.reason).isEqualTo("BALANCE_OUT_OF_RANGE")
    assertThat(scalar("select count(*) from decision_effects")).isZero()
  }

  @Test
  fun selfReviewUsesOneAccountLock() {
    db.update("update users set managerid=50 where id=50")
    db.update("update user_dpms set user_id=50 where user_dpm_id=70")
    val self = action.copy(recipientId = 50, accountRevision = 1, eventRevision = 1)
    service().register(50, id, self)
    assertThat(service().execute(50, id, self).balanceAfter).isEqualTo(2)
  }

  @Test
  fun acceptanceBeforeTimeoutIsNeverRetried() {
    approve()
    val sent = mutableListOf<UUID>()
    assertThatThrownBy {
      mail().dispatchNext {
        sent.add(it.reference)
        assertThat(connection()
            .queryForObject("select status from mail_outbox where reference=?", String::class.java, it.reference))
            .isEqualTo("UNCONFIRMED")
        throw java.net.SocketTimeoutException()
      }
    }.hasRootCauseInstanceOf(java.net.SocketTimeoutException::class.java)
    assertThat(state()).isEqualTo("UNCONFIRMED")
    assertThat(mail().dispatchNext { sent.add(it.reference) }).isFalse()
    assertThat(sent).hasSize(1)
  }
}

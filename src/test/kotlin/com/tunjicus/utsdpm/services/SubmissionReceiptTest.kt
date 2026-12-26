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
    db.execute("truncate submission_request_keys, submission_receipts, mail_outbox, decision_effects, user_dpms cascade")
    db.update("delete from users where id in (50,60,61)")
    db.update("""
        insert into users (id,managerid,username,password,firstname,lastname,changed,points)
        values (50,1,'staff@example.invalid','x','Staff','A',true,0),
               (60,50,'driver@example.invalid','x','Driver','B',true,4)
    """)
    db.update("insert into user_roles values (50,2)")
    db.update("""
        insert into user_dpms (user_dpm_id,create_id,user_id,block,date,dpm_id,points,created_at,start_time,end_time)
        values (70,1,60,'EB2','2026-12-24',3,2,'2026-12-24 17:00Z','21:00','23:00')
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
    val ids = listOf(id, UUID.randomUUID())
    val entries = race { service().register(50, ids[it], action.copy(eventRevision = it.toLong())) }
    assertThat(entries.distinct()).hasSize(1)
    val winner = entries.first()
    assertThat(scalar("select count(*) from submission_receipts")).isOne()
    assertThat(scalar("select count(*) from submission_request_keys")).isEqualTo(2)
    for (key in ids) assertThat(service().lookup(50, key)).isEqualTo(winner)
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
    assertThat(service().acknowledge(1, id, allowReversal = false)).isFalse()
    assertThat(service().acknowledge(1, id)).isTrue()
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
    assertThat(results.map { it.outcome }).containsOnly("APPROVED")
    assertThat(results.map { it.finalPoints }).containsOnly(2)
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
    // Inserting the manager role and changing their assignment each advance the account.
    val self = action.copy(recipientId = 50, accountRevision = 2, eventRevision = 1)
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

  @Test
  fun cannotApproveIfHistoryWindowChangedAfterReview() {
    // Noon Eastern on December 25 was noon Eastern June 25 (16:00 UTC) six months earlier.
    db.update("update user_dpms set created_at='2026-06-25 15:59:59Z'")
    val viewed = action.copy(eventRevision = 1)
    service().register(50, id, viewed)
    val result = service().execute(50, id, viewed)
    assertThat(result.status).isEqualTo(SubmissionStatus.REJECTED)
    assertThat(result.reason).isEqualTo("STALE_REVIEW")
    assertThat(scalar("select count(*) from decision_effects")).isZero()
    assertThat(scalar("select count(*) from mail_outbox")).isZero()
  }

  @Test
  fun inclusiveCutoffAndLateApprovalNotifyOnceWithoutRevalidatingAgeOnReplay() {
    db.update("update user_dpms set created_at='2026-06-25 16:00:00Z', points=-123")
    val viewed = action.copy(eventRevision = 1)
    service().register(50, id, viewed)
    val applied = service().execute(50, id)
    assertThat(applied.balanceAfter).isEqualTo(-119)
    assertThat(applied.finalPoints).isEqualTo(-123)
    assertThat(applied.snapshot!!.suggestion).isNull()
    val later = SubmissionReceiptService(db, tx, Clock.offset(clock, java.time.Duration.ofSeconds(1)))
    assertThat(later.execute(50, id)).isEqualTo(applied)
    assertThat(scalar("select count(*) from mail_outbox")).isOne()

    seed()
    db.update("update user_dpms set created_at='2026-06-25 15:59:59Z'")
    service().register(50, id, viewed.copy(agedOut = true))
    assertThat(service().execute(50, id).balanceAfter).isEqualTo(6)
    assertThat(scalar("select count(*) from mail_outbox")).isOne()
  }

  @Test
  fun adjustedApprovalFreezesOriginalEventAndCommitsSignedAmountOnce() {
    for (proposal in listOf(-50, 0, 50)) {
      seed()
      db.update("""
          insert into users (id,managerid,username,password,firstname,lastname)
          values (61,1,'other@example.invalid','x','DRIVER','B')
      """)
      db.update("""
          insert into user_dpms (user_dpm_id,create_id,user_id,block,date,dpm_id,points,
              original_suggestion,source,created_at,start_time,end_time)
          values (71,1,60,'EB3','2026-12-23',3,2,2,'MANUAL','2026-12-24 17:00Z','23:00','03:00')
      """)
      val adjusted = action.copy(eventId = 71, proposedPoints = proposal)
      val registered = service().register(50, id, adjusted)
      val snapshot = requireNotNull(registered.snapshot)
      assertThat(snapshot.driver).isEqualTo("Driver B")
      assertThat(snapshot.distinguishingLabel).isEqualTo("Account #60")
      assertThat(snapshot.typeName).isEqualTo("Voluntary Clinic/Road Test Passed")
      assertThat(snapshot.date).isEqualTo("2026-12-23")
      assertThat(snapshot.block).isEqualTo("EB3")
      assertThat(snapshot.points).isEqualTo(2)
      assertThat(snapshot.suggestion).isEqualTo(2)
      assertThat(snapshot.balance).isEqualTo(4)
      assertThatThrownBy { service().register(50, id, adjusted.copy(proposedPoints = 1)) }
          .isInstanceOf(IllegalArgumentException::class.java)
      assertThatThrownBy { service().register(50, id, adjusted.copy(agedOut = true)) }
          .isInstanceOf(IllegalArgumentException::class.java)
      val applied = service().execute(50, id)
      assertThat(applied.outcome).isEqualTo("APPROVED")
      assertThat(applied.finalPoints).isEqualTo(proposal)
      assertThat(applied.balanceAfter).isEqualTo(4 + proposal)
      assertThat(scalar("select points from user_dpms where user_dpm_id=71")).isEqualTo(proposal)
      assertThat(scalar("select original_suggestion from user_dpms where user_dpm_id=71")).isEqualTo(2)
      assertThat(scalar("select adjustment from decision_effects")).isEqualTo(proposal)
      assertThat(scalar("select recorded_points from decision_effects")).isEqualTo(proposal)
      assertThat(scalar("select points from users where id=60")).isEqualTo(4 + proposal)
      db.update("update users set firstname='Renamed' where id=60")
      assertThat(service().outstanding(50).single().snapshot).isEqualTo(snapshot)
      assertThat(service().execute(50, id)).isEqualTo(applied)
      assertThat(scalar("select count(*) from mail_outbox")).isOne()
    }
  }

  @Test
  fun denialKeepsLegacyAmountClosesPendingAndShowsCompetingReviewerTheWinner() {
    db.update("update user_dpms set points=120")
    val deny = action.copy(decision = Decision.DENY, eventRevision = 1)
    service().register(50, id, deny)
    service().register(1, id, action.copy(eventRevision = 1, proposedPoints = -5))
    val applied = service().execute(50, id)
    assertThat(applied.status).isEqualTo(SubmissionStatus.APPLIED)
    assertThat(applied.outcome).isEqualTo("DENIED")
    assertThat(applied.finalPoints).isEqualTo(120)
    assertThat(applied.balanceAfter).isEqualTo(4)
    val lost = service().execute(1, id)
    assertThat(lost.status).isEqualTo(SubmissionStatus.REJECTED)
    assertThat(lost.outcome).isEqualTo("DENIED")
    assertThat(lost.finalPoints).isEqualTo(120)
    assertThat(service().execute(1, id)).isEqualTo(lost)
    assertThat(scalar("select count(*) from user_dpms where not approved and ignored and disposition='DENIED' and points=120")).isOne()
    assertThat(scalar("select count(*) from decision_effects where decision='DENY' and adjustment=0 and recorded_points=120 and actor_id=50")).isOne()
    assertThat(scalar("select points from users where id=60")).isEqualTo(4)
    assertThat(scalar("select revision from users where id=60")).isZero()
    assertThat(scalar("select count(*) from mail_outbox")).isZero()
  }

  @Test
  fun onlyApprovalAcceptsProposalsWithinRange() {
    for (invalid in listOf(action.copy(proposedPoints = 51), action.copy(proposedPoints = -51),
        action.copy(decision = Decision.DENY, proposedPoints = 0))) {
      assertThatThrownBy { service().register(50, id, invalid) }.isInstanceOf(IllegalArgumentException::class.java)
    }
    assertThat(scalar("select count(*) from submission_request_keys")).isZero()
  }

  @Test
  fun noPublicExecutionOfInternalReversals() {
    approve()
    val reversal = action.copy(eventRevision = 1, accountRevision = 1, decision = Decision.REVERSE)
    service().register(1, id, reversal)
    assertThatThrownBy { service().execute(1, id) }.isInstanceOf(AccessDeniedException::class.java)
    assertThat(scalar("select count(*) from decision_effects")).isOne()
  }

  @Test
  fun unavailableAmountsCannotSilentlyBecomeZeroOrBeReplacedWithAProposal() {
    for (table in listOf("user_dpms", "users")) {
      seed()
      db.execute("alter table $table alter column points drop not null")
      try {
        val missingBalance = table == "users"
        db.update("update $table set points=null where " + if (missingBalance) "id=60" else "user_dpm_id=70")
        val current = if (missingBalance) action.copy(accountRevision = 1) else action.copy(eventRevision = 1)
        val snapshot = service().register(50, id, current.copy(proposedPoints = -3)).snapshot!!
        assertThat(if (missingBalance) snapshot.balance else snapshot.points).isNull()
        assertThat(service().execute(50, id).status).isEqualTo(SubmissionStatus.REJECTED)
        assertThat(scalar("select count(*) from decision_effects")).isZero()
        assertThat(scalar("select count(*) from mail_outbox")).isZero()
      } finally {
        db.update("update $table set points=0 where points is null")
        db.execute("alter table $table alter column points set not null")
      }
    }
  }

  @Test
  fun unresolvedVersionOneReceiptCannotClaimTheReviewerSawTheCurrentHistoryWindow() {
    db.update("insert into submission_request_keys values (50, ?)", id)
    db.update("""
        insert into submission_receipts
            (owner_id, request_id, event_id, recipient_id, event_revision, account_revision, decision, registered_at)
        values (50, ?, 70, 60, 0, 0, 'APPROVE', now())
    """, id)
    assertThat(service().outstanding(50).single().snapshot).isNull()
    assertThat(service().execute(50, id).reason).isEqualTo("STALE_REVIEW")
    assertThat(scalar("select count(*) from decision_effects")).isZero()
  }

  @Test
  fun competingIdOnlyRecoversOriginalAndCannotDriftOrOutlivePrivateReceipt() {
    val competingId = UUID.randomUUID()
    val competing = action.copy(proposedPoints = -4)
    val winner = service().register(50, id, action)
    service().register(50, competingId, competing) // Response lost.
    assertThat(service().lookup(50, competingId)).isEqualTo(winner)
    assertThat(service().lookup(1, competingId)).isNull()
    assertThat(service().outstanding(50)).containsExactly(winner)
    assertThatThrownBy { service().execute(50, competingId) }.isInstanceOf(NoSuchElementException::class.java)
    val result = service().execute(50, id)
    assertThat(service().acknowledge(50, competingId)).isFalse()
    assertThat(service().outstanding(50)).containsExactly(result)
    assertThat(service().acknowledge(50, id)).isTrue()
    assertThat(service().register(50, competingId, competing)).isEqualTo(result)
    assertThat(service().lookup(50, competingId)).isEqualTo(result)
    for (changed in listOf(action, competing.copy(proposedPoints = 0), competing.copy(eventId = 71),
        competing.copy(eventRevision = 1), competing.copy(accountRevision = 1), competing.copy(agedOut = true),
        competing.copy(recipientId = 61), action.copy(decision = Decision.DENY))) {
      assertThatThrownBy { service().register(50, competingId, changed) }
          .isInstanceOf(IllegalArgumentException::class.java)
    }
    assertThat(service().outstanding(50)).isEmpty()
    db.update("update users set managerid=1 where id=60")
    assertThatThrownBy { service().lookup(50, competingId) }.isInstanceOf(AccessDeniedException::class.java)
    assertThatThrownBy { service().register(50, competingId, competing) }.isInstanceOf(AccessDeniedException::class.java)
    db.update("delete from user_dpms where user_dpm_id=70")
    assertThat(service().lookup(50, competingId)).isNull()
    assertThat(scalar("select count(*) from decision_redirects")).isZero()
    assertThat(scalar("select count(*) from submission_request_keys")).isEqualTo(2)
    assertThatThrownBy { service().register(50, competingId, competing) }.isInstanceOf(IllegalArgumentException::class.java)
  }
}

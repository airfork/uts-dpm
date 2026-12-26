package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.models.Shift
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile

@Testcontainers
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate", "app.autogen-mock-enabled=true"])
class AutogenRaceTest {
  companion object {
    @Container
    @JvmStatic
    val pg = PostgreSQLContainer<Nothing>("postgres:16-alpine").apply {
      withCopyFileToContainer(
          MountableFile.forHostPath(File("db_scripts").absolutePath), "/docker-entrypoint-initdb.d")
    }

    @DynamicPropertySource
    @JvmStatic
    fun datasource(properties: DynamicPropertyRegistry) {
      properties.add("spring.datasource.url") { pg.jdbcUrl }
      properties.add("spring.datasource.username") { pg.username }
      properties.add("spring.datasource.password") { pg.password }
    }
  }

  @Autowired lateinit var db: JdbcTemplate
  @Autowired lateinit var service: AutogenService
  @MockitoBean lateinit var clock: Clock
  private val day = LocalDate.parse("2026-12-25")
  private val shift = Shift("Y", "Jane", "Doe", "12/25/2026", "12/25/2026", "8:00am", "11:00am",
      "[EB1] { Exact - note }", "14", "[1]", "101", "2001")
  private val jane = BatchPerson(2, "Jane Doe")
  private val john = BatchPerson(3, "John Doe")

  @Autowired lateinit var commands: ReviewedCommands
  @Autowired lateinit var users: UserRepository
  @MockitoBean lateinit var provider: ShiftProvider
  private val kind = ReviewKind.AUTOGEN
  private val noon = Instant.parse("2026-12-25T17:00:00Z")
  private val shifts = listOf(shift, shift.copy(shiftId="102", block="[2]"))
  private val effects = listOf("user_dpms", "auto_submissions", "autogen_days", "autogen_markers",
      "autogen_batches", "employee_links", "autogen_shifts")

  @BeforeEach
  fun clean() {
    db.execute("truncate submission_request_keys, user_dpms, employee_links, auto_submissions, autogen_days cascade")
    whenever(clock.instant()).thenReturn(noon)
    whenever(provider.getAssignedShifts()).thenReturn(shifts)
  }

  private fun actor(id: Int) = UserPrincipal.fromUser(users.findByIdAndEnabledTrue(id)!!)

  private fun register(owner: UserPrincipal, person: BatchPerson = jane): UUID {
    val id = UUID.randomUUID()
    val input = BatchInput(service.current(shifts), listOf(Choice(shift.employeeId, person)))
    assertThat(commands.register(owner, kind, id, input).status).isEqualTo("REGISTERED")
    return id
  }

  private fun count(table: String) = db.queryForObject("select count(*) from $table", Int::class.java)!!

  @Test
  fun queuedBatchRechecksRoleAfterProviderLoadedTheRoster() {
    val owner = actor(3)
    val id = register(owner)
    whenever(provider.getAssignedShifts()).thenAnswer {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
      db.update("delete from user_roles where user_id=3")
      shifts
    }
    assertThrows<AccessDeniedException> { commands.execute(owner, kind, id) }
    effects.forEach { assertThat(count(it)).isZero() }
  }

  @Test
  fun simultaneousWritersSerializeAgainstRosterTransfersAndOnlyOneWins() {
    val first = actor(1)
    val second = actor(2)
    val submissions = listOf(first to register(first), second to register(second, john))
    val barrier = CyclicBarrier(2)
    whenever(provider.getAssignedShifts()).thenAnswer {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
      barrier.await(12, TimeUnit.SECONDS)
      shifts
    }
    val results = Executors.newFixedThreadPool(2).use { pool ->
      // Hold the same lock a roster transfer uses while both writers arrive.
      val attempts = db.dataSource!!.connection.use { writer ->
        writer.autoCommit = false
        try {
          writer.createStatement().use { it.execute("select pg_advisory_xact_lock(11706,1)") }
          val tasks = submissions.map { (actor, id) ->
            pool.submit<ReviewedCommand> { commands.execute(actor, kind, id) }
          }
          await().atMost(8, TimeUnit.SECONDS).until {
            db.queryForObject("""
                select count(*) from pg_locks where locktype='advisory' and not granted
                  and classid=11706 and objid=1
            """, Int::class.java) == 2
          }
          tasks
        } finally {
          writer.rollback()
        }
      }
      attempts.map { it.get(15, TimeUnit.SECONDS) }
    }
    assertThat(results.map { it.status }).containsExactlyInAnyOrder("APPLIED", "REJECTED")
    assertThat(results.single { it.status=="REJECTED" }.reason).isEqualTo("COMPLETE")
    val winner = results.single { it.status=="APPLIED" }
    val recipient = (winner.input as BatchInput).choices.single().person
    assertThat((winner.result as Batch).rows.map { it.person }).containsExactly(recipient, recipient)
    assertThat(service.completed(day)).isEqualTo(winner.result)
    assertThat(db.queryForList("select user_id from user_dpms", Int::class.javaObjectType))
        .containsExactly(recipient.id, recipient.id)
    for (table in effects) {
      val expected = if (table == "user_dpms" || table == "autogen_shifts") 2 else 1
      assertThat(count(table)).describedAs(table).isEqualTo(expected)
    }

    // A previous-day replay must return the original winner without touching the feed.
    whenever(clock.instant()).thenReturn(noon.plusSeconds(86400))
    val (owner, id) = submissions.single { it.second == winner.requestId }
    assertThat(commands.execute(owner, kind, id)).isEqualTo(winner)
  }

  @Test
  fun failedSecondRowRollsBackAndAnIdenticalRetryCompletes() {
    val owner = actor(1)
    val id = register(owner)
    db.execute("alter table user_dpms add constraint test_fail_second check (block <> '[2]')")
    try {
      assertThrows<DataIntegrityViolationException> { commands.execute(owner, kind, id) }
      effects.forEach { assertThat(count(it)).isZero() }
    } finally {
      db.execute("alter table user_dpms drop constraint test_fail_second")
    }
    assertThat(commands.execute(owner, kind, id).status).isEqualTo("APPLIED")
    assertThat(count("user_dpms")).isEqualTo(2)
  }

  @Test
  fun silentlySkippedRowAlsoRollsBackTheEntireBatch() {
    val owner = actor(1)
    val id = register(owner)
    db.execute("""
        create function skip_second() returns trigger language plpgsql as 'begin return null; end';
        create trigger skip_second before insert on user_dpms for each row
          when (new.block = '[2]') execute function skip_second();
    """)
    try {
      assertThrows<IllegalStateException> { commands.execute(owner, kind, id) }
      effects.forEach { assertThat(count(it)).isZero() }
    } finally {
      db.execute("drop function skip_second() cascade")
    }
  }

  @Test
  fun anotherSubmissionWinsEvenWhenTheProviderFails() {
    val owner = actor(1)
    val id = register(owner)
    whenever(provider.getAssignedShifts()).thenAnswer {
      db.execute("insert into auto_submissions(submitted) values ('2026-12-25T18:00:00Z')")
      throw java.io.IOException()
    }
    val rejected = commands.execute(owner, kind, id)
    assertThat(rejected.status).isEqualTo("REJECTED")
    assertThat(rejected.reason).isEqualTo("COMPLETE")
    assertThat(commands.execute(owner, kind, id)).isEqualTo(rejected)
    assertThat(service.completed(day)?.state).isEqualTo("LEGACY")
    assertThat(count("auto_submissions")).isOne()
    for (table in listOf("user_dpms", "employee_links", "autogen_batches"))
      assertThat(count(table)).isZero()
  }

  @Test
  fun passingMidnightMidWriteRollsBackAndClosesTheCommand() {
    val owner = actor(1)
    val id = register(owner)
    var crossed = false
    whenever(clock.instant()).thenAnswer {
      if (!crossed && count("user_dpms") > 0) crossed = true
      if (crossed) noon.plusSeconds(86400) else noon
    }
    val rejected = commands.execute(owner, kind, id)
    assertThat(rejected.status).isEqualTo("REJECTED")
    assertThat(rejected.reason).isEqualTo("DAY_CHANGED")
    effects.forEach { assertThat(count(it)).isZero() }
    assertThat(commands.execute(owner, kind, id)).isEqualTo(rejected)
  }
}

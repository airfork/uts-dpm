package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ReportData
import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import java.io.File
import java.time.Instant
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.transaction.TestTransaction
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile

@Testcontainers
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate"])
@Transactional
class ReportQueryTest {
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
  @Autowired lateinit var users: UserRepository
  @Autowired lateinit var query: ReportQuery

  private val at = Instant.parse("2024-03-02T04:59:59Z")
  private val id = UUID.randomUUID()
  private val balances = ReportFilter("USERS")
  private val events = ReportFilter("DPMS", "CREATED", "ALL")
  private fun owner(user: Int) = UserPrincipal.fromUser(users.findByIdAndEnabledTrue(user)!!)
  private fun capture(filter: ReportFilter, user: Int = 1) = query.capture(owner(user), id, filter, at)

  private fun event(
      record: Int, created: String, day: String = "2024-01-01", user: Int = 1,
      status: String? = null, approved: Boolean = false, ignored: Boolean = false,
  ) {
    db.update("""
        insert into user_dpms (user_dpm_id, create_id, user_id, block, location, date, dpm_id, points,
                                notes, created_at, start_time, end_time, disposition, approved, ignored)
        values (?, 1, ?, '=A1', 'Depot', ?::date, 1, 0, ?, ?::timestamptz, '23:15', '00:30', ?, ?, ?)
    """, record, user, day, " +note $record ", created, status, approved, ignored)
  }

  @Test
  fun easternPresetsAndExpirationUseThePreviewInstant() {
    TestTransaction.end()
    val analyst = owner(3)
    fun preset(range: String) = query.capture(analyst, id, events.copy(range = range), at).preview
    val last30 = preset("LAST_30")
    assertThat(last30.snapshotId).isEqualTo(id)
    assertThat(last30.filter).isEqualTo(events.copy(range = "LAST_30"))
    assertThat(last30.asOf).isEqualTo(at.toString())
    assertThat(last30.expiresAt).isEqualTo("2024-03-02T05:04:59Z")
    assertThat(last30.from).isEqualTo("2024-02-01")
    assertThat(last30.to).isEqualTo("2024-03-01")
    assertThat(last30.filename).isEqualTo("DPMs-all-users-created-2024-02-01_to_2024-03-01.xlsx")
    assertThat(preset("THIS_MONTH").from).isEqualTo("2024-03-01")
    assertThat(preset("LAST_MONTH").from).isEqualTo("2024-02-01")
    assertThat(preset("LAST_MONTH").to).isEqualTo("2024-02-29")
    val all = preset("ALL")
    assertThat(all.from).isNull()
    assertThat(all.to).isNull()
    assertThat(all.filename).isEqualTo("DPMs-all-users-created-all-dates.xlsx")
    assertThat(all.count).isZero()
    assertThat(all.sample).isEmpty()
  }

  @Test
  fun easternMidnightsCoverShortAndLongDaysAndCreatedTiesUseEventId() {
    event(1, "2024-03-10 04:59:59.999999Z")
    event(2, "2024-03-10 05:00Z")
    event(3, "2024-03-10 05:00Z")
    event(4, "2024-03-11 03:59:59.999999Z")
    event(5, "2024-03-11 04:00Z")
    event(6, "2024-11-03 04:00Z")
    event(7, "2024-11-04 04:59:59.999999Z")
    event(8, "2024-11-04 05:00Z")
    fun day(date: String) = capture(ReportFilter("DPMS", "CREATED", "CUSTOM", date, date))
    val spring = day("2024-03-10")
    assertThat(spring.rows.map { it.notes }).containsExactly(" +note 4 ", " +note 3 ", " +note 2 ")
    assertThat(spring.preview.sample.map { it.created }).containsOnly("2024-03-10")
    assertThat(spring.preview.sample.map { it.id }).containsOnly(null)
    assertThat(day("2024-11-03").rows.map { it.notes }).containsExactly(" +note 7 ", " +note 6 ")
  }

  @Test
  fun lateEntriesUseServiceDatesWithoutTimestampConversionAndAllowOneOpenBound() {
    event(1, "2024-12-25 04:00Z", "2024-01-01")
    event(2, "2024-03-10 05:00Z", "2024-01-01")
    event(3, "2024-02-03 05:00Z", "2024-01-02")
    val to = capture(ReportFilter("DPMS", "SERVICE", "CUSTOM", to = "2024-01-01"))
    assertThat(to.rows.map { it.notes }).containsExactly(" +note 2 ", " +note 1 ")
    assertThat(to.preview.sample.map { it.service }).containsOnly("2024-01-01")
    assertThat(to.preview.sample.map { it.created }).containsExactly("2024-03-10", "2024-12-24")
    assertThat(to.preview.filename).isEqualTo("DPMs-all-users-service-start_to_2024-01-01.xlsx")
    val from = capture(ReportFilter("DPMS", "SERVICE", "CUSTOM", from = "2024-01-01"))
    assertThat(from.rows.map { it.notes }).containsExactly(" +note 3 ", " +note 2 ", " +note 1 ")
    assertThat(from.preview.filename).isEqualTo("DPMs-all-users-service-2024-01-01_to_end.xlsx")
  }

  @Test
  fun scopedRowsUseRecordedLabelsAndDisambiguateNamesBeyondTheSample() {
    db.update("update users set managerid=2 where id=2")
    db.update("""
        insert into users (id, managerid, username, password, firstname, lastname)
        values (4, 2, '4@example.invalid', 'x', ' Jane ', 'Doe')
    """)
    val time = "2024-01-01 05:00Z"
    event(1, time, user = 4, ignored = true)
    event(2, time, user = 2, status = "HIDDEN", approved = true, ignored = true)
    event(3, time, user = 2, status = "CLOSED", ignored = true)
    event(4, time, user = 2, status = "REVERSED", approved = true, ignored = true)
    event(5, time, user = 2, status = "DENIED", ignored = true)
    event(6, time, user = 2, status = "APPROVED", approved = true)
    event(7, time, user = 2, status = "PENDING")
    event(8, time, user = 3)
    db.update("update users set firstname='Changed' where id=1")
    db.update("update dpms set name='Changed' where dpm_id=1")
    db.update("update user_dpms set create_id=null")
    val data = capture(events, 2)
    assertThat(data.preview.scope).isEqualTo("MY_DRIVERS")
    assertThat(data.members.keys).containsExactlyInAnyOrder(2, 4)
    assertThat(data.preview.count).isEqualTo(7)
    assertThat(data.preview.sample).hasSize(5)
    assertThat(data.preview.sample.map { it.id }).containsOnly(2)
    assertThat(data.preview.sample.first().name).isEqualTo("Jane Doe")
    assertThat(data.preview.columns).isEqualTo(ReportWorkbook.columns("DPMS"))
    assertThat(data.rows.map { it.status }).containsExactly("Pending", "Approved", "Denied", "Reversed",
        "Closed", "Hidden", "Closed · reason unavailable")
    val row = data.rows.first()
    assertThat(row.submitterId).isEqualTo(1)
    assertThat(row.submitter).isEqualTo("Test Account")
    assertThat(row.type).isEqualTo("Picked Up Block")
    assertThat(row.block).isEqualTo("=A1")
    assertThat(row.start).isEqualTo("2315")
    assertThat(row.end).isEqualTo("0030")
    assertThat(capture(events, 3).rows).hasSize(8)
  }

  @Test
  fun unavailableAmountsAreDistinctFromZeroInBothReports() {
    db.execute("alter table users alter column points drop not null")
    db.execute("alter table user_dpms alter column points drop not null")
    db.update("update users set firstname='Jane', points=null where id=3")
    event(1, "2024-01-01 05:00Z")
    event(2, "2024-01-01 05:00Z")
    db.update("update user_dpms set points=null where user_dpm_id=2")
    val users = capture(balances, 3)
    assertThat(users.rows.map { it.id }).containsExactly(1, 2, 3)
    assertThat(users.rows.map { it.points }).containsExactly(0, 0, null)
    assertThat(users.preview.sample.map { it.id }).containsExactly(null, 2, 3)
    assertThat(users.preview.sample.map { it.points }).containsExactly(0, 0, null)
    assertThat(users.preview.sample.map { it.manager }).containsOnly("Test Account")
    assertThat(users.preview.filename).isEqualTo("User-balances-all-users-2024-03-01_235959-ET.xlsx")
    assertThat(users.preview.columns).isEqualTo(ReportWorkbook.columns("USERS"))
    val dpms = capture(events)
    assertThat(dpms.rows.map { it.points }).containsExactly(null, 0)
    assertThat(dpms.preview.sample.map { it.points }).containsExactly(null, 0)
  }

  @Test
  fun missingLegacyReferencesStayBlankEvenWithALiveCreatorLink() {
    event(1, "2024-01-01 05:00Z")
    db.execute("alter table user_dpms disable trigger preserve_event_facts")
    db.update("update user_dpms set author_id=null, author_name=null")
    db.execute("alter table user_dpms enable trigger preserve_event_facts")
    db.update("update users set managerid=999 where id=1")
    val row = capture(events).rows.single()
    assertThat(row.submitterId).isNull()
    assertThat(row.submitter).isNull()
    assertThat(capture(balances).rows.first().manager).isNull()
  }

  @Test
  fun snapshotAuthorizationTracksOwnerRoleAndEntireRosterEvenWithoutEvents() {
    val manager = owner(2)
    fun snapshot() = query.capture(manager, id, events, at)
    val empty = snapshot()
    db.update("update users set managerid=2 where id=3")
    fun stale(data: ReportData) {
      assertThat(assertThrows<ResponseStatusException> { query.authorize(manager, data) }.statusCode)
          .isEqualTo(HttpStatus.CONFLICT)
    }
    stale(empty)
    val assigned = snapshot()
    db.update("update users set points=12 where id=3")
    event(1, "2024-01-01 05:00Z", user = 3)
    query.authorize(manager, assigned)
    db.update("update users set managerid=1 where id=3")
    db.update("update users set managerid=2 where id=3")
    stale(assigned)
    val beforeRole = snapshot()
    db.update("update user_roles set role_id=1 where user_id=2")
    assertThrows<AccessDeniedException> { snapshot() }
    db.update("update user_roles set role_id=2 where user_id=2")
    stale(beforeRole)
    val beforePassword = snapshot()
    db.update("update users set password='different' where id=2")
    assertThat(assertThrows<ResponseStatusException> { query.authorize(manager, beforePassword) }.statusCode)
        .isEqualTo(HttpStatus.UNAUTHORIZED)
  }

  @Test
  fun preflightCountsNamesAndNotesOnlyWithinTheSelectedScope() {
    db.update("update users set managerid=2 where id=2")
    event(1, "2024-01-01 05:00Z", user = 2)
    event(2, "2024-01-01 05:00Z", user = 3)
    val original = capture(events, 2)
    db.update("update users set lastname=repeat('X', 120) where id=2")
    val renamed = capture(events, 2)
    assertThat(renamed.weight).isGreaterThan(original.weight)
    db.update("update user_dpms set notes=repeat('abc', 6000000) where user_id=3")
    assertThat(capture(events, 2).weight).isEqualTo(renamed.weight)
    assertThat(assertThrows<ResponseStatusException> { capture(events) }.statusCode.value()).isEqualTo(422)
  }
}

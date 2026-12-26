package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.models.Shift
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile
import org.springframework.transaction.annotation.Transactional

@Testcontainers
@Transactional
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate", "app.autogen-mock-enabled=true"])
class AutogenServiceTest {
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

  @BeforeEach
  fun time() {
    whenever(clock.instant()).thenReturn(Instant.parse("2026-12-25T17:00:00Z"))
  }

  private fun reviewed(shifts: List<Shift>) =
      BatchInput(service.current(shifts), listOf(Choice(shift.employeeId, jane)))

  @Test
  fun archivedLegacyMarkerNeverRegeneratesShifts() {
    db.execute("insert into auto_submissions(submitted) values ('2026-12-25T18:00:00Z')")
    db.execute("delete from auto_submissions")
    val batch = service.current(listOf(shift))
    assertThat(batch.state).isEqualTo("LEGACY")
    assertThat(batch.submittedAt).isEqualTo("2026-12-25T18:00:00Z")
    assertThat(batch.rows).isEmpty()
  }

  @Test
  fun excludesEachIneligibleShiftOnceAndKeepsExactNoteAndSignedAmounts() {
    db.update("update dpms set points=0, w2w_color_id=1 where dpm_id=2")
    val shifts = listOf(
        shift.copy(shiftId="103", block="[11]", colorId="9"),
        shift.copy(shiftId="102", block="[2]", colorId="0"),
        shift.copy(shiftId="104", block="Other", colorId="13"),
        shift.copy(shiftId="105", published="N", block="Other", colorId="13"),
        shift.copy(shiftId="106", colorId="13"),
        shift)
    val input = reviewed(shifts)
    assertThat(input.batch.excluded).isEqualTo(Excluded(1, 1, 1))
    assertThat(input.batch.rows.map { it.block }).containsExactly("[1]", "[2]", "[11]")
    assertThat(input.batch.rows.map { it.mapping.points }).containsExactly(1, 0, -10)
    assertThat(service.validate(input, shifts, false)).isNull()
    val result = service.apply(input, 1)
    assertThat(result.rows.map { it.person }).containsOnly(jane)
    assertThat(result.rows.flatMap { it.suggestions }).isEmpty()
    assertThat(result.state).isEqualTo("COMPLETE")
    assertThat(db.queryForObject("""
        select count(*) from user_dpms where disposition='PENDING' and source='AUTOGEN'
        and author_id=1 and create_id=1 and user_id=2 and notes=' Exact - note ' and location='OTR'
        and original_suggestion=points and start_time='08:00' and end_time='11:00'
    """, Int::class.java)).isEqualTo(3)
    db.execute("delete from auto_submissions")
    db.execute("update dpms set name='Renamed' where dpm_id=1")
    assertThat(db.queryForObject("select type_name from user_dpms where dpm_id=1",
        String::class.java)).isEqualTo("Picked Up Block")
    assertThat(service.current(emptyList())).isEqualTo(result)
    assertThat(service.completed(day.plusDays(1))).isNull()
  }

  @Test
  fun rejectsEmptyDisabledOrBrokenBatchesWithoutConsumingTheDay() {
    for (shifts in listOf(emptyList(), listOf(shift, shift), listOf(shift.copy(description="OTR {Oops")),
        listOf(shift.copy(employeeId="")), listOf(shift.copy(shiftId="")))) {
      assertThat(service.validate(reviewed(shifts), shifts, true)).isEqualTo("INVALID")
    }
    db.execute("update w2w_colors set active=false where color_code='14'")
    val shifts = listOf(shift)
    assertThat(service.current(shifts).rows).isEmpty()
    db.execute("update dpms set w2w_color_id=null")
    val disabled = service.current(shifts)
    assertThat(disabled.rows).isEmpty()
    assertThat(disabled.excluded.unmapped).isOne()
    assertThat(disabled.mappings).isEmpty()
    assertThat(service.validate(BatchInput(disabled, emptyList()), shifts, false)).isEqualTo("INVALID")
    assertThat(service.completed(day)).isNull()
  }

  @Test
  fun rechecksDisplayedShiftDetailsAssignmentChoicesAndCatalog() {
    val shifts = listOf(shift)
    val input = reviewed(shifts)
    assertThat(input.batch.rows.single().person).isNull()
    assertThat(input.batch.rows.single().suggestions).containsExactly(jane)
    for (changed in listOf(shift.copy(startTime="8:30am"), shift.copy(employeeId="2002"),
        shift.copy(description="[EB1] { Exact - note}"))) {
      assertThat(service.validate(input, listOf(changed), true)).isEqualTo("STALE")
    }
    for (choices in listOf(emptyList(), input.choices + input.choices, listOf(Choice("bogus", john)))) {
      assertThat(service.validate(input.copy(choices=choices), shifts, true)).isEqualTo("INVALID")
    }
    assertThat(service.validate(input.copy(choices=listOf(Choice("2001", jane.copy(id=3)))), shifts, true))
        .isEqualTo("STALE")
    db.update("update dpms set w2w_color_id=null where dpm_id=1")
    assertThat(service.validate(input, shifts, true)).isEqualTo("STALE")
  }

  @Test
  fun stableLinksSurviveRenamesAndRequireAdminToCorrect() {
    val company = service.current(listOf(shift)).company
    db.update("insert into employee_links(company,employee_id,user_id) values (?, '2001', 3)", company)
    val shifts = listOf(shift, shift.copy(shiftId="102", employeeId="2002"))
    val batch = service.current(shifts)
    assertThat(batch.rows.first { it.employeeId=="2001" }.person).isEqualTo(john)
    assertThat(batch.rows.first { it.employeeId=="2002" }.person).isNull()
    val input = BatchInput(batch, listOf(Choice("2001", jane), Choice("2002", john)))
    assertThat(service.validate(input, shifts, false)).isEqualTo("INVALID")
    assertThat(service.validate(input, shifts, true)).isNull()
    val result = service.apply(input, 1)
    assertThat(result.rows.first { it.employeeId=="2001" }.person).isEqualTo(jane)
    assertThat(db.queryForObject("select user_id from employee_links where employee_id='2001'",
        Int::class.java)).isEqualTo(2)
  }

  @Test
  fun aMovedShiftCannotEarnPointsOnTwoServiceDays() {
    val input = reviewed(listOf(shift))
    db.update("insert into auto_submissions(submitted) values ('2026-12-24T18:00:00Z')")
    db.update("insert into autogen_shifts(company,shift_id,day) values ('other', ?, '2026-12-24')",
        shift.shiftId)
    assertThat(service.validate(input, listOf(shift), false)).isNull()
    service.apply(input, 1)
    db.execute("delete from auto_submissions")
    db.execute("delete from autogen_batches")
    assertThat(db.queryForObject("""
        select count(*) from autogen_shifts where day=? and company=? and shift_id=?
    """, Int::class.java, day, input.batch.company, shift.shiftId)).isOne()

    whenever(clock.instant()).thenReturn(Instant.parse("2026-12-26T17:00:00Z"))
    val moved = listOf(shift.copy(startDate = "12/26/2026", endDate = "12/26/2026"))
    val batch = service.current(moved)
    assertThat(batch.issues + batch.rows.flatMap { it.issues }).isNotEmpty()
    assertThat(service.validate(BatchInput(batch, emptyList()), moved, false)).isEqualTo("INVALID")
    assertThat(service.completed(day.plusDays(1))).isNull()
  }

  @Test
  fun timestampCannotRoundIntoTomorrowsReservation() {
    whenever(clock.instant()).thenReturn(Instant.parse("2026-12-26T04:59:59.999999900Z"))
    val input = reviewed(listOf(shift))
    val result = service.apply(input, 1)
    assertThat(result.submittedAt).isEqualTo("2026-12-26T04:59:59.999999Z")
    assertThat(service.completed(day)).isEqualTo(result)
    assertThat(service.completed(day.plusDays(1))).isNull()
  }
}

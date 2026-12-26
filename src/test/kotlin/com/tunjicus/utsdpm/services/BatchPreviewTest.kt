package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.BatchPerson
import com.tunjicus.utsdpm.models.Shift
import com.tunjicus.utsdpm.paired.PairedServer
import java.time.LocalDate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BatchPreviewTest {
  private val server = PairedServer(port = 0)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val preview get() = server.context.getBean(BatchPreview::class.java)
  private val day = LocalDate.of(2026, 12, 25)
  private val shift = Shift("Y", "Alex", "Kim", "12/25/2026", "12/26/2026", "11:10 PM",
      "2:30am", "OFF - {  note }", "14", "[2]", "s1", "x1")

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()

  private fun isolated(test: () -> Unit) {
    TransactionTemplate(server.context.getBean(PlatformTransactionManager::class.java)).executeWithoutResult {
      it.setRollbackOnly()
      test()
    }
  }

  @Test
  fun labelsStayDistinctAndLinksAreCompanyScoped() = isolated {
    db.update("insert into employee_links(company,employee_id,user_id) values ('other','x1',9)")
    val batch = preview.build(day, listOf(shift))
    val row = batch.rows.single()
    assertThat(batch.issues + row.issues).isEmpty()
    assertThat(row.start).isEqualTo("2310")
    assertThat(row.end).isEqualTo("0230")
    assertThat(row.endDate).isEqualTo("2026-12-26")
    assertThat(row.person).isNull()
    assertThat(row.suggestions).containsExactly(
        BatchPerson(9, "Alex Kim", "Account #9"), BatchPerson(10, "Alex Kim", "Account #10"))
    db.update("insert into employee_links(company,employee_id,user_id) values (?, 'x1',10)", batch.company)
    val linked = preview.build(day, listOf(shift))
    assertThat(linked.rows.single().person).isEqualTo(row.suggestions.last())
    assertThat(linked.rows.single().suggestions).isEmpty()
    assertThat(linked.fingerprint).isNotEqualTo(batch.fingerprint)
  }

  @Test
  fun badRowsStayVisibleWithProblems() {
    for (bad in listOf(shift.copy(startDate="12/24/2026"), shift.copy(endDate="12/25/2026"),
        shift.copy(startTime="junk"), shift.copy(endTime="1:60am"), shift.copy(endTime="0:00pm"),
        shift.copy(description="OFF {invalid"), shift.copy(description="OFF }{"),
        shift.copy(description="OFF {one} {two}"), shift.copy(description="OFF {{nested}}"),
        shift.copy(description="TooLongHere {note}"), shift.copy(block="[12345678901234567890]"))) {
      val row = preview.build(day, listOf(bad)).rows.single()
      assertThat(row.issues).describedAs(bad.toString()).isNotEmpty()
      assertThat(row.description).isEqualTo(bad.description)
    }
  }

  @Test
  fun earlierClaimsAreScopedByCompanyAndBlockOnlyMatchingRows() = isolated {
    db.update("insert into autogen_days(day) values (?)", day.minusDays(1))
    db.update("insert into autogen_shifts(company,shift_id,day) values ('other','s1',?)", day.minusDays(1))
    val shifts = listOf(shift, shift.copy(shiftId = "s2"))
    assertThat(preview.build(day, shifts).rows.flatMap { it.issues }).isEmpty()
    db.update("insert into autogen_shifts(company,shift_id,day) values (?,'s1',?)", preview.company, day.minusDays(1))
    val rows = preview.build(day, shifts).rows
    assertThat(rows.single { it.shiftId == "s1" }.issues).containsExactly("This shift was already submitted.")
    assertThat(rows.single { it.shiftId == "s2" }.issues).isEmpty()
  }

  @Test
  fun duplicateSourceEvenAcrossEligibilityBoundaryIsBlocked() {
    val batch = preview.build(day, listOf(shift, shift.copy(published = "N")))
    assertThat(batch.rows.single().issues).isNotEmpty()
    assertThat(batch.excluded.unpublished).isOne()
  }

  @Test
  fun fingerprintIgnoresFeedOrderButSeesRawChangesAndCatalogRevision() = isolated {
    val rows = listOf(shift.copy(shiftId="s2"), shift, shift.copy(shiftId="s3", block="[123456789123]"))
    val batch = preview.build(day, rows)
    assertThat(batch.rows.map { it.shiftId }).containsExactly("s1", "s2", "s3")
    assertThat(preview.build(day, rows.reversed())).isEqualTo(batch)
    val changed = rows.drop(1) + rows.first().copy(startTime="11:10pm")
    assertThat(preview.build(day, changed).fingerprint).isNotEqualTo(batch.fingerprint)
    db.update("update dpms set points = points where dpm_id=1")
    assertThat(preview.build(day, rows).fingerprint).isNotEqualTo(batch.fingerprint)
  }

  @Test
  fun brokenConfigurationCannotBecomeAnOrdinaryExclusion() = isolated {
    db.update("update dpms set active=false where dpm_id=1")
    val orphan = preview.build(day, listOf(shift))
    assertThat(orphan.issues).isNotEmpty()
    assertThat(orphan.excluded.unmapped).isZero()
    db.update("update dpms set active=true where dpm_id=1")
    db.update("update w2w_colors set color_code='14' where color_code='9'")
    val conflict = preview.build(day, listOf(shift))
    assertThat(conflict.issues).isNotEmpty()
    assertThat(conflict.rows).isEmpty()
    assertThat(conflict.excluded.unmapped).isZero()
  }
}

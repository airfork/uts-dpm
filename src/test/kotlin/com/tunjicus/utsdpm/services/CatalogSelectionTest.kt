package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ApprovalDpmDto
import com.tunjicus.utsdpm.dtos.DpmDetailDto
import com.tunjicus.utsdpm.dtos.HomeDpmDto
import com.tunjicus.utsdpm.dtos.PostDpmDto
import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.repositories.UserDpmRepository
import com.tunjicus.utsdpm.exceptions.DpmNotFoundException
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import java.io.File
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile

@Testcontainers
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate"])
class CatalogSelectionTest {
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
  @Autowired lateinit var transactions: TransactionTemplate
  @Autowired lateinit var catalog: DpmService
  @Autowired lateinit var users: UserRepository
  @Autowired lateinit var events: UserDpmRepository
  @Autowired lateinit var reports: ReportQuery
  @Autowired lateinit var workbook: ReportWorkbook
  @MockitoBean lateinit var auth: AuthService

  @Test
  fun `compatibility views and exports keep the same recorded labels after catalog changes`() {
    val (original, rows) = transactions.execute { tx ->
      tx.setRollbackOnly()
      val original = db.queryForObject("select name from dpms where dpm_id=3", String::class.java)
      db.update("update users set firstname='Original', lastname='Author' where id=1")
      val id = db.queryForObject("""
          insert into user_dpms(create_id,user_id,block,date,dpm_id,points,created_at,start_time,
                                end_time,location,approved,ignored)
          values(1,1,'B17',current_date,3,2,now(),'09:00','10:00','OFF',false,false)
          returning user_dpm_id
          """, Int::class.java)!!
      db.update("update users set firstname='Subsequent' where id=1")
      db.update("update dpms set name='Renamed' where dpm_id=3")
      val event = events.findById(id).orElseThrow()
      assertThat(ApprovalDpmDto.from(event).type).isEqualTo(original)
      assertThat(HomeDpmDto.from(event).type).isEqualTo(original)
      assertThat(DpmDetailDto.from(event).type).isEqualTo(original)
      assertThat(DpmDetailDto.from(event).createdBy).isEqualTo("Original Author")
      val owner = UserPrincipal.fromUser(users.findByIdAndEnabledTrue(1)!!)
      val filter = ReportFilter("DPMS", "CREATED", "ALL")
      original to reports.capture(owner, UUID.randomUUID(), filter, Instant.now()).rows
    }!!
    XSSFWorkbook(workbook.generate("DPMS", rows).inputStream()).use { book ->
      val row = book.getSheetAt(0).getRow(1)
      assertThat(row.getCell(7).stringCellValue).isEqualTo(original).isNotEqualTo("Renamed")
      assertThat(row.getCell(12).stringCellValue).isEqualTo("Original Author")
    }
  }

  @Test
  fun `locked selection refreshes points even if an earlier lookup cached the type`() {
    db.update("insert into dpm_groups(group_name) values ('Relief')")
    db.update("""
        insert into dpms(dpm_group_id, name, points)
        select dpm_group_id, 'Late', 3 from dpm_groups where group_name = 'Relief'
        """)
    transactions.executeWithoutResult {
      val group = catalog.getDpmGroupList().single { it.groupName == "Relief" }
      val type = group.dpms.single()
      db.dataSource!!.connection.use { competing ->
        competing.prepareStatement("update dpms set points = 9 where dpm_id = ?").use {
          it.setInt(1, type.id)
          assertThat(it.executeUpdate()).isEqualTo(1)
        }
      }
      val request = PostDpmDto("Jane Doe", "10", "12/24/2026", type.id, "OFF", "1000", "1100", null)
      assertThat(catalog.lockSelection(request).points).isEqualTo(9)
    }
  }

  @Test
  fun `only the reviewed active pair can commit and both rows remain locked until commit`() {
    whenever(auth.getCurrentUser()).thenReturn(users.findByUsername("test@account.com")!!)
    db.update("insert into dpm_groups(group_name) values ('Day'), ('Night')")
    db.update("""
        insert into dpms(dpm_group_id, name, points)
        select dpm_group_id, 'Coverage', -7 from dpm_groups where group_name in ('Day', 'Night')
        """)
    fun review(name: String): PostDpmDto {
      val group = catalog.getDpmGroupList().single { it.groupName == name }
      val type = group.dpms.single()
      return PostDpmDto("Jane Doe", "10", "12/24/2026", type.id, "OFF", "1000", "1100", null,
          group.id, group.revision, type.revision)
    }
    fun rejected(request: PostDpmDto) {
      assertThrows<DpmNotFoundException> { transactions.executeWithoutResult { catalog.lockSelection(request) } }
    }
    val day = review("Day")
    val night = review("Night")
    assertThrows<IllegalTransactionStateException> { catalog.lockSelection(day) }
    rejected(day.copy(type = night.type))
    rejected(day.copy(groupId = null))
    rejected(day.copy(groupRevision = null))
    rejected(day.copy(typeRevision = null))
    rejected(day.copy(groupId = -1))
    rejected(day.copy(type = -1))

    db.update("update dpm_groups set group_name = 'Morning' where dpm_group_id = ?", day.groupId)
    rejected(day)
    val morning = review("Morning")
    assertThat(morning.groupRevision).isEqualTo(day.groupRevision!! + 1)
    db.update("update dpms set points = 0 where dpm_id = ?", morning.type)
    rejected(morning)
    val revised = review("Morning")
    assertThat(revised.typeRevision).isEqualTo(morning.typeRevision!! + 1)

    transactions.executeWithoutResult {
      assertThat(catalog.lockSelection(revised).points).isEqualTo(0)
      // The event FK alone only takes KEY SHARE. Probe an actual non-key edit on both rows.
      db.dataSource!!.connection.use { competing ->
        for (query in listOf(
            "select 1 from dpm_groups where dpm_group_id = ${revised.groupId} for no key update nowait",
            "select 1 from dpms where dpm_id = ${revised.type} for no key update nowait")) {
          val failure = assertThrows<SQLException> {
            competing.createStatement().use { it.execute(query) }
          }
          assertThat(failure.sqlState).isEqualTo("55P03")
        }
      }
    }
    transactions.executeWithoutResult {
      val selected = catalog.lockSelection(night)
      assertThat(selected.id).isEqualTo(night.type)
      assertThat(selected.points).isEqualTo(-7)
    }
    db.update("update dpms set active = false where dpm_id = ?", revised.type)
    rejected(revised.copy(typeRevision = revised.typeRevision!! + 1))
    rejected(revised.copy(groupId = null, groupRevision = null, typeRevision = null))
    db.update("update dpm_groups set active = false where dpm_group_id = ?", night.groupId)
    rejected(night.copy(groupRevision = night.groupRevision!! + 1))
    assertThat(day.type).isNotEqualTo(night.type)
  }
}

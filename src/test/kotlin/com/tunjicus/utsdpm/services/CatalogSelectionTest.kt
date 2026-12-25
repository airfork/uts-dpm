package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.PostDpmDto
import com.tunjicus.utsdpm.exceptions.DpmNotFoundException
import com.tunjicus.utsdpm.repositories.UserRepository
import java.io.File
import java.sql.SQLException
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
  @Autowired lateinit var submissions: UserDpmService
  @Autowired lateinit var users: UserRepository
  @MockitoBean lateinit var auth: AuthService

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
      assertThrows<DpmNotFoundException> { submissions.newDpm(request) }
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
      submissions.newDpm(revised)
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
    submissions.newDpm(night)
    assertThat(db.queryForList("select original_suggestion from user_dpms order by user_dpm_id", Int::class.java))
        .containsExactly(0, -7)
    db.update("update dpms set active = false where dpm_id = ?", revised.type)
    rejected(revised.copy(typeRevision = revised.typeRevision!! + 1))
    rejected(revised.copy(groupId = null, groupRevision = null, typeRevision = null))
    db.update("update dpm_groups set active = false where dpm_group_id = ?", night.groupId)
    rejected(night.copy(groupRevision = night.groupRevision!! + 1))
    assertThat(db.queryForList("select dpm_id from user_dpms order by user_dpm_id", Int::class.java))
        .containsExactly(day.type, night.type)
    assertThat(db.queryForList("select points from user_dpms order by user_dpm_id", Int::class.java))
        .containsExactly(0, -7)
  }
}

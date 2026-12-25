package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.exceptions.AutoSubmitAlreadyCalledException
import com.tunjicus.utsdpm.models.Shift
import com.tunjicus.utsdpm.repositories.UserRepository
import java.io.File
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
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

@Testcontainers
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate"])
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
  @Autowired lateinit var users: UserRepository
  @MockitoBean lateinit var auth: AuthService
  @MockitoBean lateinit var shifts: ShiftProvider
  @MockitoBean lateinit var clock: Clock

  @Test
  fun `simultaneous submissions return one conflict and roll back the losing batch`() {
    db.update("""
        insert into users (managerid, username, password, firstname, lastname)
        values (1, 'ray@example.invalid', 'x', 'Ray', 'Test')
    """)
    whenever(auth.getCurrentUser()).thenReturn(users.findByUsername("test@account.com")!!)
    val noon = Instant.parse("2026-12-25T17:00:00Z")
    whenever(clock.instant()).thenReturn(noon)
    whenever(clock.withZone(TimeService.ZONE_ID)).thenReturn(Clock.fixed(noon, TimeService.ZONE_ID))

    // Both transactions must have observed an unreserved day before either inserts.
    val barrier = CyclicBarrier(2)
    whenever(shifts.getAssignedShifts()).thenAnswer {
      barrier.await(10, TimeUnit.SECONDS)
      listOf(Shift("Y", "Ray", "Test", "12/25/2026", "12/25/2026", "8:00am", "11:00am",
          "[EB1] {Paired shift}", "14", "[EB1]"))
    }
    val outcomes = Executors.newFixedThreadPool(2).use { pool ->
      List(2) { pool.submit<Throwable?> { runCatching { service.autoSubmit() }.exceptionOrNull() } }
          .map { it.get(15, TimeUnit.SECONDS) }
    }
    assertThat(outcomes.count { it == null }).isOne()
    assertThat(outcomes.filterNotNull().single()).isInstanceOf(AutoSubmitAlreadyCalledException::class.java)
    for (table in listOf("user_dpms", "auto_submissions", "autogen_days", "autogen_markers")) {
      assertThat(db.queryForObject("select count(*) from $table", Int::class.java)).isOne()
    }
  }
}

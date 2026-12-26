package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.LoginDto
import jakarta.persistence.EntityManager
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.transaction.TestTransaction
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.annotation.Transactional
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile

@Testcontainers
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate"])
@AutoConfigureMockMvc
@Transactional
class WorkflowReadServiceTest {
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

  @TestConfiguration
  class TestTime {
    // 10:30 Eastern in December is 14:30 UTC in June, independent of the clock's default zone.
    @Bean @Primary
    fun clock(): Clock = Clock.fixed(Instant.parse("2026-12-25T15:30:00Z"), ZoneOffset.UTC)
  }

  @Autowired lateinit var db: JdbcTemplate
  @Autowired lateinit var auth: AuthService
  @Autowired lateinit var mvc: MockMvc
  @Autowired lateinit var mapper: ObjectMapper
  @Autowired lateinit var entities: EntityManager

  @BeforeEach
  fun fixtures() {
    db.update("""
        insert into users (id, managerid, username, password, firstname, lastname, changed, points)
        select n, m, n || '@example.invalid', password, 'Alex', 'Kim', true, 7
        from users cross join (values (9, 2), (10, 1)) seed(n, m) where id=1
    """)
    db.update("""
        insert into user_dpms (user_dpm_id, user_id, create_id, dpm_id, block, date,
            start_time, end_time, notes, points, created_at, approved, ignored, disposition,
            source, original_suggestion)
        select n, owner_id, 1, 1, 'Long Block', date '2025-03-01', '23:15', '00:30', 'note',
               120, timestamptz '2026-06-25 14:30:00Z' + age * interval '1 second',
               approved, hidden, disposition, source, suggestion
        from (values
            (12, 9,   0, false, false, null,       null,      null),
            (11, 9,   0, false, false, 'PENDING',  'AUTOGEN', 0),
            (13, 9,  -1, false, false, null,       null,      null),
            (14, 10,  0, false, false, null,       null,      null),
            (15, 9,   0, true,  false, null,       null,      null),
            (16, 9,  -1, true,  false, null,       null,      null),
            (17, 9,   1, true,  true,  null,       null,      null),
            (18, 10,  1, true,  false, null,       null,      null),
            (19, 9,   0, true,  false, 'APPROVED', 'MANUAL',  -3),
            (20, 9,   0, false, true,  'DENIED',   null,      null),
            (21, 9,   1, true,  false, 'APPROVED', 'MANUAL',  -3),
            (22, 9,   0, false, false, 'CLOSED',   null,      null),
            (23, 9,   0, true,  false, 'REVERSED', null,      null)
        ) seed(n, owner_id, age, approved, hidden, disposition, source, suggestion)
    """)
    db.update("update users set firstname='Updated' where id=1")
    db.update("update dpms set name='Updated' where dpm_id=1")
    db.update("update dpm_groups set group_name='Updated' where dpm_group_id=1")
  }

  private fun token(email: String) = auth.authenticateUser(LoginDto(email, "testAccount")).token

  private fun request(path: String, token: String) =
      mvc.perform(get("/api/dpms/$path").header("Authorization", "Bearer $token"))

  private fun read(path: String, token: String) = mapper.readTree(
      request(path, token).andExpect(status().isOk).andReturn().response.contentAsString)

  @Test
  fun `each authenticated read opens its own snapshot without an outer transaction`() {
    TestTransaction.end() // roll back the fixtures, leaving only clean-install accounts
    val admin = token("test@account.com")
    for (path in listOf("queue", "history", "balance")) {
      mvc.perform(get("/api/dpms/$path")).andExpect(status().isUnauthorized)
      val response = read(path, admin)
      if (path == "balance") assertThat(response["points"].asInt(-1)).isZero()
      else assertThat(response["rows"].size()).isZero()
    }
  }

  @Test
  fun `manager scope follows assignment and role even with an earlier token`() {
    val manager = token("jane@doe.com")
    val queue = read("queue", manager)
    assertThat(queue["now"].asText()).isEqualTo("2026-12-25T15:30:00Z")
    val rows = queue["rows"]
    assertThat(rows.map { it["id"].asInt() }).containsExactly(13, 11, 12)
    assertThat(rows.map { it["agedOut"].asBoolean() }).containsExactly(true, false, false)
    assertThat(rows.all { it["assignedToMe"].asBoolean() }).isTrue()
    assertThat(rows[1]["source"].asText()).isEqualTo("AUTOGEN")
    assertThat(rows[1]["suggestion"].asInt(-1)).isZero()
    assertThat(rows[2].hasNonNull("source")).isFalse()
    assertThat(rows[2].hasNonNull("suggestion")).isFalse()
    assertThat(rows[2]["points"].asInt()).isEqualTo(120)
    assertThat(rows[2]["balance"].asInt()).isEqualTo(7)
    assertThat(rows[2]["distinguishingLabel"].asText()).isEqualTo("Account #9")
    assertThat(rows.toString()).doesNotContain("@")
    db.update("update users set managerid=1 where id=9")
    assertThat(read("queue", manager)["rows"].size()).isZero()
    db.update("delete from user_roles where user_id=2")
    entities.clear()
    request("queue", manager).andExpect(status().isForbidden)
  }

  @Test
  fun `admin sees every pending row with current recipient and event revisions`() {
    db.update("update users set points=0 where id=9")
    db.update("update user_dpms set points=0 where user_dpm_id=13")
    val rows = read("queue", token("test@account.com"))["rows"]
    assertThat(rows.map { it["id"].asInt() }).containsExactly(13, 11, 12, 14)
    assertThat(rows.map { it["assignedToMe"].asBoolean() }).containsExactly(false, false, false, true)
    assertThat(rows[0]["accountRevision"].asInt()).isEqualTo(1)
    assertThat(rows[0]["eventRevision"].asInt()).isEqualTo(1)
    assertThat(rows[0]["balance"].asInt(-1)).isZero()
    assertThat(rows[0]["points"].asInt(-1)).isZero()
    assertThat(rows[3]["distinguishingLabel"].asText()).isEqualTo("Account #10")
  }

  @Test
  fun `missing legacy amounts remain unknown instead of appearing as zero`() {
    // Reproduce a nullable legacy import within this rolled-back test transaction only.
    db.execute("alter table user_dpms alter column points drop not null")
    db.execute("alter table users alter column points drop not null")
    db.update("update user_dpms set points=null where user_dpm_id=13")
    db.update("update users set points=null where id=9")
    val rows = read("queue", token("jane@doe.com"))["rows"]
    assertThat(rows[0]["id"].asInt()).isEqualTo(13)
    assertThat(rows[0].hasNonNull("points")).isFalse()
    assertThat(rows[0].hasNonNull("balance")).isFalse()
  }

  @Test
  fun `history is personal and inclusive by entry instant even for late shifts`() {
    val driver = token("9@example.invalid")
    request("queue", driver).andExpect(status().isForbidden)
    val history = read("history?recipientId=10", driver)
    assertThat(history["cutoff"].asText()).isEqualTo("2026-06-25T14:30:00Z")
    val rows = history["rows"]
    assertThat(rows.map { it["id"].asInt() }).containsExactly(21, 19, 15)
    val row = rows[1]
    assertThat(row["date"].asText()).isEqualTo("2025-03-01")
    assertThat(row["createdAt"].asText()).isEqualTo("2026-06-25T14:30:00Z")
    assertThat(row["typeName"].asText()).isEqualTo("Picked Up Block")
    assertThat(row["groupName"].asText()).isEqualTo("Type G")
    assertThat(row["authorName"].asText()).isEqualTo("Test Account")
    assertThat(row["source"].asText()).isEqualTo("MANUAL")
    assertThat(row["points"].asInt()).isEqualTo(120)
    assertThat(row["startTime"].asText()).isEqualTo("2315")
    assertThat(row["endTime"].asText()).isEqualTo("0030")
    assertThat(row["block"].asText()).isEqualTo("Long Block")
    assertThat(row["notes"].asText()).isEqualTo("note")
    assertThat(read("history", token("test@account.com"))["rows"].size()).isZero()
  }

  @Test
  fun `balance reads stored points and only the assigned contact independently of history`() {
    val driver = token("9@example.invalid")
    val result = read("balance?recipientId=10", driver)
    assertThat(result["points"].asInt()).isEqualTo(7)
    assertThat(result["managerName"].asText()).isEqualTo("Jane Doe")
    assertThat(result["managerEmail"].asText()).isEqualTo("jane@doe.com")
    db.update("update users set enabled=false where id=2")
    assertThat(read("balance", driver).hasNonNull("managerEmail")).isFalse()
  }
}

package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.LoginDto
import java.io.File
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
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
class RosterReadServiceTest {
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
  @Autowired lateinit var auth: AuthService
  @Autowired lateinit var mvc: MockMvc
  @Autowired lateinit var mapper: ObjectMapper

  @BeforeEach
  fun fixtures() {
    db.update("""
        insert into users (id, managerid, username, password, firstname, lastname, changed, points)
        select n, m, n || '@example.invalid', password, first_name, last_name, n <> 11, 7
        from users cross join (values
            (8, 8, 'Next', 'Manager'), (9, 2, 'Alex', 'Kim'), (10, 2, 'alex', 'Kim'),
            (11, 2, '  Lee ', ''), (12, 8, 'Other', 'Person'), (13, 1, 'Sue', 'Smith')
        ) seed(n, m, first_name, last_name) where id=1
    """)
    db.update("insert into user_roles values (8, 2), (10, 4), (13, 2)")
    db.update("update users set enabled=false where id=13")
    db.update("""
        insert into user_dpms (user_dpm_id, user_id, create_id, dpm_id, block, date, location,
            start_time, end_time, notes, points, created_at, approved, ignored, disposition,
            source, original_suggestion)
        select n, recipient, 1, 1, 'Long Block', date '2019-03-01', 'Depot',
               '23:15', '00:30', 'note', 120, timestamptz '2020-01-01 12:00Z' + age * interval '1 day',
               approved, hidden, disposition, source, suggestion
        from (values
            (11, 9, 1, false, false, null,       null,      null),
            (12, 9, 0, false, false, 'PENDING',  'AUTOGEN', 0),
            (13, 9, 0, true,  false, null,       null,      null),
            (14, 9, 0, true,  true,  null,       null,      null),
            (15, 9, 0, false, true,  null,       null,      null),
            (16, 9, 0, false, true,  'DENIED',   null,      null),
            (17, 9, 0, false, false, 'CLOSED',   null,      null),
            (18, 9, 0, true,  true,  'REVERSED', 'MANUAL',  -3),
            (19, 9, 0, true,  false, 'APPROVED', 'MANUAL',  2),
            (20,12, 1, false, false, null,       null,      null)
        ) seed(n, recipient, age, approved, hidden, disposition, source, suggestion)
    """)
  }

  private fun token(email: String) = auth.authenticateUser(LoginDto(email, "testAccount")).token

  private fun request(token: String, path: String = "") =
      mvc.perform(get("/api/roster$path").header("Authorization", "Bearer $token"))

  private fun read(token: String, path: String = "") = mapper.readTree(
      request(token, path).andExpect(status().isOk).andReturn().response.contentAsString)

  @Test
  fun `only verified reviewers can read either endpoint`() {
    TestTransaction.end() // Exercise real read transactions using the clean-install accounts.
    val manager = token("jane@doe.com")
    val analyst = token("john@doe.com")
    for (path in listOf("", "/1/history")) {
      mvc.perform(get("/api/roster$path")).andExpect(status().isUnauthorized)
      request(analyst, path).andExpect(status().isForbidden)
    }
    assertThat(read(manager)["rows"].size()).isZero()
    request(manager, "/1/history").andExpect(status().isNotFound)
    assertThat(read(token("test@account.com"), "/1/history")["rows"].size()).isZero()
  }

  @Test
  fun `driver and supervisor cannot open the directory or their own staff history`() {
    for (id in listOf(9, 10)) {
      val caller = token("$id@example.invalid")
      request(caller).andExpect(status().isForbidden)
      request(caller, "/$id/history").andExpect(status().isForbidden)
    }
  }

  @Test
  fun `stale authenticated principals are rejected inside the read transaction`() {
    // Simulate revocation between JWT verification and the controller dispatch.
    token("jane@doe.com")
    val stalePassword = authentication(SecurityContextHolder.getContext().authentication!!)
    token("test@account.com")
    val staleRole = authentication(SecurityContextHolder.getContext().authentication!!)
    db.update("update users set password=repeat('x', 60) where id=2")
    db.update("delete from user_roles where user_id=1")
    for (stale in listOf(stalePassword, staleRole)) {
      for (path in listOf("", "/9/history")) {
        mvc.perform(get("/api/roster$path").with(stale)).andExpect(status().isForbidden)
      }
    }
  }

  @Test
  fun `unknown legacy amounts stay null`() {
    db.execute("alter table user_dpms alter column points drop not null")
    db.execute("alter table users alter column points drop not null")
    db.update("update user_dpms set points=null where user_dpm_id=11")
    db.update("update users set points=null where id=9")
    val history = read(token("jane@doe.com"), "/9/history")
    assertThat(history["person"]["points"].isNull).isTrue()
    assertThat(history["rows"][0]["points"].isNull).isTrue()
    assertThat(history["rows"][0]["applied"].isNull).isTrue()
  }

  @Test
  fun `both manager reads follow current assignments including staff and never send admin fields`() {
    val first = token("jane@doe.com")
    val second = token("8@example.invalid")
    val rows = read(first, "?managerId=8")["rows"].associateBy { it["id"].asInt() }
    assertThat(rows.keys).containsExactlyInAnyOrder(9, 10, 11)
    assertThat(rows.getValue(11)["name"].asText()).isEqualTo("Lee")
    assertThat(rows.getValue(11).has("distinguishingLabel")).isFalse()
    assertThat(rows.getValue(10)["role"].asText()).isEqualTo("Supervisor")
    assertThat(rows.getValue(10)["distinguishingLabel"].asText()).isEqualTo("Account #10")
    val person = rows.getValue(9)
    assertThat(person["distinguishingLabel"].asText()).isEqualTo("Account #9")
    assertThat(person["pending"].asInt()).isEqualTo(2)
    assertThat(person["assignedToMe"].asBoolean()).isTrue()
    for (row in rows.values) {
      assertThat(row.fieldNames().asSequence().toList()).doesNotContain(
          "email", "username", "password", "credentialRevision", "eligible", "revision")
    }
    assertThat(read(first, "/9/history")["person"]).isEqualTo(person)
    request(first, "/12/history").andExpect(status().isNotFound)
    request(first, "/999/history").andExpect(status().isNotFound)
    request(second, "/9/history").andExpect(status().isNotFound)
    db.update("update users set managerid=8 where id=9")
    request(first, "/9/history").andExpect(status().isNotFound)
    assertThat(read(first)["rows"].map { it["id"].asInt() }).doesNotContain(9)
    assertThat(read(second)["rows"].map { it["id"].asInt() }).containsExactlyInAnyOrder(8, 9, 12)
    val transferred = read(second, "/9/history")
    assertThat(transferred["rows"].size()).isEqualTo(9)
    assertThat(transferred["person"].path("distinguishingLabel").asText()).isEqualTo("Account #9")
    request(second, "/10/history").andExpect(status().isNotFound)
  }

  @Test
  fun `admin reads all accounts with assignment eligibility and current revisions`() {
    val admin = token("test@account.com")
    val rows = read(admin)["rows"].associateBy { it["id"].asInt() }
    assertThat(rows.keys).containsExactlyInAnyOrder(1, 2, 3, 8, 9, 10, 11, 12, 13)
    assertThat(rows.filterValues { it["eligible"].asBoolean() }.keys).containsExactlyInAnyOrder(1, 2, 8)
    assertThat(rows.getValue(3)["fullTime"].asBoolean()).isTrue()
    assertThat(rows.getValue(1)["assignedToMe"].asBoolean()).isTrue()
    val person = rows.getValue(9)
    assertThat(person["name"].asText()).isEqualTo("Alex Kim")
    assertThat(person["role"].asText()).isEqualTo("Driver")
    assertThat(person["managerId"].asInt()).isEqualTo(2)
    assertThat(person["email"].asText()).isEqualTo("9@example.invalid")
    assertThat(person["revision"].asLong(-1)).isZero()
    assertThat(person["points"].asInt()).isEqualTo(7)
    assertThat(person["assignedToMe"].asBoolean()).isFalse()
    db.update("update users set points=0 where id=9")
    val updated = read(admin, "/9/history")["person"]
    assertThat(updated["revision"].asLong()).isEqualTo(1)
    assertThat(updated["points"].asInt(-1)).isZero()
    request(admin, "/999/history").andExpect(status().isNotFound)
  }

  @Test
  fun historyShowsOnlyRecordedClosureFactsAndKeepsRevisionsAdminOnly() {
    val admin = token("test@account.com")
    val manager = token("jane@doe.com")
    fun rows(bearer: String) = read(bearer, "/9/history")["rows"].associateBy { it["id"].asInt() }
    assertThat(rows(admin).getValue(19).path("revision").asLong(-1)).isZero()
    db.update("""
        update user_dpms set disposition='CLOSED', ignored=true,
               closed_by=1, closed_at='2026-12-25 12:00:00-05' where user_dpm_id=11
    """)
    db.update("""
        update user_dpms set disposition='HIDDEN', ignored=true,
               reset_by=1, reset_at='2026-12-25 12:00:00-05' where user_dpm_id=13
    """)
    for (caller in listOf(admin, manager)) {
      val history = rows(caller)
      assertThat(history.getValue(13).path("reset").path("actorId").asInt()).isEqualTo(1)
      assertThat(history.getValue(13).path("authorId").asInt()).isEqualTo(1)
      assertThat(history.getValue(14).has("reset")).isFalse()
      val closed = history.getValue(11)
      assertThat(closed["status"].asText()).isEqualTo("Closed")
      assertThat(closed["closure"]["actorId"].asInt()).isEqualTo(1)
      assertThat(closed["closure"]["occurredAt"].asText()).isEqualTo("2026-12-25T17:00:00Z")
      assertThat(history.getValue(17).has("closure")).isFalse()
      if (caller == admin) assertThat(closed["revision"].asLong()).isEqualTo(1)
      else assertThat(history.values.any { it.has("revision") }).isFalse()
    }
  }

  @Test
  fun `history preserves old labels flags and separate effects for the selected recipient`() {
    db.update("""
        insert into decision_effects (actor_id, request_id, recipient_id, event_id, decision,
             decided_at, recorded_points, balance_before, adjustment, balance_after)
        select actor, gen_random_uuid(), recipient, event, decision,
               timestamptz '2020-01-02 00:00Z' + age * interval '1 day', 120, 0, amount, amount
        from (values (22, 9, 18, 'REVERSE', 1, -120), (21, 9, 18, 'APPROVE', 0, 120),
                     (21, 9, 16, 'DENY', 0, 0), (21, 9, 19, 'APPROVE', 0, 120),
                     (99, 12, 13, 'APPROVE', 0, 120))
             seed(actor, recipient, event, decision, age, amount)
    """)
    db.update("update users set firstname='Updated' where id=1")
    db.update("update dpms set name='Updated' where dpm_id=1")
    db.update("update dpm_groups set group_name='Updated' where dpm_group_id=1")
    val rows = read(token("jane@doe.com"), "/9/history")["rows"]
    assertThat(rows.map { it["id"].asInt() }).containsExactly(11, 19, 18, 17, 16, 15, 14, 13, 12)
    assertThat(rows.map { it["status"].asText() }).containsExactly("Pending", "Approved",
        "Reversed", "Closed", "Denied", "Closed · reason unavailable", "Hidden", "Approved", "Pending")
    assertThat(rows.map { it["applied"].numberValue()?.toInt() })
        .containsExactly(null, 120, 120, null, 0, null, null, null, null)
    assertThat(rows[7]["decisions"].size()).isZero()
    assertThat(rows[7].has("suggestion")).isFalse()
    assertThat(rows[7].has("source")).isFalse()
    assertThat(rows[8]["suggestion"].asInt(-1)).isZero()
    val row = rows[2]
    assertThat(row["date"].asText()).isEqualTo("2019-03-01")
    assertThat(row["createdAt"].asText()).isEqualTo("2020-01-01T12:00:00Z")
    assertThat(row["typeName"].asText()).isEqualTo("Picked Up Block")
    assertThat(row["groupName"].asText()).isEqualTo("Type G")
    assertThat(row["authorName"].asText()).isEqualTo("Test Account")
    assertThat(row["source"].asText()).isEqualTo("MANUAL")
    assertThat(row["points"].asInt()).isEqualTo(120)
    assertThat(row["suggestion"].asInt()).isEqualTo(-3)
    assertThat(row["startTime"].asText()).isEqualTo("2315")
    assertThat(row["endTime"].asText()).isEqualTo("0030")
    assertThat(row["block"].asText()).isEqualTo("Long Block")
    assertThat(row["location"].asText()).isEqualTo("Depot")
    assertThat(row["notes"].asText()).isEqualTo("note")
    assertThat(row["decisions"]).isEqualTo(mapper.readTree("""
        [{"actorId":21,"decision":"APPROVE","decidedAt":"2020-01-02T00:00:00Z","adjustment":120},
         {"actorId":22,"decision":"REVERSE","decidedAt":"2020-01-03T00:00:00Z","adjustment":-120}]
    """))
  }
}

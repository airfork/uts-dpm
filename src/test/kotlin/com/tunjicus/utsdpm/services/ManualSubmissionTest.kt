package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.JwtProvider
import com.tunjicus.utsdpm.security.UserPrincipal
import java.io.File
import java.sql.SQLException
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.dao.IncorrectResultSizeDataAccessException
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate", "app.autogen-mock-enabled=true"])
class ManualSubmissionTest {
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
  @Autowired lateinit var mvc: MockMvc
  @Autowired lateinit var mapper: ObjectMapper
  @Autowired lateinit var jwt: JwtProvider
  @Autowired lateinit var users: UserRepository

  private val id = UUID.randomUUID()
  private val path = "/api/dpms/manual"
  private val input = mapOf(
      "recipientId" to 10, "groupId" to 70, "groupRevision" to 0, "typeId" to 80,
      "typeRevision" to 0, "date" to "2026-12-24", "block" to "EB2", "location" to "OFF",
      "startTime" to "2315", "endTime" to "0015", "notes" to " Driver sees this ")
  private val first = mapOf("override" to false)
  private val override = mapOf("override" to true)
  private lateinit var staff: String

  private fun token(owner: Int): String {
    val principal = UserPrincipal.fromUser(users.findByIdAndEnabledTrue(owner)!!)
    return "Bearer " + jwt.generateToken(
        UsernamePasswordAuthenticationToken(principal, null, principal.authorities))
  }

  @BeforeEach
  fun seed() {
    db.execute("truncate submission_request_keys, user_dpms cascade")
    db.update("delete from users where id in (7,9,10)")
    db.update("""
        insert into users (id,managerid,username,password,firstname,lastname,changed,points)
        values (7,1,'staff@example.invalid','x','Sid','Morris',true,0),
               (9,2,'alex.a@example.invalid','x','Alex','Kim',true,1),
               (10,1,'alex.b@example.invalid','x','Alex','Kim',false,4)
    """)
    db.update("insert into user_roles values (7,4)")
    db.update("delete from dpms where dpm_id=80")
    db.update("delete from dpm_groups where dpm_group_id=70")
    db.update("insert into dpm_groups (dpm_group_id,group_name) values (70,'Night')")
    db.update("insert into dpms (dpm_id,dpm_group_id,name,points) values (80,70,'Late',-1)")
    staff = token(7)
  }

  private fun request(route: String, body: Any? = null, auth: String = staff, expected: Int = 200) =
      mvc.perform((if ('/' in route) post("$path/$route") else get("$path/$route"))
          .header("Authorization", auth).also {
            if (body != null) it.contentType(APPLICATION_JSON).content(mapper.writeValueAsBytes(body))
          })
          .andExpect(status().`is`(expected)).andReturn().response.contentAsString
          .let { mapper.readTree(it) }

  private fun scalar(sql: String) = db.queryForObject(sql, Int::class.java)

  @Test
  fun frozenRegistrationSurvivesLostRepliesAndCommitsOnlyForSelectedAlex() {
    val registered = request("$id/register", input)
    assertThat(registered["status"].asText()).isEqualTo("REGISTERED")
    assertThat(registered["input"]).isEqualTo(mapper.valueToTree(input))
    assertThat(registered["driver"].asText()).isEqualTo("Alex Kim")
    assertThat(registered["distinguishingLabel"].asText()).isEqualTo("Account #10")
    assertThat(registered["suggestion"].asInt()).isEqualTo(-1)
    assertThat(registered["typeName"].asText()).isEqualTo("Late")
    assertThat(registered["groupName"].asText()).isEqualTo("Night")
    assertThat(request("outstanding").single()).isEqualTo(registered)
    assertThat(scalar("select count(*) from user_dpms")).isZero()
    request("$id/acknowledge", expected = 409)

    val applied = request("$id/execute", first)
    assertThat(applied["status"].asText()).isEqualTo("APPLIED")
    assertThat(request("outstanding").single()).isEqualTo(applied)
    db.update("update dpms set name='Renamed', points=-4 where dpm_id=80")
    db.update("update users set firstname='Renamed' where id in (7,10)")
    assertThat(request("$id/register", input)).isEqualTo(applied)
    assertThat(request("$id/execute", first)).isEqualTo(applied)
    assertThat(request("$id/cancel")).isEqualTo(applied)
    assertThat(request("$id")).isEqualTo(applied)
    request("$id/register", input + ("notes" to "changed"), expected = 409)
    request("$id/acknowledge", input, expected = 400)
    repeat(2) { request("$id/acknowledge", expected = 204) }
    assertThat(request("outstanding").size()).isZero()
    assertThat(scalar("""
        select user_dpm_id from user_dpms
        where user_id=10 and author_id=7 and author_name='Sid Morris' and source='MANUAL'
          and not approved and not ignored and disposition='PENDING'
          and date='2026-12-24' and start_time='23:15' and end_time='00:15'
          and block='EB2' and location='OFF' and notes=' Driver sees this '
          and points=-1 and original_suggestion=-1 and type_name='Late' and group_name='Night'
    """)).isEqualTo(applied["eventId"].asInt())
    assertThat(scalar("select points from users where id=10")).isEqualTo(4)
    assertThat(scalar("select count(*) from mail_outbox")).isZero()
  }

  @Test
  fun rejectMissingIdsCoercionAndInvalidShiftBeforeRegistration() {
    for (bad in listOf(
        input - "recipientId" + ("driver" to "Alex Kim"), input - "typeRevision", input - "groupRevision",
        input + ("recipientId" to 10.5), input + ("typeId" to "80"), input + ("date" to "2026-02-29"),
        input + ("block" to "  "), input + ("block" to "123456"), input + ("location" to "123456"),
        input + ("startTime" to "2400"), input + ("endTime" to "0160"), input + ("notes" to "x".repeat(251)))) {
      request("$id/register", bad, expected = 400)
    }
    assertThat(request("outstanding").size()).isZero()
    request("$id/register", input)
    request("$id/execute", mapOf("override" to "false"), expected = 400)
    request("$id/execute", first + ("notes" to "swap"), expected = 400)
    request("$id/cancel", input, expected = 400)
    request("$id/execute", override, expected = 409)
    assertThat(scalar("select count(*) from user_dpms")).isZero()
  }

  @Test
  fun staleSelectionIsRejectedPermanentlyEvenIfDelayedCopyBecomesValid() {
    val stale = input + ("typeRevision" to 1)
    val rejection = request("$id/register", stale)
    assertThat(rejection["status"].asText()).isEqualTo("REJECTED")
    assertThat(rejection["reason"].asText()).isEqualTo("STALE_TYPE")
    db.update("update dpms set points=0 where dpm_id=80")
    assertThat(request("$id/register", stale)).isEqualTo(rejection)
    assertThat(request("$id/execute", first)).isEqualTo(rejection)
    val fresh = UUID.randomUUID()
    assertThat(request("$fresh/register", stale)["suggestion"].asInt()).isZero()
    db.update("update dpm_groups set active=false where dpm_group_id=70")
    assertThat(request("$fresh/execute", first)["reason"].asText()).isEqualTo("STALE_TYPE")
    assertThat(request("${UUID.randomUUID()}/register", input + ("recipientId" to 777))["reason"].asText())
        .isEqualTo("UNAVAILABLE_RECIPIENT")
    assertThat(scalar("select count(*) from user_dpms")).isZero()
  }

  @Test
  fun staffMembershipAndOwnershipAreCheckedOnEveryRoute() {
    request("$id/register", input)
    val other = token(2)
    request("$id", auth = other, expected = 404)
    request("$id/execute", first, other, 404)
    assertThat(request("outstanding", auth = other).size()).isZero()
    db.update("delete from user_roles where user_id=7")
    request("$id", expected = 403)
    request("outstanding", expected = 403)
    request("$id/execute", first, expected = 403)
    request("$id/cancel", expected = 403)
    request("$id/acknowledge", expected = 403)
    request("$id/register", input, expected = 403)
    db.update("insert into user_roles values (7,3)")
    assertThat(request("$id/execute", first)["status"].asText()).isEqualTo("APPLIED")
    db.update("update user_dpms set create_id=1")
    db.update("delete from users where id=7")
    request("$id", expected = 401)
    assertThat(scalar("select count(*) from submission_request_keys")).isZero()
    assertThat(scalar("select author_id from user_dpms")).isEqualTo(7)
  }

  @Test
  fun privateCleanupRetainsRequestReservation() {
    request("$id/register", input)
    request("$id/execute", first)
    db.update("delete from user_dpms")
    request("$id", expected = 404)
    request("$id/register", input, expected = 409)
    val other = UUID.randomUUID()
    request("$other/register", input)
    db.update("delete from users where id=10")
    request("$other/execute", first, expected = 404)
    request("$other/register", input + ("recipientId" to 9), expected = 409)
    assertThat(request("outstanding").size()).isZero()
    assertThat(scalar("select count(*) from submission_request_keys")).isEqualTo(2)
  }

  @Test
  fun warnsAcrossWindowsAndSourcesWithoutLeakingDetailsAndCancelIsTerminal() {
    db.update("""
        insert into user_dpms (user_id, create_id, dpm_id, block, date, start_time, end_time,
                               notes, points, created_at, approved)
        values (10,1,80,' eb2 ','2026-12-24','09:15','10:15','other private details',8,now(),true)
    """)
    request("$id/register", input)
    request("$id/execute", override, expected = 409)
    val warning = request("$id/execute", first)
    assertThat(warning["status"].asText()).isEqualTo("DUPLICATE")
    assertThat(warning.toString()).doesNotContain("private details", "0915", "1015")
    assertThat(request("outstanding").single()).isEqualTo(warning)
    assertThat(request("$id/execute", first)).isEqualTo(warning)
    val cancelled = request("$id/cancel")
    assertThat(cancelled["status"].asText()).isEqualTo("REJECTED")
    assertThat(request("$id/execute", override)).isEqualTo(cancelled)
    db.update("delete from user_dpms")
    db.update("""
        insert into user_dpms (user_id, create_id, dpm_id, block, date, start_time, end_time,
                               points, created_at, source)
        values (10,1,80,'EB2','2026-12-24','09:15','10:15',8,now(),'AUTOGEN')
    """)
    val fresh = UUID.randomUUID()
    request("$fresh/register", input)
    assertThat(request("$fresh/execute", first)["status"].asText()).isEqualTo("DUPLICATE")
    assertThat(request("$fresh/execute", override)["status"].asText()).isEqualTo("APPLIED")
    assertThat(scalar("select count(*) from user_dpms")).isEqualTo(2)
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
        }.map { it.get(15, TimeUnit.SECONDS) }
      }

  @Test
  fun competingKeysAndDoubleExecutionCannotCreateTwoEvents() {
    val ids = listOf(id, UUID.randomUUID())
    val attempts = listOf(input, input + mapOf("block" to " eb2 ", "notes" to "different"))
    val registered = race { request("${ids[it]}/register", attempts[it]) }.distinct().single()
    val winner = UUID.fromString(registered["requestId"].asText())
    val loser = ids.single { it != winner }
    assertThat(request("$loser")).isEqualTo(registered)
    request("$loser/execute", override, expected = 404)
    request("$loser/cancel", expected = 404)
    request("$loser/register", input + ("notes" to "changed again"), expected = 409)
    val applied = race { request("$winner/execute", first) }.distinct().single()
    assertThat(request("${UUID.randomUUID()}/register", input)).isEqualTo(applied)
    request("$loser/acknowledge", expected = 404)
    request("$winner/acknowledge", expected = 204)
    assertThat(request("$loser/register", attempts[ids.indexOf(loser)])).isEqualTo(applied)
    assertThat(request("outstanding").size()).isZero()
    assertThat(scalar("select count(*) from user_dpms")).isOne()
  }

  @Test
  fun differentWindowsRaceAndStaleOverrideCannotCommit() {
    val ids = listOf(id, UUID.randomUUID())
    request("$id/register", input)
    request("${ids[1]}/register", input + ("startTime" to "2200"))
    val results = race { request("${ids[it]}/execute", first) }
    assertThat(results.map { it["status"].asText() }).containsExactlyInAnyOrder("APPLIED", "DUPLICATE")
    val warning = results.single { it["status"].asText() == "DUPLICATE" }
    db.update("update dpms set points=1 where dpm_id=80")
    assertThat(request("${warning["requestId"].asText()}/execute", override)["reason"].asText())
        .isEqualTo("STALE_TYPE")
    assertThat(scalar("select count(*) from user_dpms")).isOne()
  }

  @Test
  fun fullNameAloneCannotResolveTheSelectedAccount() {
    assertThrows<IncorrectResultSizeDataAccessException> {
      users.findByFullName("Alex Kim")
    }
    request("$id/register", input - "recipientId" + ("driver" to "Alex Kim"), expected = 400)
    assertThat(scalar("select count(*) from submission_request_keys")).isZero()
  }

  @Test
  fun freshServiceCanRecoverAndEveryWriteLockSurvivesUntilCommit() {
    request("$id/register", input)
    // A fresh instance and connection use only PostgreSQL state. Keep this
    // transaction open to inspect locks and simulate a failed commit.
    val source = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
    val fresh = ManualSubmissionService(JdbcTemplate(source), mapper, Clock.systemUTC())
    TransactionTemplate(DataSourceTransactionManager(source)).executeWithoutResult { transaction ->
      assertThat(fresh.outstanding(7).single().requestId).isEqualTo(id)
      assertThat(fresh.execute(7, id, false).eventId).isNotNull()
      source.connection.use { competing ->
        for (row in listOf("users where id=7", "users where id=10", "user_roles where user_id=7",
            "dpm_groups where dpm_group_id=70", "dpms where dpm_id=80")) {
          val failure = assertThrows<SQLException> {
            competing.createStatement().use { it.execute("select 1 from $row for no key update nowait") }
          }
          assertThat(failure.sqlState).isEqualTo("55P03")
        }
      }
      transaction.setRollbackOnly()
    }
    assertThat(scalar("select count(*) from user_dpms")).isZero()
    assertThat(request("$id")["status"].asText()).isEqualTo("REGISTERED")
    assertThat(request("$id/execute", first)["status"].asText()).isEqualTo("APPLIED")
  }

  @Test
  fun differentOwnersSerializeOnRecipientAndOnlyOneCommitsWithoutWarning() {
    val owners = listOf(staff, token(1))
    owners.forEach { request("$id/register", input, it) }
    val results = race { request("$id/execute", first, owners[it]) }
    assertThat(results.map { it["status"].asText() }).containsExactlyInAnyOrder("APPLIED", "DUPLICATE")
    assertThat(scalar("select count(*) from user_dpms")).isOne()
  }
}

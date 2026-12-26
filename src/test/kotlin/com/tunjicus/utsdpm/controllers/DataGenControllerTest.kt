package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.configs.JwtProperties
import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.paired.PairedServer
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.JwtProvider
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.DataGenService
import com.tunjicus.utsdpm.services.ReportWorkbook
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpResponse
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.*
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionSynchronizationManager

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DataGenControllerTest {
  private val server = PairedServer(0, ReportProbes::class.java)
  private val probes get() = server.context.getBean(ReportProbes::class.java)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val client = HttpClient.newHttpClient()
  private val api = ReportHttp(server, client)
  private lateinit var admin: String

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() {
    server.close()
    client.close()
  }

  @BeforeEach fun reset() {
    server.restart(reset = true)
    admin = api.token("test@account.com")
  }

  @Test
  fun formerRoutesNeverReturnAWorkbookEvenWithDates() {
    for (report in listOf("users", "dpms")) {
      for (dates in listOf("", "?startDate=2026-01-01&endDate=2026-12-31")) {
        api.rejected(api.send("datagen/$report$dates", admin), 410)
      }
    }
  }

  @Test
  fun balancesAreFrozenAcrossPointEditsAndLimitedToTheReviewedRoster() {
    val manager = api.token("manager@example.invalid")
    val preview = api.preview(manager, USERS)
    assertThat(preview["scope"].asText()).isEqualTo("MY_DRIVERS")
    assertThat(preview["count"].intValue()).isEqualTo(2)
    assertThat(preview["filename"].asText()).isEqualTo("User-balances-my-drivers-2026-12-25_120000-ET.xlsx")
    assertThat(preview["sample"].map { it["points"].intValue() }).containsExactly(7, 4)
    db.update("update users set points=50 where id=8")
    api.workbook(api.download(manager, preview), preview).use { book ->
      val rows = book.getSheet("Users").drop(1)
      assertThat(rows.map { it.getCell(4).stringCellValue }).containsExactly("9", "8")
      assertThat(rows.map { it.getCell(2).numericCellValue }).containsExactly(7.0, 4.0)
    }
  }

  @Test
  fun aHiddenEventKeepsTheDeletedSubmitterAndTheCompleteReviewedResultSurvivesEdits() {
    db.update("update users set managerid=5 where managerid=4")
    db.update("update user_dpms set create_id=null where create_id=4")
    db.update("delete from users where id=4")
    db.update("update user_dpms set ignored=true, disposition='HIDDEN', notes='=original' where user_dpm_id=1")
    val analyst = api.token("analyst@example.invalid")
    val filter = """{"report":"DPMS","basis":"SERVICE","range":"CUSTOM","from":"2026-12-24"}"""
    val preview = api.preview(analyst, filter)
    assertThat(preview["scope"].asText()).isEqualTo("ALL")
    assertThat(preview["filename"].asText()).isEqualTo("DPMs-all-users-service-2026-12-24_to_end.xlsx")
    assertThat(preview["sample"].map { it["status"].asText() }).containsExactly("Pending", "Hidden")
    assertThat(preview["sample"].map { it["service"].asText() }).containsOnly("2026-12-24")
    assertThat(preview.has("to")).isFalse()
    assertThat(preview.toString()).doesNotContain("=original", "Morgan Brooks", "example.invalid", "rows")
    db.update("update user_dpms set points=99, notes='new' where user_dpm_id=1")
    db.update("""
        insert into user_dpms(create_id,user_id,block,date,dpm_id,points,created_at,start_time,end_time)
        values (5,8,'ADDED','2026-12-25',3,3,'2026-12-25 17:00Z','10:00','11:00')
    """)
    api.workbook(api.download(analyst, preview), preview).use { book ->
      val sheet = book.getSheet("DPMs")
      assertThat(sheet.first().map { it.stringCellValue }).isEqualTo(preview["columns"].map { it.asText() })
      val rows = sheet.drop(1)
      assertThat(rows.map { it.getCell(2).stringCellValue }).containsExactly("EB2", "EB1")
      assertThat(rows.map { it.getCell(10).stringCellValue }).containsExactly("Not looked at", "Hidden")
      assertThat(rows.map { it.getCell(12).stringCellValue }).containsOnly("Morgan Brooks")
      assertThat(rows.map { it.getCell(14).stringCellValue }).containsOnly("4")
      assertThat(rows.last().getCell(8).numericCellValue).isEqualTo(2.0)
      assertThat(rows.last().getCell(9).stringCellValue).isEqualTo("=original")
    }
    assertThat(api.preview(analyst, filter)["count"].intValue()).isEqualTo(3)
  }

  @Test
  fun bothEndpointsRequireAnAuthorizedSessionAndTheSameAccountAndFilters() {
    val preview = api.preview(admin, ALL_DPMS)
    assertThat(preview["sample"].size()).isEqualTo(5)
    assertThat(preview["count"].intValue()).isGreaterThan(5)
    for (token in listOf(null, api.token("driver@example.invalid"), api.token("supervisor@example.invalid"))) {
      val status = if (token == null) 401 else 403
      api.rejected(api.send("datagen/preview", token, USERS), status)
      api.rejected(api.download(token, preview), status)
    }
    api.rejected(api.download(api.token("analyst@example.invalid"), preview), 409)
    api.rejected(api.download(admin, preview, ALL_DPMS.replace("CREATED", "SERVICE")), 409)
    api.rejected(api.download(admin, preview, USERS), 409)
    api.workbook(api.download(admin, preview), preview).use { book ->
      assertThat(book.getSheet("DPMs").lastRowNum).isEqualTo(preview["count"].intValue())
    }
    server.restart()
    api.rejected(api.download(admin, preview), 409)
  }

  @Test
  fun invalidFiltersAndEnvelopesAreRejectedAtTheHttpBoundary() {
    val preview = api.preview(admin, USERS)
    val id = preview["snapshotId"]
    val custom = ALL_DPMS.replace("ALL", "CUSTOM").removeSuffix("}")
    val invalid = listOf(
        "", "   ", " ".repeat(4096) + USERS, "null", "[]", "{}", "$USERS $USERS", """{"report":"users"}""",
        """{"report":"USERS","report":"USERS"}""", """{"report":"USERS","scope":"ALL"}""",
        """{"report":"USERS","from":null}""", """{"report":"DPMS"}""",
        """{"report":"DPMS","basis":"OTHER","range":"ALL"}""",
        """{"report":"DPMS","basis":"SERVICE","range":"ALL","to":"2026-01-01"}""",
        "$custom}", """$custom,"from":20261224}""", """$custom,"to":""}""",
        """$custom,"from":"0000-01-01"}""", """$custom,"from":"2026-02-29"}""",
        """$custom,"from":"2026-02-28","to":"2026-02-27"}""")
    for (filter in invalid) {
      api.rejected(api.send("datagen/preview", admin, filter), 400)
      api.rejected(api.download(admin, preview, filter), 400)
    }
    for (input in listOf("", "   ", """{"snapshotId":"invalid","filter":$USERS}""",
        """{"snapshotId":$id}""", """{"snapshotId":"1-1-1-1-1","filter":$USERS}""",
        """{"snapshotId":$id,"filter":$USERS,"scope":"ALL"}""",
        """{"snapshotId":$id,"filter":$USERS,"filter":$USERS}""")) {
      api.rejected(api.send("datagen/download", admin, input), 400)
    }
    api.rejected(api.send("datagen/preview?scope=ALL", admin, USERS), 400)
    api.rejected(api.send("datagen/download?scope=ALL", admin, """{"snapshotId":$id,"filter":$USERS}"""), 400)
  }

  @Test
  fun emptyExpiredErasedAndUnknownSnapshotsCannotReleaseFiles() {
    val empty = api.preview(admin, """{"report":"DPMS","basis":"CREATED","range":"CUSTOM","to":"1980-01-01"}""")
    assertThat(empty["count"].intValue()).isZero()
    api.rejected(api.download(admin, empty), 409)
    val erased = api.preview(admin, ALL_DPMS)
    db.update("delete from user_dpms where user_dpm_id=1")
    api.rejected(api.download(admin, erased), 409)
    val expired = api.preview(admin, USERS)
    server.advanceHour()
    api.rejected(api.download(admin, expired), 409)
    api.rejected(api.send("datagen/download", admin, """{"snapshotId":"${UUID.randomUUID()}","filter":$USERS}"""), 409)
  }

  @Test
  fun oversizedCellsFailWithoutAFileAndReleaseRenderingCapacity() {
    db.update("update user_dpms set notes=repeat('a', 32768) where user_dpm_id=1")
    val oversized = api.preview(admin, ALL_DPMS)
    api.rejected(api.download(admin, oversized), 422)
    val balances = api.preview(admin, USERS)
    api.workbook(api.download(admin, balances), balances).close()
  }

  @Test
  fun transferAndRoleRoundTripsRequireNewPreviews() {
    val manager = api.token("manager@example.invalid")
    val roster = api.preview(manager, USERS)
    db.update("update users set managerid=5 where id=8")
    db.update("update users set managerid=4 where id=8")
    api.rejected(api.download(manager, roster), 409)
    val elevated = api.preview(admin, ALL_DPMS)
    db.update("update user_roles set role_id=2 where user_id=1")
    db.update("update user_roles set role_id=1 where user_id=1")
    api.rejected(api.download(admin, elevated), 409)
    verify(server.context.getBean(ReportWorkbook::class.java), never()).generate(any(), any())
  }

  // A real workbook has been generated, but the controller cannot release it yet.
  private fun afterRender(token: String, filter: String, status: Int, change: () -> Unit) {
    val preview = api.preview(token, filter)
    val gate = Gate()
    probes.afterRender = gate::pause
    Executors.newSingleThreadExecutor().use { pool ->
      val result = pool.submit<HttpResponse<ByteArray>> { api.download(token, preview) }
      gate.whilePaused(change)
      api.rejected(result.get(10, TimeUnit.SECONDS), status)
    }
    probes.afterRender = {}
  }

  @Test
  fun transfersAndDemotionsWhileRenderingPreventReleaseEvenForAnOtherwiseAuthorizedUser() {
    val manager = api.token("manager@example.invalid")
    afterRender(manager, USERS, 409) {
      api.rejected(api.download(admin, api.preview(admin, USERS)), 503)
      db.update("update users set managerid=5 where id=8")
    }
    afterRender(admin, ALL_DPMS, 409) {
      db.update("update user_roles set role_id=2 where user_id=1")
    }
  }

  @Test
  fun snapshotAndSessionAreBothCheckedAgainAfterGeneration() {
    afterRender(admin, USERS, 409) { server.advanceHour() }
    val manager = api.token("manager@example.invalid")
    afterRender(manager, ALL_DPMS, 401) { db.update("update users set enabled=false where id=4") }
    afterRender(admin, USERS, 401) {
      doReturn(null).whenever(server.context.getBean(JwtProvider::class.java)).verifiedSession(admin)
    }
  }

  @Test
  fun aDisconnectedClientReleasesThePermitLocksAndSnapshotPin() {
    val service = server.context.getBean(DataGenService::class.java)
    val owner = UserPrincipal.fromUser(server.context.getBean(UserRepository::class.java).findByIdAndEnabledTrue(1)!!)
    val preview = api.preview(admin, USERS)
    val id = UUID.fromString(preview["snapshotId"].asText())
    val disconnect = IOException("Client disconnected")
    val failure = assertThrows<Exception> {
      service.download(owner, id, ReportFilter("USERS"), admin) { _, _ -> throw disconnect }
    }
    assertThat(generateSequence<Throwable>(failure) { it.cause }.last()).isSameAs(disconnect)
    api.workbook(api.download(admin, preview), preview).close()
  }

  @Test
  fun releaseDoesNotWaitForAWriterWithOnlyARowLock() {
    val preview = api.preview(admin, USERS)
    db.dataSource!!.connection.use { writer ->
      writer.autoCommit = false
      try {
        // Simulate a password save or approval before its UPDATE. SHARE on the
        // table excludes writes, but the report must not then wait for this row.
        writer.createStatement().execute("select id from users where id=8 for no key update")
        api.workbook(api.download(admin, preview), preview).close()
        writer.createStatement().executeUpdate("update users set points=points+1 where id=8")
      } finally {
        writer.rollback()
      }
    }
  }

  @Test
  fun aWriterTimeoutReturnsBusyAndTheSamePreviewCanBeRetried() {
    val preview = api.preview(admin, USERS)
    db.dataSource!!.connection.use { writer ->
      writer.autoCommit = false
      try {
        writer.createStatement().execute("select pg_advisory_xact_lock(11706,1)")
        api.rejected(api.download(admin, preview), 503)
      } finally {
        writer.rollback()
      }
    }
    api.workbook(api.download(admin, preview), preview).close()
  }

  @Test
  fun authorizationAfterTheWriterLockObservesNewMembersCommittedDuringTheWait() {
    val manager = api.token("manager@example.invalid")
    val preview = api.preview(manager, USERS)
    db.dataSource!!.connection.use { writer ->
      writer.autoCommit = false
      writer.createStatement().execute("select pg_advisory_xact_lock(11706,1)")
      val pid = writer.createStatement().executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) }
      Executors.newSingleThreadExecutor().use { pool ->
        val downloading = pool.submit<HttpResponse<ByteArray>> { api.download(manager, preview) }
        try {
          val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
          while (db.queryForObject("""
              select count(*) from pg_stat_activity where ? = any(pg_blocking_pids(pid))
          """, Int::class.java, pid) == 0) {
            check(!downloading.isDone && System.nanoTime() < deadline) { "Release did not wait for the writer" }
            Thread.sleep(10)
          }
          writer.createStatement().executeUpdate(INSERT_DRIVER)
          writer.commit()
        } finally {
          writer.rollback()
        }
        api.rejected(downloading.get(10, TimeUnit.SECONDS), 409)
      }
    }
  }

  @Test
  fun theReleaseTransactionExcludesRosterChangesAndNewMembersThroughServletFlush() {
    val manager = api.token("manager@example.invalid")
    val preview = api.preview(manager, USERS)
    val transfer = "update users set managerid=5 where id=8"
    val gate = Gate()
    probes.beforeFlush = gate::pause
    Executors.newSingleThreadExecutor().use { pool ->
      val downloading = pool.submit<HttpResponse<ByteArray>> { api.download(manager, preview) }
      gate.whilePaused {
        db.dataSource!!.connection.use { writer ->
          writer.createStatement().use { statement ->
            statement.execute("set lock_timeout='300ms'")
            try {
              for (sql in listOf("select pg_advisory_xact_lock(11706,1)", transfer, INSERT_DRIVER)) {
                val blocked = assertThrows<SQLException> { statement.execute(sql) }
                assertThat(blocked.sqlState).describedAs(sql).isEqualTo("55P03")
              }
            } finally {
              statement.execute("reset lock_timeout")
            }
          }
        }
      }
      api.workbook(downloading.get(10, TimeUnit.SECONDS), preview).use { book ->
        assertThat(book.getSheet("Users").drop(1).map { it.getCell(4).stringCellValue }).containsExactly("9", "8")
      }
    }
    assertThat(db.update(transfer)).isEqualTo(1)
    assertThat(db.update(INSERT_DRIVER)).isEqualTo(1)
    api.rejected(api.download(manager, preview), 409)
  }

  private class Gate {
    private val paused = CountDownLatch(1)
    private val resume = CountDownLatch(1)

    fun pause() {
      paused.countDown()
      check(resume.await(15, TimeUnit.SECONDS)) { "Test did not resume download" }
    }

    fun whilePaused(action: () -> Unit) {
      try {
        check(paused.await(10, TimeUnit.SECONDS)) { "Download did not reach expected stage" }
        action()
      } finally {
        resume.countDown()
      }
    }
  }
}

private const val INSERT_DRIVER = """
    insert into users(managerid, username, password, firstname, lastname)
    values (4, 'new@example.invalid', 'unused', 'New', 'Driver')
"""

// Explicit SpringApplication source, outside component scanning. Only this test
// server observes the real workbook and servlet handoff.
internal class ReportProbes {
  @Volatile var afterRender: () -> Unit = {}
  @Volatile var beforeFlush: () -> Unit = {}

  @Bean @Primary
  fun verifiedTokens(properties: JwtProperties) = spy(JwtProvider(properties))

  @Bean @Primary
  fun observedWorkbook(): ReportWorkbook = spy(ReportWorkbook()).also { workbook ->
    doAnswer { invocation ->
      check(!TransactionSynchronizationManager.isActualTransactionActive())
      val result = invocation.callRealMethod() as ByteArray
      afterRender()
      result
    }.whenever(workbook).generate(any(), any())
  }

  @Bean
  fun reportFlushProbe() = Filter { request, response, chain ->
    if ((request as HttpServletRequest).requestURI != "/api/datagen/download") {
      chain.doFilter(request, response)
    } else {
      chain.doFilter(request, object : HttpServletResponseWrapper(response as HttpServletResponse) {
        override fun flushBuffer() {
          beforeFlush()
          super.flushBuffer()
        }
      })
    }
  }
}

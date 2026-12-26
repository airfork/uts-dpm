package com.tunjicus.utsdpm.paired

import com.tunjicus.utsdpm.UtsDpmBackendApplication
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.web.context.support.StandardServletEnvironment
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.MountableFile

class ReleaseStartupTest {
  private val client = HttpClient.newBuilder().proxy(LoopbackOnly).build()
  private val mail = Sink()
  private val pg = PostgreSQLContainer<Nothing>("postgres:17").apply {
    withPassword(UUID.randomUUID().toString())
    withCopyFileToContainer(
        MountableFile.forHostPath(File("db_scripts").absolutePath), "/docker-entrypoint-initdb.d")
    withCopyFileToContainer(MountableFile.forClasspathResource("paired.sql"), "/tmp/paired.sql")
  }

  // Fresh production contexts, with only the providers and data replaced.
  // Neither a paired restart nor its explicit drain can advance the queue.
  private fun boot(state: String?, profiles: String): ConfigurableApplicationContext {
    val app = SpringApplication(UtsDpmBackendApplication::class.java, PairedConfig::class.java)
    app.setEnvironment(object : StandardServletEnvironment() {
      override fun getSystemEnvironment(): Map<String, Any> =
          if (state == null) emptyMap() else mapOf("APP_RELEASE_STATE" to state)
    })
    val pinned = mapOf(
        "spring.config.location" to "classpath:/paired.properties,classpath:/application-prod.properties",
        "spring.profiles.active" to profiles,
        "spring.datasource.url" to pg.jdbcUrl.substringBefore('?'),
        "spring.datasource.username" to pg.username,
        "spring.datasource.password" to pg.password,
        "app.jwt.secret" to UUID.randomUUID().toString(),
        "server.port" to "0")
    app.setDefaultProperties(pinned)
    app.addInitializers({ ctx ->
      val env = ctx.environment
      require(env.activeProfiles.toList() == profiles.split(",").filter { it.isNotEmpty() })
      require(pinned.all { (key, value) -> env.getProperty(key) == value })
      require(env.getProperty("spring.jpa.hibernate.ddl-auto") == "validate")
      require(env.getProperty("server.address") == "127.0.0.1")
      ctx.beanFactory.registerSingleton("sink", mail)
      ctx.beanFactory.registerSingleton("feed", SyntheticFeed())
      ctx.beanFactory.registerSingleton("time", PairedTime())
    })
    // Even a command-line Spring property must not supply the process switch.
    return app.run("--app.release.state=OPEN")
  }

  private fun ConfigurableApplicationContext.request(path: String, method: String = "GET"): Int {
    val port = environment.getRequiredProperty("local.server.port")
    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10))
    if (method == "POST") request.header("Content-Type", "application/json").POST(
        HttpRequest.BodyPublishers.ofString("""{"username":"test@account.com","password":"testAccount"}"""))
    else request.method(method, HttpRequest.BodyPublishers.noBody())
    return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
  }

  private fun ConfigurableApplicationContext.tasks() =
      getBeansOfType(ScheduledTaskHolder::class.java).values.flatMap { it.scheduledTasks }

  @Test
  @ResourceLock(Resources.SYSTEM_PROPERTIES)
  fun queuedMailWaitsUntilExplicitOpenOnFreshProductionStartup() {
    rejectOverrides(System.getenv().keys + System.getProperties().stringPropertyNames())
    pg.use {
      pg.start()
      require(InetAddress.getByName(pg.host).isLoopbackAddress)
      val seeded = pg.execInContainer("psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", pg.username,
          "-d", pg.databaseName, "-f", "/tmp/paired.sql")
      check(seeded.exitCode == 0) { seeded.stderr }
      val db = JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password))
      db.update("UPDATE user_dpms SET disposition='APPROVED' WHERE user_dpm_id=1")
      db.update("""
          INSERT INTO decision_effects VALUES (4, gen_random_uuid(), 8, 1, 'APPROVE', now(), 2, 2, 2, 4)
      """)
      db.update("""
          INSERT INTO mail_outbox(reference, event_id, recipient_id, decision, address_revision)
          SELECT gen_random_uuid(), 1, id, 'APPROVE', address_revision FROM users WHERE id=8
      """)
      fun status() = db.queryForObject("SELECT status FROM mail_outbox", String::class.java)

      val before = pg.dataSnapshot()
      for ((state, profiles) in listOf(
          null to "prod", "open" to "prod", "OPEN" to "prod,local", "OPEN" to "prod,paired",
          "OPEN" to "production", "OPEN" to "", null to "paired", "OPEN" to "local")) {
        val checks = SoftAssertions()
        boot(state, profiles).use { held ->
          checks.assertThat(held.tasks()).isEmpty()
          checks.assertThat(held.request("/api/auth/login", "POST")).isEqualTo(503)
          checks.assertThat(held.request("/api/auth/session")).isEqualTo(503)
          checks.assertThat(held.request("/api/dpms/queue", "OPTIONS")).isEqualTo(503)
          checks.assertThat(held.request("/unknown")).isEqualTo(503)
        }
        checks.assertThat(status()).isEqualTo("PENDING")
        checks.assertThat(mail.size).isZero()
        checks.assertThat(pg.dataSnapshot()).isEqualTo(before)
        checks.assertAll()
      }

      boot(null, "local").use { local ->
        assertThat(local.request("/api/auth/login", "POST")).isEqualTo(200)
        assertThat(local.tasks()).hasSize(1) // Cache cleanup only.
      }
      assertThat(status()).isEqualTo("PENDING")
      boot("OPEN", "prod").use { open ->
        assertThat(open.tasks()).hasSize(4)
        assertThat(open.request("/api/auth/login", "POST")).isEqualTo(200)
        await().atMost(Duration.ofSeconds(15)).until { status() == "ACCEPTED" }
      }
      assertThat(mail.single().to).isEqualTo("driver@example.invalid")
    }
  }
}

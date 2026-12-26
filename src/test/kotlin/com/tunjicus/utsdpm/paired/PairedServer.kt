package com.tunjicus.utsdpm.paired

import com.tunjicus.utsdpm.UtsDpmBackendApplication
import com.tunjicus.utsdpm.models.Shift
import com.tunjicus.utsdpm.services.MailTransport
import com.tunjicus.utsdpm.services.ShiftProvider
import com.tunjicus.utsdpm.services.TimeService
import java.io.File
import java.net.InetAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.springframework.boot.SpringApplication
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.MountableFile

internal fun rejectOverrides(keys: Collection<String>) {
  val reserved = listOf("spring", "server", "app", "postgres", "hibernate", "jakarta.persistence", "hikari")
  val override = keys.firstOrNull { key ->
    reserved.any { key.lowercase().replace('_', '.').startsWith("$it.") }
  }
  require(override == null) { "Refusing paired launch with external configuration: $override" }
}

internal data class Delivery(val to: String, val subject: String, val html: String, val text: String?)
internal class PairedTime(val elapsed: AtomicLong = AtomicLong())

internal class Sink : CopyOnWriteArrayList<Delivery>() {
  private val faults = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

  fun simulateMixedResults() {
    faults.addAll(listOf("driver@example.invalid", "alex-a@example.invalid"))
  }

  override fun clear() {
    faults.clear()
    super.clear()
  }

  fun record(message: Delivery) {
    val fault = message.subject == "Your UTS point balance" && faults.remove(message.to)
    if (fault && message.to == "driver@example.invalid") throw com.tunjicus.utsdpm.services.BalanceMailRejected()
    add(message)
    // A lost acceptance response must never turn into a second message.
    if (fault) throw java.net.SocketTimeoutException()
  }
}

@TestConfiguration(proxyBeanMethods = false)
internal class PairedConfig {
  @Bean @Primary
  fun pairedClock(time: PairedTime): Clock = object : Clock() {
    override fun instant(): Instant = Instant.parse("2026-12-25T17:00:00Z").plusSeconds(time.elapsed.get())
    override fun getZone(): ZoneId = TimeService.ZONE_ID
    override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
  }

  @Bean @Primary
  fun recordingTransport(sink: Sink) = MailTransport { to, subject, html, text ->
    sink.record(Delivery(to, subject, html, text))
  }

  @Bean @Primary
  fun pairedShifts() = object : ShiftProvider {
    override fun getAssignedShifts() = (1..20).map { n ->
      Shift("Y", "Ray", "Test", "12/25/2026", "12/25/2026", "8:00am", "11:00am",
          "[EB$n] {Paired shift $n}", "14", "[EB$n]")
    }
  }
}

internal class PairedServer(private val port: Int = 8080) : AutoCloseable {
  private class Pg : PostgreSQLContainer<Pg>("postgres:16-alpine")
  private val pg = Pg().withDatabaseName("paired").withUsername("paired").withPassword(UUID.randomUUID().toString())
  val mail = Sink()
  private val time = PairedTime()

  fun advanceHour() {
    time.elapsed.addAndGet(3600)
  }
  lateinit var context: ConfigurableApplicationContext
    private set
  private lateinit var secret: String
  private var closed = false

  fun start() {
    checkOverrides()
    pg.start()
    require(InetAddress.getByName(pg.host).isLoopbackAddress)
    val root = "/docker-entrypoint-initdb.d"
    pg.copyFileToContainer(MountableFile.forHostPath(File("db_scripts").absolutePath), root)
    pg.copyFileToContainer(MountableFile.forClasspathResource("paired.sql"), "/tmp/paired.sql")
    boot(reset = true)
  }

  private fun checkOverrides() {
    rejectOverrides(System.getenv().keys + System.getProperties().stringPropertyNames())
  }

  private fun seed() {
    val result = pg.execInContainer("psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", pg.username, "-d", pg.databaseName,
        "-c", "DROP SCHEMA public CASCADE; CREATE SCHEMA public;",
        "-f", "/docker-entrypoint-initdb.d/init.sql", "-f", "/tmp/paired.sql")
    check(result.exitCode == 0) { result.stderr }
    mail.clear()
    time.elapsed.set(0)
  }

  private fun boot(reset: Boolean) {
    checkOverrides()
    if (reset) secret = UUID.randomUUID().toString()
    val pinned = mapOf(
        "app.jwt.secret" to secret,
        "spring.config.location" to "classpath:/paired.properties",
        "spring.profiles.active" to "paired",
        "spring.datasource.url" to pg.jdbcUrl,
        "spring.datasource.username" to pg.username,
        "spring.datasource.password" to pg.password,
        "server.port" to port.toString())
    val app = SpringApplication(UtsDpmBackendApplication::class.java, PairedConfig::class.java)
    app.setDefaultProperties(pinned)
    app.addInitializers({ ctx ->
      val env = ctx.environment
      require(env.activeProfiles.toList() == listOf("paired"))
      require(pinned.all { (key, value) -> env.getProperty(key) == value })
      require(env.getProperty("spring.jpa.hibernate.ddl-auto") == "validate")
      require(env.getProperty("server.address") == "127.0.0.1")
      require(env.getProperty("app.autogen-mock-enabled") == "true")
      if (reset) seed()
      ctx.beanFactory.registerSingleton("pairedSink", mail)
      ctx.beanFactory.registerSingleton("pairedTime", time)
    })
    context = app.run()
    ready()
  }

  fun ready() {
    val jdbc = context.getBean(JdbcTemplate::class.java)
    check(jdbc.queryForObject("SELECT version FROM redesign_schema", Int::class.java) == 6)
    check(jdbc.queryForObject("SELECT version FROM paired_fixture", Int::class.java) == 6)
  }

  // All @Async calls share the single worker. A queued barrier waits for previously submitted mail.
  fun drain() {
    context.getBean(ThreadPoolTaskExecutor::class.java).submit(Runnable {}).get(30, TimeUnit.SECONDS)
    context.getBean(com.tunjicus.utsdpm.services.AccessService::class.java).drain()
    context.getBean(com.tunjicus.utsdpm.services.ApprovalMailWorker::class.java).drain()
    context.getBean(com.tunjicus.utsdpm.services.BalanceMailWorker::class.java).drain()
  }

  // Aggregate evidence from the isolated fixture, never arbitrary SQL from clients.
  fun facts(): Map<String, Int> {
    val db = context.getBean(JdbcTemplate::class.java)
    fun count(sql: String) = requireNotNull(db.queryForObject(sql, Int::class.java))
    return mapOf(
        "events" to count("SELECT count(*) FROM user_dpms WHERE source='MANUAL'"),
        "effects" to count("SELECT count(*) FROM decision_effects"),
        "accepted" to count("SELECT count(*) FROM mail_outbox WHERE status='ACCEPTED'"))
  }

  fun restart(reset: Boolean = false) {
    drain()
    context.close()
    boot(reset)
  }

  override fun close() {
    if (closed) return
    closed = true
    try {
      if (::context.isInitialized) context.close()
    } finally {
      pg.close()
    }
  }
}

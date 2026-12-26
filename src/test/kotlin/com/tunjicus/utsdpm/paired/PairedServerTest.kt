package com.tunjicus.utsdpm.paired

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.services.BalanceNotice
import com.tunjicus.utsdpm.services.EmailService
import com.tunjicus.utsdpm.services.ShiftProvider
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.springframework.jdbc.core.JdbcTemplate

class PairedServerTest {
  @Test
  fun refusesOverridesBeforeStartingTheDatabase() {
    for (key in listOf("SPRING_PROFILES_ACTIVE", "spring.datasource.url",
        "SPRING_DATASOURCE_HIKARI_JDBC_URL", "SPRING_APPLICATION_JSON", "SPRING_JPA_HIBERNATE_DDL_AUTO",
        "SERVER_ADDRESS", "POSTGRES_URL", "APP_MAILGUN_KEY")) {
      assertThrows<IllegalArgumentException>(key) { rejectOverrides(listOf(key)) }
    }
  }

  @Test
  @ResourceLock(Resources.SYSTEM_PROPERTIES)
  fun launchRejectsForeignProfileAndDatabase() {
    for ((property, value) in mapOf(
        "spring.profiles.active" to "prod", "spring.datasource.url" to "jdbc:postgresql://example.invalid/foreign")) {
      val previous = System.setProperty(property, value)
      try {
        val error = assertThrows<IllegalArgumentException> { PairedServer(port = 0).use { it.start() } }
        assertThat(error.message).contains(property)
      } finally {
        if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
      }
    }
    assertThrows<IllegalArgumentException> { LoopbackOnly.select(URI("https://example.invalid")) }
  }

  @Test
  fun restartPreservesStateAndResetRebuildsIt() {
    PairedServer(port = 0).use { server ->
      server.start()
      assertThat(server.status()).isEqualTo(mapOf("schema" to 9, "fixture" to 9, "mail" to 0))
      fun jdbc() = server.context.getBean(JdbcTemplate::class.java)
      fun balance() = jdbc().queryForObject("SELECT points FROM users WHERE username='driver@example.invalid'", Int::class.java)
      assertThat(balance()).isEqualTo(4)
      assertThat(jdbc().queryForObject(
          "SELECT points FROM user_dpms WHERE user_id=10 AND approved AND ignored", Int::class.java))
          .isEqualTo(120)
      assertThat(server.context.getBean(Clock::class.java).instant()).isEqualTo(Instant.parse("2026-12-25T17:00:00Z"))
      assertThat(server.context.getBean(ShiftProvider::class.java).getAssignedShifts()).hasSize(23)
      fun endpoint(route: String): URI {
        val port = server.context.environment.getRequiredProperty("local.server.port")
        return URI("http://127.0.0.1:$port/api/$route")
      }
      val login = HttpRequest.newBuilder(endpoint("auth/login"))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString("""{"username":"test@account.com","password":"testAccount"}""")).build()
      val client = HttpClient.newHttpClient()
      val response = client.send(login, HttpResponse.BodyHandlers.ofString())
      assertThat(response.statusCode()).isEqualTo(200)
      val mapper = ObjectMapper()
      val token = mapper.readTree(response.body())["token"].asText()
      fun read(route: String) = client.send(
          HttpRequest.newBuilder(endpoint(route)).header("Authorization", "Bearer $token").build(),
          HttpResponse.BodyHandlers.ofString())
      assertThat(mapper.readTree(read("autogen/preview").body())["rows"].size()).isEqualTo(20)

      jdbc().update("UPDATE users SET points=7 WHERE username='driver@example.invalid'")
      server.context.getBean(EmailService::class.java)
          .sendBalance(BalanceNotice("driver@example.invalid", 7, Instant.parse("2026-12-25T17:00:00Z"),
              "Morgan", "manager@example.invalid"))
      server.advanceHour()
      server.restart()
      assertThat(server.context.getBean(Clock::class.java).instant()).isEqualTo(Instant.parse("2026-12-25T18:00:00Z"))
      assertThat(read("auth/session").statusCode()).isEqualTo(200)
      assertThat(balance()).isEqualTo(7)
      assertThat(server.mail.single().to).isEqualTo("driver@example.invalid")
      server.restart(reset = true)
      assertThat(server.context.getBean(Clock::class.java).instant()).isEqualTo(Instant.parse("2026-12-25T17:00:00Z"))
      assertThat(balance()).isEqualTo(4)
      assertThat(server.mail).isEmpty()
      assertThat(read("auth/session").statusCode()).isEqualTo(401)
      jdbc().update("UPDATE paired_fixture SET version=10")
      assertThrows<IllegalStateException> { server.ready() }
    }
  }
}

package com.tunjicus.utsdpm.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate

class PairedSessionTest {
  @Test
  fun `legacy setup, reset links and disabling the account revoke previous sessions`() {
    PairedServer(port = 0).use { server ->
      server.start()
      val port = server.context.environment.getRequiredProperty("local.server.port")
      val client = HttpClient.newHttpClient()
      fun send(method: String, path: String, body: String = "", bearer: String = ""): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/auth/$path"))
          .header("Content-Type", "application/json")
          .header("Authorization", "Bearer $bearer")
          .method(method, HttpRequest.BodyPublishers.ofString(body)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
      }
      fun login(password: String): String {
        val result = send("POST", "login", """{"username":"forced@example.invalid","password":"$password"}""")
        assertThat(result.statusCode()).isEqualTo(200)
        return ObjectMapper().readTree(result.body())["token"].asText()
      }
      fun session(token: String) = send("GET", "session", bearer = token).statusCode()

      val first = login("testAccount")
      assertThat(session(first)).isEqualTo(200)
      val setup = send("PATCH", "changePassword",
        """{"currentPassword":"testAccount","newPassword":"newPassword","confirmPassword":"newPassword"}""", first)
      assertThat(setup.statusCode()).isEqualTo(200)
      assertThat(setup.body()).isEmpty()
      assertThat(session(first)).isEqualTo(401)
      val fresh = login("newPassword")
      assertThat(session(fresh)).isEqualTo(200)

      val request = send("POST", "access/request", """{"email":"forced@example.invalid"}""", first)
      assertThat(request.statusCode()).isEqualTo(202)
      server.drain()
      val link = Regex("""/access#token=([a-zA-Z0-9_-]{43})""").find(server.mail.single().text!!)!!.groupValues[1]
      assertThat(session(fresh)).isEqualTo(200)
      val reset = send("POST", "access/save", """{"token":"$link","password":"resetPassword"}""", first)
      assertThat(reset.statusCode()).isEqualTo(204)
      assertThat(session(fresh)).isEqualTo(401)
      val afterReset = login("resetPassword")
      assertThat(session(afterReset)).isEqualTo(200)

      val db = server.context.getBean(JdbcTemplate::class.java)
      db.update("UPDATE users SET enabled=false WHERE username='forced@example.invalid'")
      db.update("UPDATE users SET enabled=true WHERE username='forced@example.invalid'")
      assertThat(session(afterReset)).isEqualTo(401)
      assertThat(session(login("resetPassword"))).isEqualTo(200)
    }
  }
}

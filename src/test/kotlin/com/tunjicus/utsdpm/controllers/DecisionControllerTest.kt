package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate

class DecisionControllerTest {
  @Test
  fun onlyTheAssignedReviewerCanRecoverAndApplyTheirExactRegistration() {
    PairedServer(port = 0).use { server ->
      server.start()
      val client = HttpClient.newHttpClient()
      val mapper = ObjectMapper()
      fun request(route: String, token: String? = null, body: String? = null, status: Int = 200): String {
        val port = server.context.environment.getRequiredProperty("local.server.port")
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$route"))
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (body != null) builder.header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        val result = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        assertThat(result.statusCode()).describedAs("$route $body").isEqualTo(status)
        return result.body()
      }
      fun token(handle: String) = mapper.readTree(request("auth/login",
          body = """{"username":"$handle@example.invalid","password":"testAccount"}"""))["token"].asText()
      val manager = token("manager")
      val other = token("manager2")
      val root = "dpms/decisions"
      val id = UUID.randomUUID()
      val path = "$root/$id"
      val input = """{"eventId":2,"recipientId":8,"eventRevision":0,"accountRevision":0,"agedOut":false,"decision":"APPROVE","proposedPoints":0}"""
      request("$root/outstanding", status = 401)
      request("$root/outstanding", token("supervisor"), status = 403)
      request("$path/register", other, input, 403)
      request("$path/execute", manager, "", 404)
      for (invalid in listOf(
          input.replace("APPROVE", "REVERSE"), input.replace("APPROVE", "DENY"),
          input.replace("false", "0"), input.replace("\"agedOut\":false,", ""),
          input.replace("2,", "2.5,"), input.replace(":0}", ":51}"),
          input.replace(":0}", ":-1.2}"), input.replace(":0}", ":\"5\"}"),
          input.replace(":0}", ":4294967296}"))) {
        request("$path/register", manager, invalid, 400)
      }
      val registered = mapper.readTree(request("$path/register", manager, input))
      assertThat(registered["status"].asText()).isEqualTo("REGISTERED")
      assertThat(registered["action"]).isEqualTo(mapper.readTree(input))
      assertThat(registered.has("ownerId")).isFalse()
      assertThat(registered["snapshot"]["driver"].asText()).isEqualTo("Ray Test")
      val competing = "$root/${UUID.randomUUID()}"
      val deny = input.replace("\"APPROVE\",\"proposedPoints\":0", "\"DENY\"")
      assertThat(mapper.readTree(request("$competing/register", manager, deny))).isEqualTo(registered)
      request("$competing/execute", manager, "", 404)
      request("$path/acknowledge", manager, "", 409)
      request("$path/execute", manager, input, 400)
      server.restart()
      assertThat(mapper.readTree(request(competing, manager))).isEqualTo(registered)
      request(competing, other, status = 404)
      assertThat(mapper.readTree(request("$root/outstanding", manager)).single()).isEqualTo(registered)
      request(path, other, status = 404)
      val result = mapper.readTree(request("$path/execute", manager, ""))
      assertThat(result["balanceAfter"].asInt()).isEqualTo(4)
      assertThat(result["outcome"].asText()).isEqualTo("APPROVED")
      assertThat(result["resolvedAt"].asText()).isEqualTo("2026-12-25T17:00:00Z")
      assertThat(mapper.readTree(request(path, manager))).isEqualTo(result)
      assertThat(mapper.readTree(request("$path/execute", manager, ""))).isEqualTo(result)
      request("$competing/acknowledge", manager, "", 409)
      request("$path/acknowledge", manager, "", 204)
      assertThat(mapper.readTree(request(competing, manager))).isEqualTo(result)
      assertThat(mapper.readTree(request("$competing/register", manager, deny))).isEqualTo(result)
      request("$competing/register", manager, input, 400)
      assertThat(request("$root/outstanding", manager)).isEqualTo("[]")
      val db = server.context.getBean(JdbcTemplate::class.java)
      db.update("""
          insert into user_dpms (user_dpm_id,create_id,user_id,block,date,dpm_id,points,created_at,start_time,end_time)
          values (78,7,8,'EB3','2026-12-24',3,2,'2026-12-24 17:00Z','21:00','23:00')
      """)
      val next = "$root/${UUID.randomUUID()}"
      val denial = deny.replace(":2,", ":78,").replace("\"accountRevision\":0", "\"accountRevision\":1")
      val recorded = mapper.readTree(request("$next/register", manager, denial))
      assertThat(recorded["action"]).isEqualTo(mapper.readTree(denial))
      assertThat(mapper.readTree(request("$next/execute", manager, ""))["outcome"].asText()).isEqualTo("DENIED")
      db.update("update users set managerid=5 where id=8")
      assertThat(request("$root/outstanding", manager)).isEqualTo("[]")
      request(path, manager, status = 403)
      request("$path/execute", manager, "", 403)
      request(path, other, status = 404)
    }
  }
}

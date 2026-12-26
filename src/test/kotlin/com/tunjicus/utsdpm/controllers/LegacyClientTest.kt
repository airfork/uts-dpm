package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.LoopbackOnly
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate

class LegacyClientTest {
  // Angular 18f1389 service calls against the former cd40d56 API. Use a fresh
  // login on the open candidate so neither an old token nor a hold masks a write.
  @Test
  fun incompatibleRequestsHaveNoEffectsEvenForAnAuthenticatedAdmin() {
    PairedServer(port = 0).use { server ->
      server.start()
      HttpClient.newBuilder().proxy(LoopbackOnly).build().use { client ->
        exercise(server, client)
      }
    }
  }

  private fun exercise(server: PairedServer, client: HttpClient) {
    val http = ReportHttp(server, client)
    val admin = http.token("test@account.com")
    val mapper = ObjectMapper()
    val port = server.context.environment.getRequiredProperty("local.server.port")
    val db = server.context.getBean(JdbcTemplate::class.java)
    fun read(path: String) = http.send(path, admin).let {
      assertThat(it.statusCode()).describedAs(path).isEqualTo(200)
      mapper.readTree(it.body())
    }

    // Login, changeCheck and forced password setup remain intentional.
    // PairedSessionTest checks setup and revocation of the old credential.
    assertThat(read("auth/session")["role"].asText()).isEqualTo("ADMIN")
    assertThat(read("auth/changeCheck")["required"].booleanValue()).isFalse()
    val before = snapshot(db)
    // Old Angular dereferences managers and dpms. Returning a new shape
    // under either old URL would crash that screen in an open tab.
    val stale = listOf("users/8", "users/-701", "autogen").map { http.send(it, admin) }
    assertThat(stale.map { it.statusCode() }).containsExactly(410, 410, 410)
    for (response in stale) {
      assertThat(mapper.readTree(response.body()))
          .isEqualTo(mapper.readTree("""{"message":"Refresh UTS DPM to continue."}"""))
    }
    assertThat(read("users/8/profile")["points"].intValue()).isEqualTo(4)
    assertThat(read("dpms/approvals?page=0&size=10")["content"].single()["id"].intValue()).isEqualTo(2)
    assertThat(read("autogen/preview")["state"].asText()).isEqualTo("PREVIEW")
    for (path in listOf("users/names", "users/managers", "dpms/current", "dpms/list", "dpms/colors")) {
      assertThat(read(path).isArray).describedAs(path).isTrue()
    }
    assertThat(read("dpms/user/8?page=0&size=10")["content"].size()).isEqualTo(2)

    fun unchanged(label: String) {
      server.drain()
      val after = snapshot(db)
      val changed = (before.keys + after.keys).filter { before[it] != after[it] }
      assertThat(changed).describedAs("changed by $label").isEmpty()
      assertThat(server.mail.size).describedAs("mail after $label").isZero()
    }

    unchanged("profile and AutoGen reads")
    fun reject(method: String, path: String, json: String? = null, status: Int? = null) {
      val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path"))
          .timeout(Duration.ofSeconds(30))
          .header("Authorization", "Bearer $admin")
          .apply { if (json != null) header("Content-Type", "application/json") }
          .method(method, if (json == null) HttpRequest.BodyPublishers.noBody()
              else HttpRequest.BodyPublishers.ofString(json))
      val response = client.send(request.build(), HttpResponse.BodyHandlers.discarding())
      val label = "$method $path"
      unchanged(label)
      val code = assertThat(response.statusCode()).describedAs(label)
      if (status != null) code.isEqualTo(status) else code.isIn(401, 404, 405)
      // Tomcat may dispatch missing routes to /error, which Spring challenges.
      // Require a successful admin read with this same credential each time.
      assertThat(read("users/8/profile")["points"].intValue()).isEqualTo(4)
    }

    reject("GET", "autogen/preview", "{}", 400)
    reject("GET", "dpms/catalog", "{}", 400)
    reject("GET", "users/8/reset")
    reject("GET", "users/8/points")
    reject("GET", "users/points", status = 404)
    reject("PATCH", "users/points/reset")
    reject("DELETE", "users/8")
    reject("POST", "users", """{"email":"new@example.invalid","firstname":"New","lastname":"User",
        "manager":"Morgan Brooks","role":"Driver","fullTime":false}""", 400)
    reject("PATCH", "users/8", """{"email":"changed@example.invalid","firstname":"Edited","lastname":"User",
        "points":12,"manager":"Robin Patel","role":"Analyst","fullTime":true}""", 400)

    reject("POST", "dpms", """{"driver":"Ray Test","block":"EB4","date":"12/25/2026","type":3,
        "location":"N/A","startTime":"0600","endTime":"1100","notes":"Legacy entry"}""")
    reject("PATCH", "dpms/2", """{"points":-3}""")
    repeat(3) { reject("PATCH", "dpms/2", """{"approved":true}""") } // retry(2)
    reject("PATCH", "dpms/2", """{"ignored":true}""")
    reject("PUT", "dpms/list", """[{"groupName":"Legacy","dpms":[{"dpmType":"Good!","points":2}]}]""")
    reject("POST", "autogen/submit")

    for (route in listOf("datagen/users", "datagen/dpms", "datagen/dpms?startDate=12-01-2026",
        "datagen/dpms?endDate=12-25-2026", "datagen/dpms?startDate=12-01-2026&endDate=12-25-2026")) {
      http.rejected(http.send(route, admin), 410)
      unchanged(route)
    }
  }

  // Include every table (accounts, role links, catalog, markers, events,
  // receipts, access links and outboxes) plus sequences. Compare full rows
  // in stable order, but never print credential fields on assertion failure.
  private fun snapshot(db: JdbcTemplate): Map<String, List<String>> {
    val relations = db.queryForList("""
        select format('%I.%I', schemaname, tablename) from pg_tables where schemaname='public'
        union all
        select format('%I.%I', schemaname, sequencename) from pg_sequences where schemaname='public'
    """, String::class.java)
    return relations.requireNoNulls().associateWith { relation ->
      db.queryForList("select to_jsonb(row(r.*))::text from $relation r order by 1", String::class.java).requireNoNulls()
    }
  }
}

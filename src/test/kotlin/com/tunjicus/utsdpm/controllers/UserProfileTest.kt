package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

class UserProfileTest {
  @Test
  fun profileAndAssignmentWritesRequireFreshAdminAndReviewedIdentity() {
    PairedServer(port = 0).use { server ->
      server.start()
      val db = server.context.getBean(JdbcTemplate::class.java)
      val client = HttpClient.newHttpClient()
      val mapper = ObjectMapper()
      val port = server.context.environment.getRequiredProperty("local.server.port")
      fun request(method: String, path: String, body: String = "", token: String? = null) =
          client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path"))
              .header("Content-Type", "application/json")
              .apply { if (token != null) header("Authorization", "Bearer $token") }
              .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
      fun login(email: String) = mapper.readTree(request("POST", "auth/login",
          """{"username":"$email","password":"testAccount"}""").body())["token"].asText()
      val admin = login("test@account.com")
      val manager = login("manager@example.invalid")
      fun profile(id: Int) = mapper.readTree(request("GET", "users/$id", token = admin).body())
      fun patch(id: Int, body: String) = request("PATCH", "users/$id", body, admin).statusCode()
      fun create(assignment: String) = request("POST", "users",
          """{"email":"new@example.invalid","firstname":"New","lastname":"User","role":"Driver",$assignment}""", admin).statusCode()

      // A writer must see the committed changes after waiting on the shared lock.
      fun queueBehind(sql: String, request: () -> Int): Int {
        val tx = server.context.getBean(TransactionTemplate::class.java)
        val result = tx.execute {
          db.queryForList("select pg_advisory_xact_lock(11706,1)")
          val waiting = CompletableFuture.supplyAsync(request)
          await().atMost(10, TimeUnit.SECONDS).until {
            db.queryForObject("""
                select exists (select from pg_locks where locktype='advisory' and not granted
                  and classid=11706 and objid=1 and database=(select oid from pg_database where datname=current_database()))
            """, Boolean::class.java) == true
          }
          assertThat(db.update(sql)).isEqualTo(1)
          waiting
        }
        return result!!.get(10, TimeUnit.SECONDS)
      }

      assertThat(request("GET", "users/8", token = manager).statusCode()).isEqualTo(403)
      assertThat(request("PATCH", "users/8", """{"firstname":"Changed"}""", manager).statusCode()).isEqualTo(403)
      assertThat(create(""""manager":"Morgan Brooks"""")).isEqualTo(400)
      assertThat(create(""""managerId":4.5""")).isEqualTo(400)
      assertThat(create(""""managerId":"4"""")).isEqualTo(400)
      assertThat(create(""""managerId":8""")).isEqualTo(400)
      assertThat(queueBehind("update users set enabled=false where id=5") {
        create(""""managerId":5""")
      }).isEqualTo(400)
      db.update("update users set enabled=true,firstname='Morgan',lastname='Brooks' where id=5")
      assertThat(create(""""managerId":5""")).isEqualTo(201)
      assertThat(db.queryForObject("select managerid from users where username='new@example.invalid'", Int::class.java))
          .isEqualTo(5)

      assertThat(profile(1)["reportCount"].asInt()).isEqualTo(
          db.queryForObject("select count(*) from users where managerid=1", Int::class.java))
      assertThat(profile(4)["reportCount"].asInt()).isEqualTo(2)
      assertThat(request("DELETE", "users/4", token = admin).statusCode()).isEqualTo(409)
      assertThat(patch(8, """{"manager":"Test Account","firstname":"Changed"}""")).isEqualTo(400)
      assertThat(patch(8, """{"managerId":5}""")).isEqualTo(400)
      assertThat(queueBehind("update users set managerid=2 where id=9") {
        request("DELETE", "users/2", token = admin).statusCode()
      }).isEqualTo(409)
      assertThat(profile(9)["managerId"].asInt()).isEqualTo(2)
      assertThat(patch(8, """{"firstname":"  ","lastname":"Wrong"}""")).isEqualTo(400)
      assertThat(patch(8, """{"lastname":""}""")).isEqualTo(400)
      val driver = profile(8)
      assertThat(driver["managerId"].asInt()).isEqualTo(4)
      assertThat(driver["firstname"].asText()).isEqualTo("Ray")
      assertThat(patch(8, """{"role":"Analyst","revision":0.4}""")).isEqualTo(400)
      assertThat(patch(8, """{"role":"Analyst"}""")).isEqualTo(409)
      assertThat(patch(8, """{"role":"Analyst","revision":${driver["revision"]}}""")).isEqualTo(200)
      assertThat(profile(8)["role"].asText()).isEqualTo("Analyst")
      assertThat(patch(8, """{"role":"Admin","revision":${driver["revision"]}}""")).isEqualTo(409)
      assertThat(patch(1, """{"role":"Manager","revision":${profile(1)["revision"]}}""")).isEqualTo(403)
      assertThat(patch(4, """{"role":"Driver","revision":${profile(4)["revision"]}}""")).isEqualTo(409)
      assertThat(profile(4)["role"].asText()).isEqualTo("Manager")

      // Revoke admin rights after request authentication, while the writer is queued.
      assertThat(queueBehind("delete from user_roles where user_id=1") {
        patch(8, """{"firstname":"Changed"}""")
      }).isIn(401, 403)
      assertThat(db.queryForObject("select firstname from users where id=8", String::class.java)).isEqualTo("Ray")
    }
  }
}

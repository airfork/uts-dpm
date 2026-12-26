package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal abstract class PairedCommands {
  protected val server = PairedServer(port = 0)
  protected val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val client = HttpClient.newHttpClient()
  protected val mapper = ObjectMapper()
  protected val catalog = "dpms/catalog"
  protected val daily = "autogen"
  protected val preview = "$daily/preview"
  protected lateinit var admin: String

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()
  @BeforeEach fun seed() {
    if (::admin.isInitialized) server.restart(reset = true)
    admin = login("test@account.com")
  }

  protected fun send(path: String, body: String?, token: String?): HttpResponse<String> {
    val port = server.context.environment.getRequiredProperty("local.server.port")
    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path")).timeout(Duration.ofSeconds(20))
    if (token != null) builder.header("Authorization", "Bearer $token")
    if (body != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
  }

  protected fun request(path: String, body: String? = null, code: Int = 200, token: String? = admin): JsonNode {
    val response = send(path, body, token)
    assertThat(response.statusCode()).describedAs(path).isEqualTo(code)
    return mapper.readTree(response.body())
  }

  protected fun login(email: String) = request("auth/login",
      """{"username":"$email","password":"testAccount"}""", token = null)["token"].asText()

  protected fun count(sql: String) = checkNotNull(db.queryForObject("select count(*) from $sql", Int::class.java))

  protected fun envelope(input: JsonNode, id: UUID = UUID.randomUUID()) = """{"requestId":"$id","input":$input}"""

  protected fun selectRay(batch: JsonNode): ObjectNode = mapper.createObjectNode().apply {
    set<JsonNode>("batch", batch)
    val choice = putArray("choices").addObject()
    choice.put("employeeId", "ray")
    choice.putObject("person").put("id", 8).put("name", "Ray Test")
  }

  protected fun register(base: String, input: JsonNode, token: String = admin, id: UUID = UUID.randomUUID()): String {
    val receipt = request("$base/requests", envelope(input, id), token = token)
    assertThat(receipt["requestId"].asText()).isEqualTo(id.toString())
    assertThat(receipt["status"].asText()).isEqualTo("REGISTERED")
    assertThat(receipt["input"]).isEqualTo(input)
    return "$base/requests/$id"
  }

  protected fun rejected(receipt: JsonNode, reason: String) {
    assertThat(receipt["status"].asText()).isEqualTo("REJECTED")
    assertThat(receipt["reason"].asText()).isEqualTo(reason)
    assertThat(receipt.has("result")).isFalse()
  }
}

internal class ReviewedCommandTest : PairedCommands() {
  private fun edit(base: JsonNode): ObjectNode = mapper.createObjectNode().apply {
    set<JsonNode>("revision", base["revision"])
    set<JsonNode>("groups", base["groups"].deepCopy())
    set<JsonNode>("base", base)
  }

  @Test
  fun nestedNumbersCannotBeCoercedAndTheBaselineCannotBeForged() {
    val original = request(catalog)
    val input = edit(original)
    val type = input["groups"][0]["types"][0] as ObjectNode
    val points = type["points"].intValue()
    type.put("name", "Ready for review")
    for (value in listOf("1.1", "1e0", "2147483648", "\"0\"", "null", "false", "1,\"points\":1")) {
      val body = envelope(input).replaceFirst("\"points\":$points", "\"points\":$value")
      request("$catalog/requests", body, 400)
    }
    (input["base"]["groups"][0] as ObjectNode).put("name", "Forged")
    request("$catalog/requests", envelope(input), 412)
    assertThat(count("submission_request_keys")).isZero()
    assertThat(count("reviewed_commands")).isZero()
  }

  @Test
  fun winningEditorPreservesPendingHistoryAndLosingEditorCanRecoverTheirOriginalReview() {
    db.update("update user_roles set role_id=1 where user_id=2")
    val other = login("jane@doe.com")
    val original = request(catalog)
    val winner = edit(original)
    val pendingType = winner["groups"].flatMap { it["types"] }.single { it["id"].asInt() == 6 } as ObjectNode
    val id = UUID.randomUUID()
    pendingType.put("name", "Updated late arrival").put("points", 0)
    val first = register(catalog, winner, id = id)
    val second = edit(original)
    (second["groups"][0] as ObjectNode).put("name", "Concurrent rename")
    val loser = register(catalog, second, other)
    request(first, token = other, code = 404)
    request("$first/execute", "{}", 400)
    request("$catalog/requests", envelope(second, id), 409)
    request("$catalog/requests", envelope(second), 409)
    request("admin-jobs/$id/register", """{"kind":"RESET"}""", 409)
    val dailyInput = selectRay(request(preview))
    server.feed.mode = "feed-offline"
    request("$daily/requests", envelope(dailyInput, id), 409)
    request("$daily/requests/$id", code = 404)
    request("$daily/requests/$id/execute", "", 404)
    val applied = request("$first/execute", "")
    assertThat(applied["status"].asText()).isEqualTo("APPLIED")
    assertThat(applied["result"]["revision"].asLong()).isGreaterThan(original["revision"].asLong())
    assertThat(applied["result"]["groups"]).isEqualTo(winner["groups"])
    assertThat(count("user_dpms where user_dpm_id=2 and dpm_id=6 and type_name='1-5 Minutes Late to OFF' " +
        "and points=-1 and original_suggestion is null and not approved")).isOne()

    server.restart()
    assertThat(request("$catalog/requests", token = other).single()["input"]).isEqualTo(second)
    val stale = request("$loser/execute", "", token = other)
    rejected(stale, "STALE")
    assertThat(stale["input"]["base"]).isEqualTo(original)
    assertThat(request("$loser/execute", "", token = other)).isEqualTo(stale)
    assertThat(request("$catalog/requests", envelope(winner, id))).isEqualTo(applied)
    assertThat(request("$first/ack", "")).isEqualTo(applied)
    assertThat(request("$catalog/requests").size()).isZero()
    assertThat(request(catalog)).isEqualTo(applied["result"])
  }

  @Test
  fun removingMappingsInvalidatesAnOpenReviewWithoutConsumingTheDay() {
    val batch = request(preview)
    val input = selectRay(batch)
    val day = register(daily, input)
    val changes = edit(request(catalog))
    changes["groups"].flatMap { it["types"] }.forEach { (it as ObjectNode).remove("colorId") }
    val save = register(catalog, changes)
    assertThat(request("$save/execute", "")["status"].asText()).isEqualTo("APPLIED")
    val stale = request("$day/execute", "")
    rejected(stale, "STALE")
    assertThat(stale["input"]).isEqualTo(input)
    val empty = request(preview)
    assertThat(empty["mappings"].size()).isZero()
    assertThat(empty["rows"].size()).isZero()
    assertThat(empty["excluded"]["unmapped"].asInt()).isEqualTo(21)
    val noWork = mapper.createObjectNode().apply {
      set<JsonNode>("batch", empty)
      putArray("choices")
    }
    request("$daily/requests", envelope(noWork), 400)
    assertThat(count("reviewed_commands where kind='AUTOGEN'")).isOne()
    assertThat(count("autogen_days")).isZero()
    assertThat(count("employee_links")).isZero()
    assertThat(count("user_dpms where source='AUTOGEN'")).isZero()
  }
}

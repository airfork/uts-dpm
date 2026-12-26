package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class AutogenControllerTest : PairedCommands() {
  @Test
  fun staffCanReviewButNoOneCanBypassRegistration() {
    request(daily, code = 401, token = null)
    request(preview, code = 401, token = null)
    val driver = login("driver@example.invalid")
    request(daily, code = 403, token = driver)
    request(preview, code = 403, token = driver)
    request("$daily/requests", code = 403, token = driver)
    request("$daily/requests", "{}", code = 403, token = driver)
    val batch = request(preview)
    assertThat(batch["state"].asText()).isEqualTo("PREVIEW")
    assertThat(batch["rows"].size()).isEqualTo(20)
    assertThat(batch["excluded"]).isEqualTo(mapper.readTree("""{"unpublished":1,"nonBlock":1,"unmapped":1}"""))
    for (handle in listOf("manager", "supervisor", "analyst")) {
      val token = login("$handle@example.invalid")
      request(daily, code = 410, token = token)
      assertThat(request(preview, token = token)).isEqualTo(batch)
      request(catalog, code = 403, token = token)
      request("$catalog/requests", "{}", code = 403, token = token)
    }
    // A removed route may dispatch to /error, which requires its own authentication.
    assertThat(send("$daily/submit", "", admin).statusCode()).isIn(401, 404, 405)
    assertThat(count("user_dpms where source='AUTOGEN'")).isZero()
    assertThat(count("autogen_days")).isZero()
  }

  @Test
  fun typedChoicesAndExactFeedAreRequiredAndCancellationStopsDelayedExecution() {
    val batch = request(preview)
    val input = selectRay(batch)
    val choice = input["choices"][0]["person"] as ObjectNode
    choice.put("id", 8.1)
    request("$daily/requests", envelope(input), 400)
    choice.put("id", 8)
    val forged = input.deepCopy()
    (forged["batch"]["rows"][0] as ObjectNode).put("notes", "Unreviewed note")
    request("$daily/requests", envelope(forged), 412)
    val missing = input.deepCopy().apply { putArray("choices") }
    request("$daily/requests", envelope(missing), 400)
    assertThat(count("submission_request_keys")).isZero()
    val id = UUID.randomUUID()
    val path = register(daily, input, id = id)
    assertThat(request("$daily/requests").single()["input"]).isEqualTo(input)
    val other = login("supervisor@example.invalid")
    request(path, code = 404, token = other)
    for (action in listOf("execute", "cancel", "ack")) {
      request("$path/$action", "", 404, other)
      request("$path/$action", "{}", 400)
    }
    val canceled = request("$path/cancel", "")
    rejected(canceled, "CANCELED")
    assertThat(request("$path/execute", "")).isEqualTo(canceled)
    assertThat(request("$daily/requests", envelope(input, id))).isEqualTo(canceled)
    assertThat(count("autogen_days")).isZero()
    assertThat(count("employee_links")).isZero()
  }

  @Test
  fun changingAnExistingLinkRequiresAdminAtRegistrationAndAtCommit() {
    db.update("insert into employee_links(company,employee_id,user_id) values (?,'ray',9)",
        request(preview)["company"].asText())
    val batch = request(preview)
    assertThat(batch["rows"][0]["person"]["id"].intValue()).isEqualTo(9)
    val input = selectRay(batch)
    val supervisor = login("supervisor@example.invalid")
    request("$daily/requests", envelope(input), 400, supervisor)
    val first = register(daily, input)
    db.update("update user_roles set role_id=4 where user_id=1")
    val demoted = login("test@account.com")
    rejected(request("$first/execute", "", token = demoted), "INVALID")
    assertThat(count("employee_links where user_id=9")).isOne()
    assertThat(count("autogen_days")).isZero()

    db.update("update user_roles set role_id=1 where user_id=1")
    val second = register(daily, input)
    val result = request("$second/execute", "")
    assertThat(result["status"].asText()).isEqualTo("APPLIED")
    assertThat(count("employee_links where user_id=8")).isOne()
    assertThat(count("user_dpms where source='AUTOGEN' and user_id=8")).isEqualTo(20)
    val shared = request(preview, token = supervisor)
    assertThat(shared).isEqualTo(result["result"])
    assertThat(shared.toString()).doesNotContain("Alex Kim", "requestId", "choices")
    assertThat(shared["rows"].all { it["person"]["id"].asInt() == 8 && it["suggestions"].size() == 0 }).isTrue()
  }

  @Test
  fun competingStaffCannotClaimTheSameDayAndWinningReceiptSurvivesRestartAndMidnight() {
    repeat(11) { server.advanceHour() }
    admin = login("test@account.com")
    val supervisor = login("supervisor@example.invalid")
    val input = selectRay(request(preview))
    val id = UUID.randomUUID()
    val winner = register(daily, input, id = id)
    val loser = register(daily, input, supervisor)
    server.feed.mode = "feed-offline"
    request("$winner/execute", "", 503)
    assertThat(request(winner)["status"].asText()).isEqualTo("REGISTERED")
    assertThat(count("autogen_days")).isZero()
    server.feed.mode = "feed-default"
    val receipt = request("$winner/execute", "")
    assertThat(receipt["status"].asText()).isEqualTo("APPLIED")
    val result = receipt["result"]
    assertThat(result["state"].asText()).isEqualTo("COMPLETE")
    assertThat(result["day"].asText()).isEqualTo("2026-12-25")
    assertThat(result["submittedAt"].asText()).isEqualTo("2026-12-26T04:00:00Z")
    db.update("update dpms set name='Changed after submission', points=0 where w2w_color_id is not null")
    db.update("delete from auto_submissions")
    server.feed.mode = "feed-offline"
    server.restart()
    assertThat(request(preview, token = supervisor)).isEqualTo(result)
    request(winner, code = 404, token = supervisor)
    val lost = request("$loser/execute", "", token = supervisor)
    rejected(lost, "COMPLETE")
    assertThat(lost.toString()).doesNotContain(id.toString())
    server.advanceHour()
    admin = login("test@account.com")
    assertThat(request("$winner/execute", "")).isEqualTo(receipt)
    assertThat(request("$daily/requests", envelope(input, id))).isEqualTo(receipt)
    assertThat(count("autogen_days")).isOne()
    assertThat(count("autogen_markers")).isOne()
    assertThat(count("user_dpms where source='AUTOGEN' and not approved and not ignored " +
        "and original_suggestion=points and type_name <> 'Changed after submission'")).isEqualTo(20)
  }

  @Test
  fun deletingAuthorPreservesBatchAndDeletingRecipientErasesPrivateDataButKeepsTheDay() {
    val supervisor = login("supervisor@example.invalid")
    val input = selectRay(request(preview))
    val winner = register(daily, input, supervisor)
    val pending = register(daily, input)
    val result = request("$winner/execute", "", token = supervisor)["result"]

    fun delete(id: Int, handle: String) {
      val path = "admin-jobs/${UUID.randomUUID()}"
      request("$path/register", """{"kind":"DELETE","targetId":$id}""")
      val job = request("$path/execute", """{"confirmation":"$handle@example.invalid"}""")
      assertThat(job["status"].asText()).isEqualTo("APPLIED")
    }
    delete(7, "supervisor")
    assertThat(count("reviewed_commands where owner_id=7")).isZero()
    assertThat(request(preview)).isEqualTo(result)
    assertThat(count("user_dpms where source='AUTOGEN' and author_id=7 and create_id is null")).isEqualTo(20)
    delete(8, "driver")
    request(pending, code = 404)
    assertThat(count("employee_links")).isZero()
    assertThat(count("reviewed_commands")).isZero()
    assertThat(count("user_dpms where source='AUTOGEN'")).isZero()
    assertThat(count("autogen_batches")).isZero()
    assertThat(count("autogen_days")).isOne()
    assertThat(request(preview)["state"].asText()).isEqualTo("LEGACY")
    val id = pending.substringAfterLast('/')
    request("admin-jobs/$id/register", """{"kind":"RESET"}""", 409)
  }

  @Test
  fun aLargeChangedFeedRequiresFreshReviewAndAnExplicitChoiceBetweenPeopleNamedAlexKim() {
    val initial = register(daily, selectRay(request(preview)))
    server.feed.mode = "feed-change"
    rejected(request("$initial/execute", ""), "STALE")
    val changed = request(preview)["rows"]
    assertThat(changed.single { it["shiftId"].asText() == "s1" }["start"].asText()).isEqualTo("0630")
    assertThat(changed.single { it["shiftId"].asText() == "s2" }["employeeId"].asText()).isEqualTo("alex")
    server.feed.mode = "feed-large"
    val batch = request(preview)
    assertThat(batch["rows"].size()).isEqualTo(120)
    val alex = batch["rows"].single { it["employeeId"].asText() == "alex" }
    assertThat(alex.has("person")).isFalse()
    assertThat(alex["suggestions"].map { it["label"].asText() })
        .containsExactlyInAnyOrder("Account #9", "Account #10")
    val input = selectRay(batch)
    request("$daily/requests", envelope(input), 400)
    val choice = input.withArray("choices").addObject().put("employeeId", "alex")
    choice.set<JsonNode>("person", alex["suggestions"].single { it["id"].asInt() == 9 })
    val path = register(daily, input)
    val outcome = request("$path/execute", "")
    assertThat(outcome["status"].asText()).isEqualTo("APPLIED")
    assertThat(count("user_dpms where source='AUTOGEN' and user_id=8")).isEqualTo(119)
    assertThat(count("user_dpms where source='AUTOGEN' and user_id=9 and notes=''")).isOne()
    assertThat(count("user_dpms where source='AUTOGEN' and start_time='23:00' and end_time='01:00'")).isOne()
    assertThat(outcome["result"].toString()).doesNotContain("Account #10")
  }
}

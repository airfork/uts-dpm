package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.paired.LoopbackOnly
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.http.HttpClient
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ManualControllerTest {
  // MockMvc never performs the container's error dispatch. Only a real server
  // shows whether a refusal reaches the client or becomes a login challenge.
  @Test
  fun refusalsKeepTheirStatusInsteadOfChallengingACurrentSession() {
    PairedServer(port = 0).use { server ->
      server.start()
      HttpClient.newBuilder().proxy(LoopbackOnly).build().use { client ->
        val http = ReportHttp(server, client)
        val staff = http.token("supervisor@example.invalid")
        val manual = "dpms/manual/${UUID.randomUUID()}"
        val input = """{"recipientId":8,"groupId":1,"groupRevision":0,"typeId":3,"typeRevision":0,
            "date":"2026-12-24","block":"EB4","location":"OFF","startTime":"0900","endTime":"1000","notes":""}"""
        fun status(route: String, body: String, token: String = staff) = http.send(route, token, body).statusCode()

        assertThat(status("$manual/register", input)).isEqualTo(200)
        assertThat(status("$manual/register", input.replace("EB4", "EB5"))).isEqualTo(409)
        assertThat(status("$manual/acknowledge", "")).isEqualTo(409)
        assertThat(status("$manual/execute", """{"override":true}""")).isEqualTo(409)
        assertThat(status("$manual/execute", "{")).isEqualTo(400)
        val decision = "dpms/decisions/${UUID.randomUUID()}/register"
        assertThat(status(decision, "{", http.token("manager@example.invalid"))).isEqualTo(400)
        assertThat(http.send("auth/session", staff).statusCode()).isEqualTo(200)
      }
    }
  }
}

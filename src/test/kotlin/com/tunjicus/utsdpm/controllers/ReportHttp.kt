package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.springframework.http.ContentDisposition

internal const val ALL_DPMS = """{"report":"DPMS","basis":"CREATED","range":"ALL"}"""
internal const val USERS = """{"report":"USERS"}"""
private const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

internal class ReportHttp(private val server: PairedServer, private val client: HttpClient) {
  private val mapper = ObjectMapper()

  fun send(route: String, token: String?, json: String? = null): HttpResponse<ByteArray> {
    val port = server.context.environment.getRequiredProperty("local.server.port")
    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$route")).timeout(Duration.ofSeconds(30))
    if (token != null) builder.header("Authorization", "Bearer $token")
    if (json != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json))
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
  }

  fun token(email: String): String {
    val login = send("auth/login", null, """{"username":"$email","password":"testAccount"}""")
    assertThat(login.statusCode()).isEqualTo(200)
    return mapper.readTree(login.body())["token"].asText()
  }

  fun preview(token: String, filter: String): JsonNode {
    val response = send("datagen/preview", token, filter)
    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
    val result = mapper.readTree(response.body())
    assertThat(result["filter"]).isEqualTo(mapper.readTree(filter))
    return result
  }

  fun download(token: String?, preview: JsonNode, filter: String = preview["filter"].toString()) =
      send("datagen/download", token, """{"snapshotId":${preview["snapshotId"]},"filter":$filter}""")

  fun workbook(response: HttpResponse<ByteArray>, preview: JsonNode): XSSFWorkbook {
    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
    assertThat(response.headers().firstValue("Content-Type").orElse("")).isEqualTo(XLSX)
    val disposition = ContentDisposition.parse(response.headers().firstValue("Content-Disposition").orElseThrow())
    assertThat(disposition.isAttachment).isTrue()
    assertThat(disposition.filename).isEqualTo(preview["filename"].asText())
    return XSSFWorkbook(response.body().inputStream())
  }

  fun rejected(response: HttpResponse<ByteArray>, status: Int) {
    assertThat(response.statusCode()).describedAs(response.uri().path).isEqualTo(status)
    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
    assertThat(response.headers().firstValue("Content-Disposition")).isEmpty()
    assertThat(response.headers().firstValue("Content-Type").orElse("")).doesNotContain(XLSX, "octet-stream")
    assertThat(response.body()).isEmpty()
  }
}

internal fun PairedServer.reviewedWorkbook(client: HttpClient, token: String, filter: String = ALL_DPMS): XSSFWorkbook? {
  val api = ReportHttp(this, client)
  val preview = api.preview(token, filter)
  if (preview["count"].intValue() == 0) return null
  return api.workbook(api.download(token, preview), preview)
}

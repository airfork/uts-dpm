package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.tunjicus.utsdpm.configs.AppProperties
import com.tunjicus.utsdpm.exceptions.AutogenException
import com.tunjicus.utsdpm.models.AssignedShifts
import com.tunjicus.utsdpm.models.Shift
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

// An application interceptor always returns a synthetic response, before DNS or transport.
internal fun readSyntheticShifts(body: String, code: Int = 200) = readSyntheticShifts(body.toResponseBody(), code)

internal fun readSyntheticShifts(body: ResponseBody, code: Int = 200): List<Shift> {
  val mapper = jacksonObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
  val client = OkHttpClient.Builder().addInterceptor { call ->
    assertThat(call.request().url.queryParameter("start_date")).isEqualTo("12/25/2026")
    assertThat(call.request().url.queryParameter("end_date")).isEqualTo("12/25/2026")
    Response.Builder().request(call.request()).protocol(Protocol.HTTP_1_1).code(code)
        .message("Synthetic").body(body).build()
  }.build()
  val clock = Clock.fixed(Instant.parse("2026-12-26T03:00:00Z"), ZoneOffset.UTC)
  return RealShiftProvider(AppProperties("", "", "", "fixture", ""), mapper, clock, client)
      .getAssignedShifts()
}

class RealShiftProviderTest {
  @Test
  fun preservesSourceIdentityAndFields() {
    val shifts = readSyntheticShifts("""{"AssignedShiftList":[{
      "PUBLISHED":"Y","FIRST_NAME":"Lee","LAST_NAME":"Example","POSITION_NAME":"[6]",
      "START_DATE":"12/25/2026","END_DATE":"12/26/2026","START_TIME":"8pm","END_TIME":"2:00am",
      "DESCRIPTION":"OFF - {  test  }","COLOR_ID":14,"SHIFT_ID":"001","W2W_EMPLOYEE_ID":67,
      "UNUSED":"ignored"
    }]}""")
    assertThat(shifts).containsExactly(Shift("Y", "Lee", "Example", "12/25/2026", "12/26/2026",
        "8pm", "2:00am", "OFF - {  test  }", "14", "[6]", "001", "67"))
    assertThat(readSyntheticShifts(jacksonObjectMapper().writeValueAsString(AssignedShifts(shifts)))).isEqualTo(shifts)
  }

  @Test
  fun unassignedIdentityIsReviewableButCorruptValuesAreUnavailable() {
    val body = """{"AssignedShiftList":[{
      "PUBLISHED":"Y","FIRST_NAME":"Lee","LAST_NAME":"Example","POSITION_NAME":"[6]",
      "START_DATE":"12/25/2026","END_DATE":"12/25/2026","START_TIME":"8am","END_TIME":"10am",
      "DESCRIPTION":"OFF","COLOR_ID":"14","W2W_EMPLOYEE_ID":null
    }]}"""
    val row = readSyntheticShifts(body).single()
    assertThat(row.employeeId).isEmpty()
    assertThat(row.shiftId).isEmpty()
    for (bad in listOf(body.replace("OFF", "BAD\\u0000"), body.replace("null", "true"),
        body.replace("null", "12.7"))) {
      assertThatThrownBy { readSyntheticShifts(bad) }.isInstanceOf(AutogenException::class.java)
    }
  }

  @Test
  fun rejectsInvalidBytesInTheDeclaredCharset() {
    val body = """{"AssignedShiftList":[{
      "PUBLISHED":"Y","FIRST_NAME":"Lee","LAST_NAME":"Example","POSITION_NAME":"[6]",
      "START_DATE":"12/25/2026","END_DATE":"12/25/2026","START_TIME":"8am","END_TIME":"10am",
      "DESCRIPTION":"OFF {café}","COLOR_ID":"14","SHIFT_ID":"1","W2W_EMPLOYEE_ID":"2"
    }]}"""
    // A single Latin-1 byte isn't valid UTF-8. Do not write a replacement character into notes.
    val bytes = body.toByteArray(Charsets.ISO_8859_1)
    val response = bytes.toResponseBody("application/json; charset=utf-8".toMediaType())
    assertThatThrownBy { readSyntheticShifts(response) }.isInstanceOf(AutogenException::class.java)
  }

  @Test
  fun honorsTheCharsetDeclaredByTheFeed() {
    val body = """{"AssignedShiftList":[{
      "PUBLISHED":"Y","FIRST_NAME":"José","LAST_NAME":"Muñoz","POSITION_NAME":"[6]",
      "START_DATE":"12/25/2026","END_DATE":"12/25/2026","START_TIME":"8am","END_TIME":"10am",
      "DESCRIPTION":"OFF","COLOR_ID":"14","SHIFT_ID":"1","W2W_EMPLOYEE_ID":"2"
    }]}"""
    for (charset in listOf("utf-8", "iso-8859-1", "windows-1252")) {
      // The media type both encodes the synthetic body and declares its charset.
      val shift = readSyntheticShifts(body.toResponseBody("application/json; charset=$charset".toMediaType())).single()
      assertThat(shift.firstName to shift.lastName).describedAs(charset).isEqualTo("José" to "Muñoz")
    }
  }

  @Test
  fun distinguishesEmptyFeedFromUnavailability() {
    assertThat(readSyntheticShifts("""{"AssignedShiftList":[]}""")).isEmpty()
    for (bad in listOf("null", "{}", "error", """{"AssignedShiftList":null}""",
        """{"AssignedShiftList":[null]}""", """{"AssignedShiftList":[],"AssignedShiftList":[]}""")) {
      assertThatThrownBy { readSyntheticShifts(bad) }.isInstanceOf(AutogenException::class.java)
    }
    assertThatThrownBy { readSyntheticShifts("""{"AssignedShiftList":[]}""", 503) }.isInstanceOf(AutogenException::class.java)
  }
}

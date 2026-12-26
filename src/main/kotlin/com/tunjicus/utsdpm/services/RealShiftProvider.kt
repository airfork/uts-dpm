package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.CoercionAction
import com.fasterxml.jackson.databind.cfg.CoercionInputShape
import com.fasterxml.jackson.databind.type.LogicalType
import com.tunjicus.utsdpm.configs.AppProperties
import com.tunjicus.utsdpm.exceptions.AutogenException
import com.tunjicus.utsdpm.models.AssignedShifts
import com.tunjicus.utsdpm.models.Shift
import java.io.IOException
import java.io.InputStreamReader
import java.time.format.DateTimeFormatter
import okhttp3.OkHttpClient
import okhttp3.Request
import org.slf4j.LoggerFactory
import org.springframework.web.util.UriComponentsBuilder

class RealShiftProvider(
    private val appProperties: AppProperties,
    objectMapper: ObjectMapper,
    private val clock: java.time.Clock = java.time.Clock.system(TimeService.ZONE_ID),
    private val client: OkHttpClient = OkHttpClient(),
) : ShiftProvider {

  // IDs may arrive as decimal strings or integers. Boolean and fractional
  // values must never be coerced into a reusable employee or shift identity.
  private val reader = objectMapper.copy().apply {
    coercionConfigFor(LogicalType.Textual)
        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
  }.readerFor(AssignedShifts::class.java)
      .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  override fun getAssignedShifts(): List<Shift> {
    val today = DATE_FORMATTER.format(java.time.LocalDate.now(clock.withZone(TimeService.ZONE_ID)))
    val url =
        UriComponentsBuilder.fromUriString(ASSIGNED_SHIFT_URL)
            .queryParam("start_date", today)
            .queryParam("end_date", today)
            .queryParam("key", appProperties.w2wKey)
            .toUriString()

    LOGGER.debug("Fetching shifts from When2Work API for date: {}", today)
    val request = Request.Builder().url(url).build()
    try {
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw AutogenException("Assigned shifts unavailable")
        // Keep Jackson's Unicode detection for the default JSON encoding.
        // A strict decoder rejects bad bytes instead of changing a driver's name or notes.
        val charset = response.body.contentType()?.charset() ?: Charsets.UTF_8
        val stream = response.body.byteStream()
        val feed = if (charset == Charsets.UTF_8) {
          reader.readValue<AssignedShifts?>(stream)
        } else {
          reader.readValue<AssignedShifts?>(InputStreamReader(stream, charset.newDecoder()))
        } ?: throw AutogenException("Missing shift list")
        return feed.shifts.requireNoNulls()
      }
    } catch (_: IOException) {
      // Transport and parser details may contain the key or private shift data.
      throw AutogenException("Assigned shifts unavailable")
    } catch (_: IllegalArgumentException) {
      throw AutogenException("Invalid shift list")
    }
  }

  companion object {
    private val LOGGER = LoggerFactory.getLogger(RealShiftProvider::class.java)
    private const val ASSIGNED_SHIFT_URL =
        "https://www7.whentowork.com/cgi-bin/w2wG.dll/api/AssignedShiftList"
    private val DATE_FORMATTER = DateTimeFormatter.ofPattern("MM/dd/yyyy")
  }
}

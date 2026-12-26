package com.tunjicus.utsdpm.models

import com.tunjicus.utsdpm.dtos.BatchMapping
import com.tunjicus.utsdpm.dtos.BatchPerson
import com.tunjicus.utsdpm.dtos.BatchRow
import com.tunjicus.utsdpm.helpers.FormatHelpers
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

/** Interpret source fields for review. Invalid shifts stay visible but cannot be submitted. */
object AutogenDpm {
  private val feedDate = DateTimeFormatter.ofPattern("M/d/uuuu", Locale.US)
      .withResolverStyle(ResolverStyle.STRICT)
  private val feedTime = Regex("""([0-9]{1,2})(?::([0-9]{2}))?\s*(am|pm)?""", RegexOption.IGNORE_CASE)

  private fun date(value: String): LocalDate? = try {
    LocalDate.parse(value.trim(), feedDate)
  } catch (_: DateTimeParseException) {
    null
  }

  private fun time(value: String): LocalTime? {
    val (h, m, suffix) = feedTime.matchEntire(value.trim())?.destructured ?: return null
    val hour = h.toInt()
    val minute = m.toIntOrNull() ?: 0
    if (minute > 59) return null
    if (suffix.isEmpty()) return if (hour <= 23 && m.isNotEmpty()) LocalTime.of(hour, minute) else null
    if (hour !in 1..12) return null
    return LocalTime.of(hour % 12 + if (suffix.equals("pm", true)) 12 else 0, minute)
  }

  private fun validNotes(text: String): Boolean {
    val open = text.indexOf('{')
    val close = text.indexOf('}')
    return (open == -1 && close == -1) ||
        (open >= 0 && close > open && open == text.lastIndexOf('{') && close == text.lastIndexOf('}'))
  }

  fun parseDescription(description: String): Pair<String, String> {
    val prefix = description.substringBefore('{').trimStart()
    val location = if (prefix.startsWith("[")) "OTR" else prefix.takeWhile { !it.isWhitespace() }
    val notes = if (validNotes(description)) description.substringAfter('{', "").substringBefore('}') else ""
    return location to notes
  }

  fun review(
      shift: Shift,
      day: LocalDate,
      mapping: BatchMapping,
      duplicate: Boolean,
      claimed: Boolean,
      person: BatchPerson?,
      suggestions: List<BatchPerson>,
  ): BatchRow {
    val (location, notes) = parseDescription(shift.description)
    val startDate = date(shift.startDate)
    val endDate = date(shift.endDate)
    val start = time(shift.startTime)
    val end = time(shift.endTime)
    val issues = buildList {
      if (shift.shiftId.isBlank() || shift.shiftId.trim() != shift.shiftId) {
        add("Missing or invalid shift ID in WhenToWork.")
      } else if (duplicate) add("Duplicate shift ID ${shift.shiftId} in WhenToWork.")
      if (claimed) add("This shift was already submitted.")
      if (shift.employeeId.isBlank() || shift.employeeId.trim() != shift.employeeId)
        add("Missing or invalid employee ID in WhenToWork.")
      if (startDate != day) add("The shift must start on $day.")
      if (start == null || end == null) {
        add("Check the start and end times in WhenToWork.")
      } else if (endDate != (if (end > start) day else day.plusDays(1))) {
        add("Check the end date and times in WhenToWork.")
      }
      if (!validNotes(shift.description)) add("Use a single pair of braces around the note in WhenToWork.")
      if (shift.block.codePointCount(0, shift.block.length) > 20) add("Block exceeds 20 characters.")
      if (location.codePointCount(0, location.length) > 10) add("Location exceeds 10 characters.")
    }
    return BatchRow(
        shiftId = shift.shiftId, employeeId = shift.employeeId, sourceName = shift.name,
        startDate = startDate?.toString() ?: shift.startDate,
        endDate = endDate?.toString() ?: shift.endDate,
        description = shift.description, block = shift.block,
        start = start?.let { FormatHelpers.outboundDpmTime(it) } ?: shift.startTime,
        end = end?.let { FormatHelpers.outboundDpmTime(it) } ?: shift.endTime,
        location = location, notes = notes, mapping = mapping, issues = issues,
        person = person, suggestions = suggestions)
  }
}

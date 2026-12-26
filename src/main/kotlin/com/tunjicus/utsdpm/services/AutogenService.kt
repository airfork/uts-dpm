package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.Batch
import com.tunjicus.utsdpm.dtos.BatchInput
import com.tunjicus.utsdpm.dtos.Excluded
import com.tunjicus.utsdpm.models.Shift
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
class AutogenService(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val provider: ShiftProvider,
    private val preview: BatchPreview,
) {
  private fun today() = clock.instant().atZone(TimeService.ZONE_ID).toLocalDate()

  // The remote feed cannot participate in the database transaction. Fetch once just
  // before locking, then rebuild from this response and the locked local state.
  @Transactional(propagation = Propagation.NEVER)
  fun fetch(): List<Shift> = try {
    provider.getAssignedShifts()
  } catch (_: Exception) {
    // Provider exceptions can include the URL, credentials or source data.
    throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
  }

  // Read the durable day reservation even after auto_submissions cleanup. A
  // timestamp alone proves neither completeness nor the contents of a batch.
  fun completed(day: LocalDate): Batch? = db.query("""
      select b.snapshot, (select max(submitted) from autogen_markers where day=d.day) as submitted
      from autogen_days d left join autogen_batches b using(day) where d.day=?
  """, { rs, _ ->
    rs.getString("snapshot")?.let { mapper.readValue(it, Batch::class.java) } ?: Batch(
        day = day.toString(), state = "LEGACY", submittedAt = rs.getTimestamp("submitted")?.toInstant()?.toString(),
        company = "", revision = 0, fingerprint = "", rows = emptyList(), excluded = Excluded(0, 0, 0),
        issues = emptyList(), mappings = emptyList())
  }, day).singleOrNull()

  fun current(shifts: List<Shift>): Batch {
    val day = today()
    return completed(day) ?: preview.build(day, shifts)
  }

  // ReviewedCommands holds the roster, command and catalog locks through apply.
  // The client may choose an account for a new employee, never supply event facts.
  @Transactional(propagation = Propagation.MANDATORY)
  fun validate(input: BatchInput, shifts: List<Shift>, admin: Boolean): String? {
    val day = today()
    val batch = input.batch
    if (batch.day != day.toString()) return "DAY_CHANGED"
    if (completed(day) != null) return "COMPLETE"
    if (preview.build(day, shifts) != batch) return "STALE"
    if (batch.rows.isEmpty() || batch.issues.isNotEmpty() || batch.rows.any { it.issues.isNotEmpty() })
      return "INVALID"

    val choices = input.choices.associate { it.employeeId to it.person }
    val employees = batch.rows.associate { it.employeeId to it.person }
    if (choices.size != input.choices.size || !employees.keys.containsAll(choices.keys)) return "INVALID"
    if (employees.any { (id, linked) ->
          if (linked == null) id !in choices
          else id in choices && (!admin || linked == choices[id])
        }) return "INVALID"
    if (choices.isNotEmpty()) {
      val people = preview.people()
      if (choices.values.any { people[it.id] != it }) return "STALE"
    }
    return null
  }

  @Transactional(propagation = Propagation.MANDATORY)
  fun apply(input: BatchInput, ownerId: Int): Batch {
    // PostgreSQL rounds nanoseconds on binding. At midnight that could reserve
    // the wrong day, so truncate first and use this single instant throughout.
    val instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
    val day = instant.atZone(TimeService.ZONE_ID).toLocalDate()
    if (input.batch.day != day.toString()) throw DayChangedException()
    val submitted = Timestamp.from(instant)
    val choices = input.choices.associate { it.employeeId to it.person }
    val result = input.batch.copy(
        state = "COMPLETE", submittedAt = instant.toString(),
        rows = input.batch.rows.map { row ->
          row.copy(person = requireNotNull(choices[row.employeeId] ?: row.person), suggestions = emptyList())
        })
    check(result.rows.isNotEmpty())

    // The existing reservation trigger enforces uniqueness across legacy and
    // redesigned writers. Any failure rolls back the reservation and all rows.
    check(db.update("insert into auto_submissions(submitted) values (?)", submitted) == 1)
    if (input.choices.isNotEmpty()) {
      val linked = db.update("""
          insert into employee_links(company, employee_id, user_id)
          select ?, choice->>'employeeId', (choice->'person'->>'id')::integer
          from jsonb_array_elements(?::jsonb) choice
          on conflict (company, employee_id) do update set user_id=excluded.user_id
      """, result.company, mapper.writeValueAsString(input.choices))
      check(linked == input.choices.size) { "Incomplete employee links" }
    }

    // Project events from the exact snapshot we persist. A set insert returns
    // a definitive row count, including when a trigger silently skips a row.
    // Database triggers freeze authorship and the original group/type labels.
    val snapshot = mapper.writeValueAsString(result)
    val claimed = db.update("""
        insert into autogen_shifts(company, shift_id, day)
        select ?, item->>'shiftId', ? from jsonb_array_elements(?::jsonb->'rows') item
    """, result.company, day, snapshot)
    check(claimed == result.rows.size) { "Incomplete AutoGen shift reservations" }
    val inserted = db.update("""
        insert into user_dpms
            (create_id, user_id, dpm_id, date, block, location, start_time, end_time, notes,
             points, original_suggestion, created_at, source, disposition)
        select ?, (item->'person'->>'id')::integer, (item->'mapping'->>'typeId')::integer,
               ?, item->>'block', item->>'location', (item->>'start')::time, (item->>'end')::time,
               item->>'notes', (item->'mapping'->>'points')::smallint,
               (item->'mapping'->>'points')::smallint, ?, 'AUTOGEN', 'PENDING'
        from jsonb_array_elements(?::jsonb->'rows') item
    """, ownerId, day, submitted, snapshot)
    check(inserted == result.rows.size) { "Incomplete AutoGen batch" }
    val recipients = result.rows.map { it.person!!.id }.distinct()
    check(db.update("""
        insert into autogen_batches(day, snapshot, account_ids) values (?, ?::jsonb, ?::integer[])
    """, day, snapshot, recipients.joinToString(",", "{", "}")) == 1)
    if (today() != day) throw DayChangedException()
    return result
  }
}

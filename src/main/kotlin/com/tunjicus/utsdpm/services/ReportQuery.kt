package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ReportData
import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.dtos.ReportPreview
import com.tunjicus.utsdpm.dtos.ReportRow
import com.tunjicus.utsdpm.dtos.ReportSample
import com.tunjicus.utsdpm.helpers.FormatHelpers
import com.tunjicus.utsdpm.helpers.MiscHelpers
import com.tunjicus.utsdpm.security.UserPrincipal
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
class ReportQuery(private val db: JdbcTemplate) {
  private val zone = TimeService.ZONE_ID
  private val timestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd_HHmmss").withZone(zone)

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  fun capture(owner: UserPrincipal, id: UUID, filter: ReportFilter, at: Instant): ReportData {
    val scope = scope(owner)
    if (scope.role !in listOf("ADMIN", "ANALYST", "MANAGER") ||
        scope.role != AuthService.getRole(owner.authorities)) {
      throw AccessDeniedException("Report unavailable")
    }

    val bounds = bounds(filter, at.atZone(zone).toLocalDate())
    val selection = selection(scope, filter, bounds)
    val weight = estimate(scope, selection)
    val members = members(scope)
    val rows = db.query(selection.sql + " order by " + selection.order,
        { row, _ -> read(row, filter.report == "USERS") }, *selection.args)

    val preview = ReportPreview(
        snapshotId = id, filter = filter, from = bounds.from?.toString(), to = bounds.to?.toString(),
        scope = if (scope.manager) "MY_DRIVERS" else "ALL",
        asOf = at.toString(), expiresAt = at.plusSeconds(300).toString(), count = rows.size,
        filename = filename(scope, filter, bounds, at), columns = ReportWorkbook.columns(filter.report),
        sample = sample(rows),
    )
    return ReportData(preview, rows, scope.role, members, scope.revision, weight)
  }

  // The caller revalidates the cached owner and holds its release locks through the write.
  fun authorize(owner: UserPrincipal, data: ReportData) {
    val scope = scope(owner)
    if (scope.role != AuthService.getRole(owner.authorities) || scope.role != data.role ||
        scope.revision != data.ownerRevision || members(scope, data.members.size + 1) != data.members) {
      throw ResponseStatusException(HttpStatus.CONFLICT)
    }
  }

  private data class Scope(val role: String, val revision: Long, val owner: Int) {
    val manager = role == "MANAGER"
    val predicate = if (manager) "u.managerid=?" else "true"
    val args = if (manager) arrayOf(owner) else emptyArray()
  }

  private fun scope(owner: UserPrincipal): Scope = db.query("""
      select coalesce(r.name, 'DRIVER') as role, u.report_revision
      from users u left join user_roles ur on ur.user_id=u.id left join roles r using (role_id)
      where u.id=? and u.enabled and u.changed and u.credential_revision=?
  """, { row, _ -> Scope(row.getString("role"), row.getLong("report_revision"), owner.accountId) },
      owner.accountId, owner.credentialRevision).singleOrNull()
      ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

  // Include accounts without matching events. On recheck, one extra member proves staleness.
  private fun members(scope: Scope, limit: Int = Int.MAX_VALUE): Map<Int, Long> = db.query("""
      select u.id, u.report_revision from users u where ${scope.predicate} limit ?
  """, { row, _ -> row.getInt(1) to row.getLong(2) }, *scope.args, limit).toMap()

  private data class Bounds(val from: LocalDate? = null, val to: LocalDate? = null)

  private fun bounds(filter: ReportFilter, today: LocalDate): Bounds {
    val first = today.withDayOfMonth(1)
    return when (filter.range) {
      null, "ALL" -> Bounds()
      "LAST_30" -> Bounds(today.minusDays(29), today)
      "THIS_MONTH" -> Bounds(first, today)
      "LAST_MONTH" -> Bounds(first.minusMonths(1), first.minusDays(1))
      "CUSTOM" -> Bounds(filter.from?.let(LocalDate::parse), filter.to?.let(LocalDate::parse))
      else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    }
  }

  private data class Selection(
      val sql: String, val args: Array<out Any>, val order: String, val text: List<String>,
  )

  private fun selection(scope: Scope, filter: ReportFilter, bounds: Bounds): Selection {
    val names = listOf("firstname", "lastname")
    if (filter.report == "USERS") {
      return Selection("""
          select u.id, u.firstname, u.lastname, u.points, m.firstname || ' ' || m.lastname as manager
          from users u left join users m on m.id=u.managerid where ${scope.predicate}
      """, scope.args, "u.lastname, u.firstname, u.id", names + "manager")
    }

    val created = filter.basis == "CREATED"
    val column = if (created) "d.created_at" else "d.date"
    val predicates = mutableListOf(scope.predicate)
    val args = mutableListOf<Any>(*scope.args)
    fun bound(day: LocalDate): Any = if (created) day.atStartOfDay(zone).toOffsetDateTime() else day
    bounds.from?.let {
      predicates += "$column >= ?"
      args += bound(it)
    }
    bounds.to?.let {
      predicates += "$column < ?"
      args += bound(it.plusDays(1))
    }
    return Selection("""
        select u.id, u.firstname, u.lastname, d.points, d.block, d.location, d.start_time, d.end_time,
               d.date, d.type_name, d.notes, d.approved, d.ignored, d.disposition, d.created_at,
               d.author_name, d.author_id
        from users u join user_dpms d on d.user_id=u.id where ${predicates.joinToString(" and ")}
    """, args.toTypedArray(), "$column desc, d.user_dpm_id desc",
        names + listOf("block", "location", "type_name", "notes", "disposition", "author_name"))
  }

  // Same snapshot and predicates as the fetch. Budget fixed overhead for preview, map entries
  // and row objects, then allow two JVM bytes per source byte for all variable-length text.
  private fun estimate(scope: Scope, selection: Selection): Long {
    val count = db.queryForObject("select count(*) from users u where ${scope.predicate}",
        Long::class.java, *scope.args)!!
    val text = selection.text.joinToString(" + ") { "coalesce(octet_length($it), 0)::bigint" }
    val bytes = db.queryForObject("""
        select coalesce(sum(768 + 2 * ($text)), 0) from (${selection.sql}) matches
    """, Long::class.java, *selection.args)!!
    val weight = 8192 + 160 * count + bytes
    if (weight > MAX_REPORT_WEIGHT) throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY)
    return weight
  }

  private fun read(row: ResultSet, users: Boolean): ReportRow {
    val id = row.getInt("id")
    val first = row.getString("firstname")
    val last = row.getString("lastname")
    val points = row.getObject("points", Int::class.javaObjectType)
    if (users) return ReportRow(id, first, last, points, manager = row.getString("manager"))
    return ReportRow(
        id, first, last, points,
        block = row.getString("block"), location = row.getString("location"),
        start = FormatHelpers.outboundDpmTime(row.getObject("start_time", LocalTime::class.java)),
        end = FormatHelpers.outboundDpmTime(row.getObject("end_time", LocalTime::class.java)),
        service = row.getObject("date", LocalDate::class.java), type = row.getString("type_name"),
        notes = row.getString("notes"), created = row.getTimestamp("created_at").toInstant(),
        status = MiscHelpers.generateDpmStatusMessage(
            row.getBoolean("approved"), row.getBoolean("ignored"), row.getString("disposition")),
        submitter = row.getString("author_name"), submitterId = row.getObject("author_id", Int::class.javaObjectType),
    )
  }

  private fun sample(rows: List<ReportRow>): List<ReportSample> {
    fun ReportRow.name() = "${firstName.trim()} ${lastName.trim()}".trim()
    return rows.take(5).map { row ->
      val name = row.name()
      val collision = rows.any { it.id != row.id && it.name().equals(name, ignoreCase = true) }
      ReportSample(
          name = name, id = row.id.takeIf { collision }, points = row.points, manager = row.manager,
          service = row.service?.toString(), created = row.created?.atZone(zone)?.toLocalDate()?.toString(),
          type = row.type, status = row.status,
      )
    }
  }

  private fun filename(scope: Scope, filter: ReportFilter, bounds: Bounds, at: Instant): String {
    val audience = if (scope.manager) "my-drivers" else "all-users"
    if (filter.report == "USERS") return "User-balances-$audience-${timestamp.format(at)}-ET.xlsx"
    val dates = if (filter.range == "ALL") "all-dates" else "${bounds.from ?: "start"}_to_${bounds.to ?: "end"}"
    return "DPMs-$audience-${filter.basis!!.lowercase()}-$dates.xlsx"
  }
}

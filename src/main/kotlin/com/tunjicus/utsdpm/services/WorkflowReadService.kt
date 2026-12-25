package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.HistoryRow
import com.tunjicus.utsdpm.dtos.PersonalBalance
import com.tunjicus.utsdpm.dtos.PersonalHistory
import com.tunjicus.utsdpm.dtos.ReviewQueue
import com.tunjicus.utsdpm.dtos.ReviewRow
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

object HistoryWindow {
  fun cutoff(clock: Clock): Instant = cutoff(clock.instant())

  fun cutoff(instant: Instant): Instant =
      instant.atZone(TimeService.ZONE_ID).minusMonths(6).toInstant()
}

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class WorkflowReadService(private val db: JdbcTemplate, private val clock: Clock) {
  private val timeFormat = DateTimeFormatter.ofPattern("HHmm")

  // Resolve access in the same database snapshot as assignments, amounts and event revisions.
  private fun role(accountId: Int): String = db.queryForList("""
      select coalesce(r.name, 'DRIVER')
      from users u left join user_roles ur on ur.user_id=u.id left join roles r using (role_id)
      where u.id=? and u.enabled and u.changed
  """, String::class.java, accountId).singleOrNull() ?: throw AccessDeniedException("Account unavailable")

  fun queue(accountId: Int): ReviewQueue {
    val admin = when (role(accountId)) {
      "ADMIN" -> true
      "MANAGER" -> false
      else -> throw AccessDeniedException("Review unavailable")
    }
    val now = clock.instant()
    val cutoff = HistoryWindow.cutoff(now)
    val rows = db.query("""
        with roster as (
          select id, managerid, revision, points, trim(trim(firstname) || ' ' || trim(lastname)) as driver
          from users
        ), recipients as (
          select *, count(*) over (partition by lower(driver)) > 1 as ambiguous from roster
        )
        select d.*, u.driver, u.ambiguous, u.points as balance, u.revision as account_revision,
               u.managerid=? as assigned
        from user_dpms d join recipients u on u.id=d.user_id
        where (? or u.managerid=?) and d.approved is not true and d.ignored is not true
          and (d.disposition is null or d.disposition='PENDING')
        order by d.created_at, d.user_dpm_id
    """, { row, _ ->
      val id = row.getInt("user_id")
      val created = row.getTimestamp("created_at").toInstant()
      ReviewRow(
          event = event(row, created),
          recipientId = id,
          driver = row.getString("driver"),
          distinguishingLabel = if (row.getBoolean("ambiguous")) "Account #$id" else null,
          suggestion = row.getObject("original_suggestion", Int::class.javaObjectType),
          balance = row.getObject("balance", Int::class.javaObjectType),
          eventRevision = row.getLong("revision"),
          accountRevision = row.getLong("account_revision"),
          assignedToMe = row.getBoolean("assigned"),
          agedOut = created < cutoff,
      )
    }, accountId, admin, accountId)
    return ReviewQueue(now.toString(), rows)
  }

  fun history(accountId: Int): PersonalHistory {
    role(accountId)
    val cutoff = HistoryWindow.cutoff(clock)
    // PostgreSQL stores microseconds. Round up so binding a nanosecond instant never admits an older row.
    val lowerBound = cutoff.plusNanos(999).truncatedTo(ChronoUnit.MICROS)
    val rows = db.query("""
        select * from user_dpms
        where user_id=? and approved and ignored is not true
          and (disposition is null or disposition='APPROVED') and created_at>=?
        order by created_at desc, user_dpm_id desc
    """, { row, _ -> event(row, row.getTimestamp("created_at").toInstant()) },
        accountId, Timestamp.from(lowerBound))
    return PersonalHistory(cutoff.toString(), rows)
  }

  fun balance(accountId: Int): PersonalBalance =
      db.query("""
          select u.points, trim(trim(m.firstname) || ' ' || trim(m.lastname)) as manager, m.username
          from users u
          left join users m on m.id=u.managerid and m.enabled and exists (
              select 1 from user_roles ur join roles r using (role_id)
              where ur.user_id=m.id and r.name in ('ADMIN', 'MANAGER')
          )
          where u.id=? and u.enabled and u.changed
      """, { row, _ ->
        PersonalBalance(
            checkNotNull(row.getObject("points", Int::class.javaObjectType)),
            row.getString("manager"), row.getString("username"))
      }, accountId).singleOrNull() ?: throw AccessDeniedException("Account unavailable")

  private fun event(row: ResultSet, created: Instant) = HistoryRow(
      id = row.getInt("user_dpm_id"),
      typeName = row.getString("type_name"),
      groupName = row.getString("group_name"),
      points = row.getObject("points", Int::class.javaObjectType),
      date = row.getObject("date", LocalDate::class.java).toString(),
      createdAt = created.toString(),
      block = row.getString("block"),
      location = row.getString("location"),
      startTime = row.getObject("start_time", LocalTime::class.java).format(timeFormat),
      endTime = row.getObject("end_time", LocalTime::class.java).format(timeFormat),
      notes = row.getString("notes"),
      authorName = row.getString("author_name"),
      source = row.getString("source"),
  )
}

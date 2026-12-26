package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.RosterDecision
import com.tunjicus.utsdpm.dtos.RosterDirectory
import com.tunjicus.utsdpm.dtos.RosterEvent
import com.tunjicus.utsdpm.dtos.RosterHistory
import com.tunjicus.utsdpm.dtos.RosterPerson
import com.tunjicus.utsdpm.security.UserPrincipal
import java.sql.ResultSet
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class RosterReadService(private val db: JdbcTemplate) {
  private val timeFormat = DateTimeFormatter.ofPattern("HHmm")

  fun directory(caller: UserPrincipal) = RosterDirectory(people(caller, null))

  fun history(caller: UserPrincipal, id: Int): RosterHistory? {
    val person = people(caller, id).singleOrNull() ?: return null
    val decisions = db.query("""
        select event_id, actor_id, decision, decided_at, adjustment
        from decision_effects where recipient_id=?
        order by event_id, decided_at, decision
    """, { row, _ ->
      row.getInt("event_id") to RosterDecision(
          row.getInt("actor_id"), row.getString("decision"),
          row.getTimestamp("decided_at").toInstant().toString(), row.getInt("adjustment"))
    }, id).groupBy({ it.first }, { it.second })
    val rows = db.query("""
        select * from user_dpms where user_id=?
        order by created_at desc, user_dpm_id desc
    """, { row, _ ->
      val eventId = row.getInt("user_dpm_id")
      val effects = decisions[eventId].orEmpty()
      RosterEvent(
          id = eventId,
          typeName = row.getString("type_name"),
          groupName = row.getString("group_name"),
          points = row.getObject("points", Int::class.javaObjectType),
          date = row.getObject("date", LocalDate::class.java).toString(),
          createdAt = row.getTimestamp("created_at").toInstant().toString(),
          block = row.getString("block"),
          location = row.getString("location"),
          startTime = row.getObject("start_time", LocalTime::class.java).format(timeFormat),
          endTime = row.getObject("end_time", LocalTime::class.java).format(timeFormat),
          notes = row.getString("notes"),
          authorName = row.getString("author_name"),
          source = row.getString("source"),
          status = status(row),
          suggestion = row.getObject("original_suggestion", Int::class.javaObjectType),
          // Keep any later reversal separate. Flags alone don't prove an amount was applied.
          applied = effects.firstOrNull { it.decision == "APPROVE" || it.decision == "DENY" }?.adjustment,
          decisions = effects,
      )
    }, id)
    return RosterHistory(person, rows)
  }

  private fun status(row: ResultSet): String {
    val disposition = row.getString("disposition")
    val approved = row.getBoolean("approved")
    val ignored = row.getBoolean("ignored")
    return when {
      disposition == "DENIED" -> "Denied"
      disposition == "REVERSED" -> "Reversed"
      disposition == "CLOSED" -> "Closed"
      disposition == "HIDDEN" || (ignored && approved) -> "Hidden"
      !ignored && approved && (disposition == null || disposition == "APPROVED") -> "Approved"
      !ignored && !approved && (disposition == null || disposition == "PENDING") -> "Pending"
      else -> "Closed · reason unavailable"
    }
  }

  private fun people(caller: UserPrincipal, id: Int?): List<RosterPerson> {
    // The filter may have loaded the account before a password or role change.
    // Recheck its principal in the same snapshot as membership, balances and history.
    val role = db.queryForList("""
        select r.name from users u join user_roles ur on ur.user_id=u.id join roles r using (role_id)
        where u.id=? and u.enabled and u.changed and u.credential_revision=?
          and r.name in ('ADMIN', 'MANAGER')
    """, String::class.java, caller.accountId, caller.credentialRevision).singleOrNull()
    if (role == null || role != AuthService.getRole(caller.authorities)) {
      throw AccessDeniedException("Roster unavailable")
    }
    val admin = role == "ADMIN"
    return db.query("""
        with names as (
          select id, trim(trim(firstname) || ' ' || trim(lastname)) as name from users
        ), labels as (
          select *, count(*) over (partition by lower(name)) > 1 as ambiguous from names
        ), pending as (
          select user_id, count(*) as total from user_dpms
          where approved is not true and ignored is not true
            and (disposition is null or disposition='PENDING')
          group by user_id
        )
        select l.*, u.points, u.managerid, u.fulltime, coalesce(r.name,'DRIVER') as role,
               coalesce(d.total,0) as pending,
               case when viewer.admin then u.username end as email,
               case when viewer.admin then u.revision end as revision,
               case when viewer.admin then u.enabled and coalesce(r.name in ('ADMIN','MANAGER'), false) end as eligible
        from users u join labels l using (id)
        left join user_roles ur on ur.user_id=u.id left join roles r using (role_id)
        left join pending d on d.user_id=u.id
        cross join (select ?::boolean as admin) viewer
        where (viewer.admin or u.managerid=?) and u.id=coalesce(?,u.id)
        order by lower(l.name), u.id
    """, { row, _ ->
      val personId = row.getInt("id")
      val managerId = row.getInt("managerid")
      RosterPerson(
          id = personId,
          name = row.getString("name").ifBlank { "Account #$personId" },
          distinguishingLabel = if (row.getBoolean("ambiguous") && row.getString("name").isNotBlank()) "Account #$personId" else null,
          points = row.getObject("points", Int::class.javaObjectType),
          pending = row.getInt("pending"),
          role = row.getString("role").lowercase().replaceFirstChar { it.titlecase() },
          managerId = managerId,
          assignedToMe = managerId == caller.accountId,
          fullTime = row.getBoolean("fulltime"),
          email = row.getString("email"),
          revision = row.getObject("revision", Long::class.javaObjectType),
          eligible = row.getObject("eligible", Boolean::class.javaObjectType),
      )
    }, admin, caller.accountId, id)
  }
}

package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.Batch
import com.tunjicus.utsdpm.dtos.BatchInput
import com.tunjicus.utsdpm.dtos.Catalog
import com.tunjicus.utsdpm.dtos.CatalogInput
import com.tunjicus.utsdpm.models.Shift
import com.tunjicus.utsdpm.security.UserPrincipal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

enum class ReviewKind(val inputType: Class<*>, val resultType: Class<*>) {
  CATALOG(CatalogInput::class.java, Catalog::class.java),
  AUTOGEN(BatchInput::class.java, Batch::class.java)
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ReviewedCommand(
    val requestId: UUID,
    val status: String,
    val reason: String?,
    val input: Any,
    val resolvedAt: String?,
    val result: Any?,
)

class DayChangedException : RuntimeException()

@Service
class ReviewedCommands(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val catalog: CatalogService,
    private val autogen: AutogenService,
    transactions: PlatformTransactionManager,
) {
  private val reads = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    isReadOnly = true
  }
  private val writes = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  // Do not hold a transaction across a provider call. An unavailable feed may
  // race a prior execution, cancellation, day rollover or another submitter.
  // Recheck authoritative facts first, including on the error path.
  private fun fetch(): List<Shift>? = try {
    autogen.fetch()
  } catch (error: ResponseStatusException) {
    if (error.statusCode != HttpStatus.SERVICE_UNAVAILABLE) throw error
    null
  }

  fun current(owner: UserPrincipal, kind: ReviewKind): Any {
    if (kind == ReviewKind.CATALOG) return read(owner, kind) { catalog.current() }
    val day = today()
    readOptional(owner, kind) { autogen.completed(day) }?.let { return it }
    val shifts = fetch()
    return read(owner, kind) {
      val now = today()
      autogen.completed(now) ?: run {
        if (now != day) stale()
        autogen.current(shifts ?: unavailable())
      }
    }
  }

  fun list(owner: UserPrincipal, kind: ReviewKind) = read(owner, kind) {
    db.query("""
        select * from reviewed_commands where owner_id=? and kind=?
          and acknowledged_at is null order by seq desc
    """, ::fromRow, owner.accountId, kind.name)
  }

  fun lookup(owner: UserPrincipal, kind: ReviewKind, id: UUID) =
      read(owner, kind) { find(owner, kind, id) ?: throw NoSuchElementException() }

  fun register(owner: UserPrincipal, kind: ReviewKind, id: UUID, input: Any): ReviewedCommand {
    require(kind.inputType.isInstance(input))
    val shifts = if (input is BatchInput) {
      val prior = readOptional(owner, kind) {
        val existing = find(owner, kind, id)
        if (existing != null) return@readOptional replay(existing, input)
        if (db.queryForObject("""
            select exists(select from submission_request_keys where owner_id=? and request_id=?)
        """, Boolean::class.java, owner.accountId, id) == true) conflict()
        checkOpen(owner, kind)
        if (closed(input) != null) stale()
        null
      }
      if (prior != null) return prior
      fetch()
    } else null

    return write(owner, kind, id, registering = true) { existing, admin ->
      if (existing != null) return@write replay(existing, input)
      checkOpen(owner, kind)
      when (validate(input, shifts, admin)) {
        null -> Unit
        "INVALID" -> throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        else -> stale()
      }
      // Include suggestions and displaced assignments in the cleanup index.
      // The public committed snapshot separately indexes only final recipients.
      val accounts = buildSet {
        if (input is BatchInput) {
          input.choices.forEach { add(it.person.id) }
          input.batch.rows.forEach { row ->
            row.person?.let { add(it.id) }
            row.suggestions.forEach { add(it.id) }
          }
        }
      }
      db.query("""
          insert into reviewed_commands(owner_id, request_id, kind, input, account_ids)
          values (?, ?, ?, ?::jsonb, ?::integer[]) returning *
      """, ::fromRow, owner.accountId, id, kind.name, mapper.writeValueAsString(input),
          accounts.joinToString(",", "{", "}")).single()
    }
  }

  fun execute(owner: UserPrincipal, kind: ReviewKind, id: UUID): ReviewedCommand {
    val shifts = if (kind == ReviewKind.AUTOGEN) {
      val prior = readOptional(owner, kind) {
        val command = find(owner, kind, id) ?: throw NoSuchElementException()
        if (command.status == "REGISTERED" && closed(command.input as BatchInput) == null) null
        else command
      }
      when {
        prior == null -> fetch()
        prior.status != "REGISTERED" -> return prior
        else -> null // Already closed. Resolve under the write lock.
      }
    } else null

    return try {
      write(owner, kind, id) { prior, admin ->
        val command = prior ?: throw NoSuchElementException()
        if (command.status != "REGISTERED") return@write command
        val input = command.input
        val reason = validate(input, shifts, admin)
        if (reason != null) return@write finish(owner, id, reason)
        val result = when (input) {
          is CatalogInput -> catalog.apply(input)
          is BatchInput -> autogen.apply(input, owner.accountId)
          else -> error("Unsupported command")
        }
        val outcome = finish(owner, id, null, result)
        if (input is BatchInput && input.batch.day != today().toString()) throw DayChangedException()
        outcome
      }
    } catch (_: DayChangedException) {
      // The whole attempt (including every pending event) has rolled back.
      // Persist the rejection without overwriting a competing terminal outcome.
      write(owner, kind, id) { prior, _ ->
        val command = prior ?: throw NoSuchElementException()
        if (command.status != "REGISTERED") command
        else finish(owner, id, closed(command.input as BatchInput) ?: "DAY_CHANGED")
      }
    }
  }

  fun cancel(owner: UserPrincipal, kind: ReviewKind, id: UUID) = write(owner, kind, id) { prior, _ ->
    val command = prior ?: throw NoSuchElementException()
    if (command.status == "REGISTERED") finish(owner, id, "CANCELED") else command
  }

  fun acknowledge(owner: UserPrincipal, kind: ReviewKind, id: UUID) = write(owner, kind, id) { prior, _ ->
    val command = prior ?: throw NoSuchElementException()
    if (command.status == "REGISTERED") conflict()
    db.update("""
        update reviewed_commands set acknowledged_at=? where owner_id=? and request_id=?
          and acknowledged_at is null
    """, Timestamp.from(clock.instant()), owner.accountId, id)
    command
  }

  private fun today(): LocalDate = clock.instant().atZone(TimeService.ZONE_ID).toLocalDate()

  private fun closed(input: BatchInput): String? {
    val day = try {
      LocalDate.parse(input.batch.day).also { require(it.year in 1..9999) }
    } catch (_: DateTimeParseException) {
      throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    }
    return when {
      autogen.completed(day) != null -> "COMPLETE"
      day != today() -> "DAY_CHANGED"
      else -> null
    }
  }

  private fun validate(input: Any, shifts: List<Shift>?, admin: Boolean) = when (input) {
    is CatalogInput -> catalog.validate(input)
    is BatchInput -> closed(input) ?: autogen.validate(input, shifts ?: unavailable(), admin)
    else -> error("Unsupported command")
  }

  private fun checkOpen(owner: UserPrincipal, kind: ReviewKind) {
    if (db.queryForObject("""
        select exists(select from reviewed_commands where owner_id=? and kind=? and status='REGISTERED')
    """, Boolean::class.java, owner.accountId, kind.name) == true) conflict()
  }

  private fun replay(prior: ReviewedCommand, input: Any): ReviewedCommand {
    if (prior.input != input) conflict()
    return prior
  }

  private fun finish(owner: UserPrincipal, id: UUID, reason: String?, result: Any? = null): ReviewedCommand =
      db.query("""
          update reviewed_commands set status=?, reason=?, resolved_at=?, result=?::jsonb
            where owner_id=? and request_id=? and status='REGISTERED' returning *
      """, ::fromRow, if (reason == null) "APPLIED" else "REJECTED", reason, Timestamp.from(clock.instant()),
          result?.let { mapper.writeValueAsString(it) }, owner.accountId, id).single()

  private fun find(owner: UserPrincipal, kind: ReviewKind, id: UUID, lock: Boolean = false) =
      db.query("select * from reviewed_commands where owner_id=? and kind=? and request_id=?" +
          if (lock) " for update" else "", ::fromRow, owner.accountId, kind.name, id).singleOrNull()

  private fun fromRow(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int): ReviewedCommand {
    val kind = ReviewKind.valueOf(row.getString("kind"))
    return ReviewedCommand(row.getObject("request_id", UUID::class.java), row.getString("status"),
        row.getString("reason"), mapper.readValue(row.getString("input"), kind.inputType),
        row.getTimestamp("resolved_at")?.toInstant()?.toString(),
        row.getString("result")?.let { mapper.readValue(it, kind.resultType) })
  }

  private fun <T : Any> read(owner: UserPrincipal, kind: ReviewKind, block: () -> T): T =
      checkNotNull(readOptional(owner, kind, block))

  private fun <T : Any> readOptional(owner: UserPrincipal, kind: ReviewKind, block: () -> T?): T? =
      reads.execute {
        authorize(owner, kind)
        block()
      }

  private fun write(owner: UserPrincipal, kind: ReviewKind, id: UUID, registering: Boolean = false,
      block: (ReviewedCommand?, Boolean) -> ReviewedCommand): ReviewedCommand = checkNotNull(writes.execute {
    db.execute("select pg_advisory_xact_lock(11706,1)")
    // Other workflows reserve request identities before taking account locks.
    val reserved = registering && db.update("""
        insert into submission_request_keys (owner_id, request_id) values (?, ?) on conflict do nothing
    """, owner.accountId, id) == 1
    db.queryForList("select id from users order by id for update", Int::class.javaObjectType)
    val admin = authorize(owner, kind)
    val prior = find(owner, kind, id, lock = true)
    if (registering && !reserved && prior == null) conflict()
    db.queryForObject("select revision from catalog_revision where id=1 for update", Long::class.java)
    block(prior, admin)
  })

  private fun authorize(owner: UserPrincipal, kind: ReviewKind): Boolean {
    val role = db.queryForList("""
        select r.name from users u join user_roles ur on ur.user_id=u.id join roles r using (role_id)
        where u.id=? and u.enabled and u.changed and u.credential_revision=?
    """, String::class.java, owner.accountId, owner.credentialRevision).singleOrNull()
    if (role == "ADMIN") return true
    if (kind == ReviewKind.AUTOGEN && role in setOf("ANALYST", "MANAGER", "SUPERVISOR")) return false
    throw AccessDeniedException("Review unavailable")
  }

  private fun stale(): Nothing = throw ResponseStatusException(HttpStatus.PRECONDITION_FAILED)
  private fun unavailable(): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
  private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT)
}

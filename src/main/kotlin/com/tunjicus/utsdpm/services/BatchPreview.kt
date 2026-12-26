package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.Batch
import com.tunjicus.utsdpm.dtos.BatchMapping
import com.tunjicus.utsdpm.dtos.BatchPerson
import com.tunjicus.utsdpm.dtos.Catalog
import com.tunjicus.utsdpm.dtos.Excluded
import com.tunjicus.utsdpm.helpers.BlockComparator
import com.tunjicus.utsdpm.models.AutogenDpm
import com.tunjicus.utsdpm.models.Shift
import com.tunjicus.utsdpm.models.name
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

@Service
class BatchPreview(
    private val db: JdbcTemplate,
    private val catalogService: CatalogService,
    private val mapper: ObjectMapper,
    @param:Value("\${app.w2w-company:uts}") val company: String,
) {
  init {
    require(company.isNotBlank()) { "Configure the WhenToWork company identifier." }
  }

  // Every account is eligible. Only expose exact suggestions, linked recipients
  // and distinguishing labels, never the roster or account email addresses.
  fun people(): Map<Int, BatchPerson> = db.query("""
      select id, name, count(*) over (partition by lower(name)) as matches
      from (select id, trim(trim(firstname) || ' ' || trim(lastname)) as name from users) roster
      order by id
  """) { rs, _ ->
    val id = rs.getInt("id")
    BatchPerson(id, rs.getString("name"), if (rs.getInt("matches") > 1) "Account #$id" else null)
  }.associateBy { it.id }

  // A configured but unusable target is a setup error, not an ordinary exclusion.
  private fun mappings(catalog: Catalog, broken: MutableMap<String, String>): Map<String, BatchMapping> {
    val colors = catalog.colors.associateBy { it.id }
    val active = linkedMapOf<String, BatchMapping>()
    for (orphan in catalog.orphans) {
      broken[orphan.code] = "${orphan.color} points to an inactive type or group."
    }
    for (group in catalog.groups) {
      for (type in group.types) {
        val color = colors[type.colorId ?: continue] ?: error("Unknown catalog color")
        val code = color.code
        when {
          code.isBlank() || !color.active -> broken[code] = "${color.name} is unavailable."
          code in active -> broken[code] = "Multiple DPM types use color code $code."
          type.points !in -50..50 -> broken[code] = "${group.name} / ${type.name} needs a suggestion from −50 to +50."
          else -> active[code] = BatchMapping(code, color.name, type.id!!, group.id!!,
              group.name, type.name, type.points)
        }
      }
    }
    return active - broken.keys
  }

  // The caller provides either a consistent read snapshot or the locked state
  // and a just-fetched feed. No remote work or writes occur here.
  fun build(day: LocalDate, shifts: List<Shift>): Batch {
    val catalog = catalogService.current()
    val broken = linkedMapOf<String, String>()
    val mappings = mappings(catalog, broken)
    val affected = mutableMapOf<String, Int>()
    val eligible = mutableListOf<Shift>()
    var unpublished = 0
    var nonBlock = 0
    var unmapped = 0
    var unknown = 0
    for (shift in shifts) {
      when {
        shift.published.equals("N", true) -> unpublished++
        !shift.published.equals("Y", true) -> unknown++
        !shift.block.startsWith("[") -> nonBlock++
        shift.colorId in broken -> affected.merge(shift.colorId, 1, Int::plus)
        shift.colorId !in mappings -> unmapped++
        else -> eligible.add(shift)
      }
    }
    val issues = broken.map { (code, reason) ->
      "$reason Affected shifts: ${affected[code] ?: 0}. Ask an admin to review DPM types."
    }.toMutableList()
    if (unknown > 0) issues.add("Check the publication status of $unknown shifts in WhenToWork.")

    // Check the durable company-scoped claims, including prior service days.
    // A moved shift cannot be sent twice even after its old receipt is removed.
    val claimed = db.queryForList("""
        select shift_id from autogen_shifts where company=? and shift_id=any(?::text[])
    """, String::class.java, company, eligible.map { it.shiftId }.toTypedArray()).toSet()
    val counts = shifts.groupingBy { it.shiftId }.eachCount()
    val people = people()
    val byName = people.values.groupBy { it.name.lowercase() }
    val links = db.query("select employee_id, user_id from employee_links where company=?",
        { rs, _ -> rs.getString(1) to people.getValue(rs.getInt(2)) }, company).toMap()

    eligible.sortWith(BlockComparator())
    val rows = eligible.map { shift ->
      val person = links[shift.employeeId]
      val suggestions = if (person == null && shift.name.isNotBlank())
        byName[shift.name.lowercase()].orEmpty() else emptyList()
      AutogenDpm.review(shift, day, mappings.getValue(shift.colorId),
          duplicate = counts.getValue(shift.shiftId) > 1, claimed = shift.shiftId in claimed,
          person = person, suggestions = suggestions)
    }
    val batch = Batch(day = day.toString(), state = "PREVIEW", company = company,
        revision = catalog.revision, fingerprint = "", rows = rows,
        excluded = Excluded(unpublished, nonBlock, unmapped), issues = issues,
        mappings = mappings.values.toList())
    // Include raw values that can differ even when the formatted times match.
    // Registration and execution compare the complete server-built batch.
    val digest = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(listOf(batch, eligible)))
    return batch.copy(fingerprint = HexFormat.of().formatHex(digest))
  }
}

package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.models.DpmGroupOrder
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class CatalogService(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
  private val named = NamedParameterJdbcTemplate(db)

  // A legacy install can have incomplete ordering. Ignore retired IDs and
  // append unlisted active rows in ID order on both the editor and entry form.
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  fun activeGroups(): List<GetDpmGroupDto> {
    val saved = db.queryForList(
        "select dpm_order from dpm_order order by updated_at desc, dpm_order_id desc limit 1",
        String::class.java).firstOrNull()
    val order = saved?.let { mapper.readValue<List<DpmGroupOrder>>(it) }.orEmpty()
        .associate { it.group to it.dpms }
    val types = db.query("""
        select d.*, c.hex_code from dpms d left join w2w_colors c using (w2w_color_id)
        where d.active order by dpm_id
    """) { rs, _ ->
      val color = rs.getString("hex_code")?.let {
        GetDpmTypeDto.DpmColor(rs.getInt("w2w_color_id"), it)
      }
      rs.getInt("dpm_group_id") to GetDpmTypeDto(rs.getInt("dpm_id"), rs.getString("name"),
          rs.getInt("points"), color, revision = rs.getLong("revision"))
    }.groupBy({ it.first }, { it.second })
    val groups = db.query("select * from dpm_groups where active order by dpm_group_id") { rs, _ ->
      val id = rs.getInt("dpm_group_id")
      val sorted = inSavedOrder(types[id].orEmpty(), order[id].orEmpty()) { it.id }
      GetDpmGroupDto(rs.getString("group_name"), sorted, id, revision = rs.getLong("revision"))
    }
    return inSavedOrder(groups, order.keys) { it.id!! }
  }

  private fun <T> inSavedOrder(rows: List<T>, order: Collection<Int>, id: (T) -> Int): List<T> {
    val remaining = rows.associateByTo(linkedMapOf(), id)
    return order.mapNotNull { remaining.remove(it) } + remaining.values
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  fun current(): Catalog {
    val revision = db.queryForObject("select revision from catalog_revision where id=1", Long::class.java)!!
    val groups = activeGroups().map { group ->
      CatalogGroup(group.id, group.groupName, group.dpms.map {
        CatalogType(it.id, it.name, it.points, it.dpmColor?.colorId)
      })
    }
    val colors = db.query("select * from w2w_colors order by color_name, w2w_color_id") { rs, _ ->
      CatalogColor(rs.getInt("w2w_color_id"), rs.getString("color_name"),
          rs.getString("hex_code"), rs.getString("color_code"), rs.getBoolean("active"))
    }
    // A retired legacy row can still carry the only configured target for a
    // color. Surface the loss in review before the save clears those mappings.
    val orphans = db.query("""
        select c.color_code,c.color_name,d.dpm_id,g.dpm_group_id,g.group_name,d.name,d.points
        from dpms d join dpm_groups g using (dpm_group_id) join w2w_colors c using (w2w_color_id)
        where c.active and not (d.active and g.active) and not exists (
            select from dpms t join dpm_groups a using (dpm_group_id) join w2w_colors b using (w2w_color_id)
            where t.active and a.active and b.active and b.color_code=c.color_code)
        order by d.dpm_id
    """) { rs, _ ->
      BatchMapping(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
          rs.getString(5), rs.getString(6), rs.getInt(7))
    }
    return Catalog(revision, groups, colors, orphans)
  }

  // ReviewedCommands locks catalog_revision before validation, on both
  // registration and execution. Never accept an edited comparison baseline.
  fun validate(input: CatalogInput): String? {
    if (input.revision != input.base.revision || input.base != current()) return "STALE"
    val base = input.base
    val groups = base.groups.map { it.id }.toSet()
    val types = base.groups.flatMap { it.types }.associateBy { it.id }
    val colors = base.colors.associateBy { it.id }
    val groupIds = mutableSetOf<Int>()
    val typeIds = mutableSetOf<Int>()
    val codes = mutableSetOf<String>()
    val groupNames = mutableSetOf<String>()
    if (input.groups.size !in 1..50) return "INVALID"
    for (group in input.groups) {
      if (group.id != null && (group.id !in groups || !groupIds.add(group.id))) return "INVALID"
      if (!groupNames.accept(group.name, 500) || group.types.size !in 1..100) return "INVALID"
      val names = mutableSetOf<String>()
      for (type in group.types) {
        if (type.id != null && (type.id !in types || !typeIds.add(type.id))) return "INVALID"
        if (!names.accept(type.name, 255)) return "INVALID"
        val previous = types[type.id]
        if (type.points !in -50..50 && type.points != previous?.points) return "INVALID"
        if (type.colorId != null) {
          val color = colors[type.colorId] ?: return "INVALID"
          if ((!color.active || color.code.isBlank()) && color.id != previous?.colorId) return "INVALID"
          if (!codes.add(color.code)) return "INVALID"
        }
      }
    }
    return null
  }

  private fun MutableSet<String>.accept(raw: String, limit: Int): Boolean {
    val name = raw.trim()
    return name.length in 1..limit && '\u0000' !in name && add(name.lowercase())
  }

  // Updating only changed rows prevents a reorder from invalidating a
  // supervisor's otherwise unchanged type and group revisions.
  @Transactional(propagation = Propagation.MANDATORY)
  fun apply(input: CatalogInput): Catalog {
    // The command coordinator already holds this lock. Guard this write
    // boundary independently against a stale caller as well.
    val locked = db.queryForObject("select revision from catalog_revision where id=1 for update",
        Long::class.java)
    check(locked == input.revision && input.revision == input.base.revision)
    val groups = input.base.groups.associateBy { it.id }
    val types = input.base.groups.flatMap { group ->
      group.types.map { it.id to (group.id to it) }
    }.toMap()
    val order = input.groups.map { group ->
      val name = group.name.trim()
      val id = group.id ?: db.queryForObject(
          "insert into dpm_groups(group_name) values (?) returning dpm_group_id", Int::class.java, name)!!
      if (group.id != null && groups[id]?.name != name) {
        db.update("update dpm_groups set group_name=?, updated_at=now() where dpm_group_id=?", name, id)
      }
      val typeIds = group.types.map { type ->
        val trimmed = type.name.trim()
        if (type.id == null) {
          db.queryForObject("""
              insert into dpms(dpm_group_id,name,points,w2w_color_id) values(?,?,?,?) returning dpm_id
          """, Int::class.java, id, trimmed, type.points, type.colorId)!!
        } else {
          if (types[type.id] != (id to type.copy(name = trimmed))) {
            db.update("""
                update dpms set dpm_group_id=?,name=?,points=?,w2w_color_id=?,updated_at=now() where dpm_id=?
            """, id, trimmed, type.points, type.colorId, type.id)
          }
          type.id
        }
      }
      DpmGroupOrder(id, typeIds)
    }

    named.update("""
        update dpms set active=false,w2w_color_id=null,updated_at=now()
        where (active or w2w_color_id is not null) and dpm_id not in (:ids)
    """, mapOf("ids" to order.flatMap { it.dpms }))
    named.update("""
        update dpm_groups set active=false,updated_at=now() where active and dpm_group_id not in (:ids)
    """, mapOf("ids" to order.map { it.group }))

    val json = mapper.writeValueAsString(order)
    val updated = db.update("""
        update dpm_order set dpm_order=?,updated_at=greatest(updated_at, now())
        where dpm_order_id=(select dpm_order_id from dpm_order order by updated_at desc,dpm_order_id desc limit 1)
    """, json)
    if (updated == 0) db.update("insert into dpm_order(dpm_order) values(?)", json)
    return current()
  }
}

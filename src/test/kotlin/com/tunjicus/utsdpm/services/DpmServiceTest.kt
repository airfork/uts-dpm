package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.exceptions.DpmNotFoundException
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import java.io.File
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile

@Testcontainers
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate", "app.autogen-mock-enabled=true"])
@Transactional
class DpmServiceTest {
  companion object {
    @Container
    @JvmStatic
    val pg = PostgreSQLContainer<Nothing>("postgres:16-alpine").apply {
      withCopyFileToContainer(
          MountableFile.forHostPath(File("db_scripts").absolutePath), "/docker-entrypoint-initdb.d")
    }

    @DynamicPropertySource
    @JvmStatic
    fun datasource(properties: DynamicPropertyRegistry) {
      properties.add("spring.datasource.url") { pg.jdbcUrl }
      properties.add("spring.datasource.username") { pg.username }
      properties.add("spring.datasource.password") { pg.password }
    }
  }

  @Autowired lateinit var db: JdbcTemplate
  @Autowired lateinit var commands: ReviewedCommands
  @Autowired lateinit var users: UserRepository
  @Autowired lateinit var manual: DpmService
  @Autowired lateinit var catalog: CatalogService

  private val coverage = CatalogType(name = "Coverage", points = -7)
  private val day = CatalogGroup(name = "Day", types = listOf(CatalogType(name = "Late", points = 9), coverage))
  private val night = CatalogGroup(name = "Night", types = listOf(coverage))

  private fun Catalog.stage(vararg edits: CatalogGroup) =
      CatalogInput(revision = revision, groups = edits.toList(), base = this)

  private fun save(input: CatalogInput): Catalog {
    assertThat(catalog.validate(input)).isNull()
    return catalog.apply(input).also {
      assertThat(it).isEqualTo(catalog.current())
      assertThat(it.revision).isGreaterThan(input.revision)
    }
  }

  @Test
  fun `identical signed types retain separate identities and mappings through reordered saves and moves`() {
    val initial = catalog.current()
    val color = initial.colors.first { it.active }
    val before = save(initial.stage(day, night.copy(types = listOf(coverage.copy(colorId = color.id)))))
    val (morning, evening) = before.groups
    val original = morning.types.last()
    val mapped = evening.types.single()
    assertThat(original.id).isNotEqualTo(mapped.id)
    val reordered = save(before.stage(evening, morning.copy(types = morning.types.reversed())))
    val manualOrder = manual.getDpmGroupList()
    assertThat(manualOrder.map { it.groupName }).containsExactly("Night", "Day")
    assertThat(manualOrder[0].dpms.single().id).isEqualTo(mapped.id)
    assertThat(manualOrder[1].dpms.map { it.id }).containsExactly(original.id, morning.types.first().id)
    val moved = save(reordered.stage(
        evening.copy(types = listOf(original)),
        morning.copy(name = "Morning", types = listOf(mapped, morning.types.first()))))
    assertThat(moved.groups.first().types.single()).isEqualTo(original)
    assertThat(moved.groups.last().id).isEqualTo(morning.id)
    assertThat(moved.groups.last().types.first()).isEqualTo(mapped)
    val next = save(moved.stage(evening.copy(types = listOf(original.copy(colorId = color.id)))))
    assertThat(next.groups.single().types.single()).isEqualTo(original.copy(colorId = color.id))
    assertThat(db.queryForMap("select active, w2w_color_id from dpms where dpm_id=?", mapped.id))
        .containsEntry("active", false).containsEntry("w2w_color_id", null)
    assertThat(db.queryForObject("select active from dpm_groups where dpm_group_id=?", Boolean::class.java, morning.id))
        .isFalse()
    assertThat(catalog.validate(next.stage(morning))).isEqualTo("INVALID")
    assertThat(catalog.validate(next.stage(evening))).isEqualTo("INVALID")
    val removed = save(next.stage(evening.copy(types = listOf(original))))
    assertThat(removed.groups.single().types.single()).isEqualTo(original)
    assertThat(removed.orphans).isEmpty()
    assertThat(db.queryForList("select dpm_id from dpms where w2w_color_id is not null")).isEmpty()
  }

  @Test
  fun `rename and sign change invalidate manual review while snapshots survive even retirement`() {
    val first = save(catalog.current().stage(day, night))
    val group = first.groups.first()
    val late = group.types.first()
    val selected = manual.getDpmGroupList().first()
    val request = PostDpmDto("Jane Doe", "10", "12/24/2026", late.id, "OFF", "1000", "1100", null,
        selected.id, selected.revision, selected.dpms.first().revision)
    db.update("""
        insert into user_dpms(create_id,user_id,block,date,dpm_id,points,created_at,start_time,
                              end_time,location,approved,ignored,original_suggestion)
        values(1,1,'B17',current_date,?,9,now(),'09:00','10:00','OFF',false,false,9)
        """, late.id)
    val renamed = save(first.stage(group.copy(name = "Morning",
        types = listOf(late.copy(name = "Delay", points = -9))), first.groups.last()))
    assertThat(renamed.groups.first().types.first().id).isEqualTo(late.id)
    save(renamed.stage(first.groups.last()))
    assertThat(db.queryForMap("select group_name,type_name,original_suggestion from user_dpms where dpm_id=?", late.id))
        .containsEntry("group_name", "Day").containsEntry("type_name", "Late")
        .containsEntry("original_suggestion", 9)
    assertThrows<DpmNotFoundException> { manual.lockSelection(request) }
  }

  @Test
  fun `stale order and forged recovery baselines cannot overwrite another editor`() {
    val before = save(catalog.current().stage(day, night))
    val (morning, evening) = before.groups
    val concurrent = before.stage(morning.copy(name = "Morning"), evening)
    val manualBefore = manual.getDpmGroupList()
    val reordered = save(before.stage(evening, morning))
    assertThat(manual.getDpmGroupList()).containsExactlyElementsOf(manualBefore.reversed())
    assertThat(catalog.validate(concurrent)).isEqualTo("STALE")
    assertThat(catalog.validate(concurrent.copy(revision = reordered.revision))).isEqualTo("STALE")
    assertThat(catalog.validate(concurrent.copy(base = reordered))).isEqualTo("STALE")
    assertThat(catalog.current()).isEqualTo(reordered)
    assertThrows<IllegalStateException> { catalog.apply(concurrent) }
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  fun `concurrent editors get one durable winner and one stale review`() {
    db.update("update user_roles set role_id=1 where user_id=2")
    val before = catalog.current()
    val pending = listOf(1, 2).map { id ->
      val owner = UserPrincipal.fromUser(users.findByIdAndEnabledTrue(id)!!)
      val edit = before.groups.dropLast(1) + before.groups.last().copy(name = "Proposal $id")
      owner to commands.register(owner, ReviewKind.CATALOG, UUID.randomUUID(),
          CatalogInput(before.revision, edit, before)).requestId
    }
    val start = CyclicBarrier(2)
    val outcomes = Executors.newFixedThreadPool(2).use { pool ->
      pending.map { (owner, key) ->
        pool.submit<ReviewedCommand> {
          start.await(10, TimeUnit.SECONDS)
          commands.execute(owner, ReviewKind.CATALOG, key)
        }
      }.map { it.get(20, TimeUnit.SECONDS) }
    }
    assertThat(outcomes.map { it.status }).containsExactlyInAnyOrder("APPLIED", "REJECTED")
    assertThat(outcomes.single { it.status == "REJECTED" }.reason).isEqualTo("STALE")
    val winner = outcomes.single { it.status == "APPLIED" }
    for ((owner, key) in pending) {
      assertThat(commands.execute(owner, ReviewKind.CATALOG, key)).isEqualTo(outcomes.single { it.requestId == key })
    }
    assertThat(catalog.current()).isEqualTo(winner.result)
    assertThat(catalog.current().groups).isEqualTo((winner.input as CatalogInput).groups)
  }

  @Test
  fun `validate IDs and names in the correct scope before writing any rows`() {
    val before = save(catalog.current().stage(day, night))
    val (morning, evening) = before.groups
    val edits = listOf(
        before.stage(),
        before.stage(day.copy(name = " ")),
        before.stage(day.copy(name = "a".repeat(501))),
        before.stage(day.copy(types = emptyList())),
        before.stage(day.copy(types = listOf(coverage.copy(name = "")))),
        before.stage(day.copy(types = listOf(coverage.copy(name = "a".repeat(256))))),
        before.stage(day, night.copy(name = " dAY ")),
        before.stage(day.copy(types = listOf(coverage.copy(name = " COVERAGE  "), coverage))),
        before.stage(day.copy(id = -1)),
        before.stage(day.copy(types = listOf(coverage.copy(id = -1)))),
        before.stage(morning, evening.copy(id = morning.id)),
        before.stage(morning, evening.copy(types = listOf(morning.types.first()))))
    edits.forEach { assertThat(catalog.validate(it)).isEqualTo("INVALID") }
    assertThat(catalog.current()).isEqualTo(before)
  }

  @Test
  fun `legacy points survive unrelated edits but new outliers are rejected`() {
    db.update("update dpms set points=80 where dpm_id=1")
    val initial = catalog.current()
    val group = initial.groups.first()
    val outlier = group.types.first()
    fun amount(points: Int) = group.copy(types = listOf(outlier.copy(points = points)))
    for (points in listOf(-51, 51, 81)) {
      assertThat(catalog.validate(initial.stage(amount(points)))).isEqualTo("INVALID")
    }
    assertThat(catalog.validate(initial.stage(day.copy(types = listOf(outlier.copy(id = null)))))).isEqualTo("INVALID")
    val kept = save(initial.stage(group.copy(name = "Renamed")))
    assertThat(kept.groups.single().types.first().points).isEqualTo(80)
    for (points in listOf(-50, 0, 50)) {
      val saved = save(catalog.current().stage(amount(points)))
      assertThat(saved.groups.single().types.single().points).isEqualTo(points)
    }
  }

  @Test
  fun `reject unknown inactive and conflicting colors even under different IDs`() {
    db.update("insert into w2w_colors(color_code,color_name,hex_code) values ('14','Second','#001122')")
    db.update("update w2w_colors set active=false where color_code='2'")
    val before = catalog.current()
    val (one, two) = before.colors.filter { it.code == "14" }
    val inactive = before.colors.first { !it.active }
    fun mapped(id: Int) = coverage.copy(colorId = id)
    for (id in listOf(-1, inactive.id)) {
      assertThat(catalog.validate(before.stage(night.copy(types = listOf(mapped(id)))))).isEqualTo("INVALID")
    }
    for (other in listOf(one, two)) {
      assertThat(catalog.validate(before.stage(day.copy(types = listOf(mapped(one.id))),
          night.copy(types = listOf(mapped(other.id)))))).isEqualTo("INVALID")
    }
    assertThat(catalog.current()).isEqualTo(before)
  }

  @Test
  fun `unchanged inactive color remains visible but cannot be reassigned`() {
    db.update("update w2w_colors set active=false where color_code='14'")
    val before = catalog.current()
    val mapped = before.groups.first().types.first()
    val color = before.colors.single { it.id == mapped.colorId }
    assertThat(color.active).isFalse()
    val saved = save(before.stage(day.copy(types = listOf(mapped))))
    assertThat(saved.groups.single().types.single()).isEqualTo(mapped)
    assertThat(catalog.validate(saved.stage(day.copy(types = listOf(mapped.copy(id = null)))))).isEqualTo("INVALID")
  }

  @Test
  fun `orphaned mappings remain reviewable until an explicit catalog save`() {
    db.update("update dpms set active=false where dpm_id=1")
    val before = catalog.current()
    val orphan = before.orphans.single()
    assertThat(orphan.code).isEqualTo("14")
    assertThat(orphan.typeId).isEqualTo(1)
    val saved = save(before.stage(day))
    assertThat(saved.orphans).isEmpty()
    assertThat(db.queryForObject("select w2w_color_id from dpms where dpm_id=1", Int::class.java)).isNull()
  }
}

package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.BaseIntegrationTest
import jakarta.transaction.Transactional
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class DpmEntityTest : BaseIntegrationTest() {
  @Autowired lateinit var dpmService: DpmService

  @Test
  @Transactional
  fun `catalog without saved order hides retired types and exposes persisted selection fields`() {
    val group = createGroup("Day")
    val active = createDpm("Coverage", -7, group)
    createDpm("Retired", 2, group).active = false
    entityManager.flush()
    entityManager.clear()

    val catalog = dpmService.getDpmGroupList().single()
    assertThat(catalog.dpms.map { it.id }).containsExactly(active.id)
    val json = objectMapper.readTree(objectMapper.writeValueAsString(catalog))
    assertThat(json.required("id").intValue()).isEqualTo(group.id)
    assertThat(json.required("active").booleanValue()).isTrue()
    assertThat(json.required("revision").longValue()).isZero()
    val type = json["dpms"][0]
    assertThat(type.required("points").intValue()).isEqualTo(-7)
    assertThat(type.required("active").booleanValue()).isTrue()
    assertThat(type.required("revision").longValue()).isZero()
  }

  @Test
  @Transactional
  fun `should create new DPM Group successfully`() {
    val dpmGroup = createGroup("Test Group")
    val secondGroup = createGroup("Test Group 2")
    assertThat(dpmGroup.id).isNotNull()

    val groups = dpmGroupRepository.findAllByActiveTrue()
    assertThat(groups).hasSize(2)
    assertThat(groups).contains(dpmGroup, secondGroup)
  }

  @Test
  @Transactional
  fun `should create new DPM successfully`() {
    val dpmGroup = createGroup("Test Group")
    val dpm1 = createDpm("Test 1", 10, dpmGroup)
    val dpm2 = createDpm("Test 2", 10, dpmGroup)

    val dpms = dpmRepository.findAll()
    entityManager.flush()
    entityManager.clear()

    assertThat(dpms).hasSize(2)
    assertThat(dpms).contains(dpm1, dpm2)

    val groups = dpmGroupRepository.findAllByActiveTrue()
    assertThat(groups).hasSize(1)
    assertThat(groups).contains(dpmGroup)
    assertThat(groups[0].dpms).hasSize(2)
    assertThat(groups[0].dpms).contains(dpm1)
  }

  @Test
  @Transactional
  fun `should have dpms returned in dpm group`() {
    val dpmGroup = createGroup("Test Group")
    val groupId = dpmGroup.id!!

    val dpm1 = createDpm("Test 1", 10, dpmGroup)
    val dpm2 = createDpm("Test 2", 10, dpmGroup)

    entityManager.flush()
    entityManager.clear()

    val loadedGroup =
        dpmGroupRepository.findById(groupId).orElseThrow {
          AssertionError("Group with id $groupId not found")
        }

    assertThat(loadedGroup.dpms).anyMatch { it.id == dpm1.id }
    assertThat(loadedGroup.dpms).anyMatch { it.id == dpm2.id }
  }
}

package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.entities.Dpm
import com.tunjicus.utsdpm.entities.DpmGroup
import com.tunjicus.utsdpm.entities.DpmOrder
import com.tunjicus.utsdpm.exceptions.DpmNotFoundException
import com.tunjicus.utsdpm.exceptions.InvalidDpmGroupUpdateException
import com.tunjicus.utsdpm.models.DpmGroupOrder
import com.tunjicus.utsdpm.repositories.DpmGroupRepository
import com.tunjicus.utsdpm.repositories.DpmOrderRepository
import com.tunjicus.utsdpm.repositories.DpmRepository
import com.tunjicus.utsdpm.repositories.W2WColorRepository
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

@Service
class DpmService(
    private val dpmGroupRepository: DpmGroupRepository,
    private val dpmRepository: DpmRepository,
    private val dpmOrderRepository: DpmOrderRepository,
    private val w2wColorRepository: W2WColorRepository,
    private val objectMapper: ObjectMapper,
    private val entityManager: EntityManager
) {
  @Transactional
  fun getDpmGroupList(): List<GetDpmGroupDto> {
    val dpmGroups = dpmGroupRepository.findAllByActiveTrue()
    val order = dpmOrderRepository.findTopByOrderByUpdatedAtDesc()?.dpmOrder
    val groupOrder =
        order
            ?.let { objectMapper.readValue(it, object : TypeReference<List<DpmGroupOrder>>() {}) }
            .orEmpty()
            .associate { it.group to it.dpms }

    return inSavedOrder(dpmGroups, groupOrder.keys) { it.id!! }.map { group ->
      val active = group.dpms.orEmpty().filter { it.active }
      val types = inSavedOrder(active, groupOrder[group.id].orEmpty()) { it.id!! }
      GetDpmGroupDto(
          group.groupName, types.map(GetDpmTypeDto::from), group.id!!, group.active, group.revision)
    }
  }

  // Ignore missing/retired IDs and append active rows absent from a legacy order.
  private fun <T> inSavedOrder(rows: List<T>, order: Collection<Int>, id: (T) -> Int): List<T> {
    val remaining = rows.associateByTo(linkedMapOf(), id)
    return order.mapNotNull { remaining.remove(it) } + remaining.values
  }

  // Keep the group and type stable until the caller commits the event.
  @Transactional(Transactional.TxType.MANDATORY)
  fun lockSelection(request: PostDpmDto): Dpm {
    val typeId = requireNotNull(request.type)
    fun unavailable(): Nothing = throw DpmNotFoundException(typeId)
    val legacy =
        request.groupId == null && request.groupRevision == null && request.typeRevision == null
    val groupId = if (legacy) dpmRepository.findGroupId(typeId) else request.groupId
    if (groupId == null) unavailable()

    val groupRevision = dpmGroupRepository.lockActiveRevision(groupId) ?: unavailable()
    val typeRevision = dpmRepository.lockActiveRevision(typeId, groupId) ?: unavailable()
    if (!legacy && (request.groupRevision != groupRevision || request.typeRevision != typeRevision)) {
      unavailable()
    }
    // An earlier lookup in this persistence context may predate the locked points.
    return dpmRepository.getReferenceById(typeId).also { entityManager.refresh(it) }
  }

  @Transactional
  fun updateDpms(newGroups: List<PutDpmGroupDto>) {
    if (newGroups.isEmpty()) return
    if (newGroups.size > 50)
        throw InvalidDpmGroupUpdateException("Cannot update more than 50 groups.")

    val existingGroups = dpmGroupRepository.findAllByActiveTrue()
    val existingDpms = dpmRepository.findAllByActiveTrue()

    val candidates = existingDpms.groupBy { it.dpmName to it.points }
    val uses = newGroups.flatMap { it.dpms }.groupingBy { it.dpmType to it.points }.eachCount()

    val activeGroups = mutableListOf<DpmGroup>()
    val activeDpms = mutableListOf<Dpm>()

    val colorsInUpdate = mutableSetOf<Int>()
    val groupNames = mutableSetOf<String>()

    for (groupInfo in newGroups) {
      if (!groupNames.add(groupInfo.groupName.lowercase().trim())) {
        throw InvalidDpmGroupUpdateException(
            "Group names must be unique; '${groupInfo.groupName}' was given twice.")
      }

      val group = findOrCreateNewGroup(groupInfo.groupName, existingGroups)
      activeGroups.add(group)
      assert(group.dpms != null)

      val dpmNames = mutableSetOf<String>()
      group.dpms?.clear()
      for (dpmInfo in groupInfo.dpms) {
        if (!dpmNames.add(dpmInfo.dpmType.lowercase().trim())) {
          throw InvalidDpmGroupUpdateException(
              "DPM names must be unique inside of their group; '${dpmInfo.dpmType}' was given twice.")
        }

        val key = dpmInfo.dpmType to dpmInfo.points
        val matches = candidates[key].orEmpty()
        // Only a unique source and destination can represent an unambiguous legacy move.
        val foundDpm =
            matches.firstOrNull { it.dpmGroup == group }
                ?: matches.singleOrNull()?.takeIf { uses[key] == 1 }
                ?: Dpm().apply {
                  dpmName = dpmInfo.dpmType
                  points = dpmInfo.points
                }
        if (dpmInfo.colorId != null) {
          val color =
              w2wColorRepository.findById(dpmInfo.colorId).orElseThrow {
                InvalidDpmGroupUpdateException("Color id ${dpmInfo.colorId} does not exist.")
              }

          foundDpm.w2wColor = color
          if (!colorsInUpdate.add(color.id!!)) {
            throw InvalidDpmGroupUpdateException(
                "A color can only be assigned to 1 DPM, but ${color.id} was assigned to multiple.")
          }
        } else {
          foundDpm.w2wColor = null
        }

        group.dpms?.add(foundDpm)
        activeDpms.add(foundDpm)
        foundDpm.dpmGroup = group
      }
    }

    val inactiveDpms = existingDpms.filter { !activeDpms.contains(it) }
    inactiveDpms.forEach { it.active = false }

    val inactiveGroups = existingGroups.filter { !activeGroups.contains(it) }
    inactiveGroups.forEach { it.active = false }

    dpmRepository.deactivateAllIn(inactiveDpms.map { it.id!! })
    dpmGroupRepository.deactivateAllIn(inactiveGroups.map { it.id!! })

    createDpmGroupOrder(dpmGroupRepository.saveAll(activeGroups))
  }

  fun getColors(): List<GetW2WColors> =
      w2wColorRepository
          .findAllByActiveTrue()
          .sortedBy { it.colorName }
          .map { GetW2WColors.from(it) }

  private fun createDpmGroupOrder(groups: List<DpmGroup>) {
    val dpmOrder = dpmOrderRepository.findTopByOrderByUpdatedAtDesc() ?: DpmOrder()
    val orders = mutableListOf<DpmGroupOrder>()
    for (group in groups) {
      orders.add(DpmGroupOrder(group.id!!, group.dpms?.map { it.id!! } ?: emptyList()))
    }

    dpmOrder.dpmOrder = objectMapper.writeValueAsString(orders)
    dpmOrderRepository.save(dpmOrder)
  }

  private fun findOrCreateNewGroup(groupName: String, existingGroups: List<DpmGroup>): DpmGroup {
    val existingGroup = existingGroups.find { it.groupName == groupName }
    if (existingGroup != null) return existingGroup
    return dpmGroupRepository.save(DpmGroup().apply { this.groupName = groupName })
  }
}

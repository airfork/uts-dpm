package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.entities.Dpm
import com.tunjicus.utsdpm.exceptions.DpmNotFoundException
import com.tunjicus.utsdpm.repositories.DpmGroupRepository
import com.tunjicus.utsdpm.repositories.DpmRepository
import com.tunjicus.utsdpm.repositories.W2WColorRepository
import jakarta.persistence.EntityManager
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

@Service
class DpmService(
    private val dpmGroupRepository: DpmGroupRepository,
    private val dpmRepository: DpmRepository,
    private val w2wColorRepository: W2WColorRepository,
    private val catalog: CatalogService,
    private val entityManager: EntityManager
) {
  fun getDpmGroupList(): List<GetDpmGroupDto> = catalog.activeGroups()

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

  fun getColors(): List<GetW2WColors> =
      w2wColorRepository
          .findAllByActiveTrue()
          .sortedBy { it.colorName }
          .map { GetW2WColors.from(it) }
}

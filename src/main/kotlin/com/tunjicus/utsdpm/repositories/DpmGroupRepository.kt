package com.tunjicus.utsdpm.repositories

import com.tunjicus.utsdpm.entities.DpmGroup
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface DpmGroupRepository : JpaRepository<DpmGroup, Int> {
  fun findAllByActiveTrue(): List<DpmGroup>

  @Query(
      value = "select revision from dpm_groups where dpm_group_id = ?1 and active for share",
      nativeQuery = true)
  fun lockActiveRevision(groupId: Int): Long?
}

package com.tunjicus.utsdpm.repositories

import com.tunjicus.utsdpm.entities.Dpm
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface DpmRepository : JpaRepository<Dpm, Int> {
  fun findAllByActiveTrue(): List<Dpm>

  @Query("select d.dpmGroup.id from Dpm d where d.id = ?1")
  fun findGroupId(typeId: Int): Int?

  @Query(
      value = "select revision from dpms where dpm_id = ?1 and dpm_group_id = ?2 and active for share",
      nativeQuery = true)
  fun lockActiveRevision(typeId: Int, groupId: Int): Long?
}

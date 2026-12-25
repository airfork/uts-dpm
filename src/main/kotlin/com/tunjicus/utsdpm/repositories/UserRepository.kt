package com.tunjicus.utsdpm.repositories

import com.tunjicus.utsdpm.entities.User
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

interface UserRepository : CrudRepository<User, Int> {
  @Query(
    value = "FROM User WHERE CONCAT(firstname, ' ', lastname) = :name",
  )
  fun findByFullName(@Param("name") name: String): User?

  @Query("FROM User ORDER BY lastname, firstname") fun findAllSorted(): Collection<User>

  @Query(
    "SELECT CONCAT(u.firstname, ' ', u.lastname) FROM users u " +
      "INNER JOIN user_roles ur ON u.id = ur.user_id " +
      "INNER JOIN roles r ON r.role_id = ur.role_id " +
      "WHERE r.name = 'MANAGER' " +
      "OR r.name = 'ADMIN' " +
      "ORDER BY lastname, firstname",
    nativeQuery = true
  )
  fun findAllManagers(): Collection<String>

  @EntityGraph(attributePaths = ["role"])
  fun findByIdAndEnabledTrue(id: Int): User?

  fun findByUsername(username: String): User?

  fun existsByUsername(username: String): Boolean

  // Verify the exact account state used to check the old password at the write boundary.
  @Transactional
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
    value = """
      UPDATE users SET password = :newHash, changed = true
      WHERE id = :id AND enabled AND revision = :revision
        AND changed IS NOT TRUE AND password = :oldHash
    """,
    nativeQuery = true
  )
  fun completePasswordSetup(id: Int, revision: Long, oldHash: String, newHash: String): Int

  @Modifying
  @Query("UPDATE User u SET u.points=0 WHERE u.fullTime=false")
  fun resetPartTimerPoints()

  @Modifying
  @Query("UPDATE User u SET u.manager=:new WHERE u.manager=:old")
  fun changeManager(new: User, old: User)
}

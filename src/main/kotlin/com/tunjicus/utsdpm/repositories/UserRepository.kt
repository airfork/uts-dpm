package com.tunjicus.utsdpm.repositories

import com.tunjicus.utsdpm.entities.User
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

interface UserRepository : JpaRepository<User, Int> {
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

  // Read a scalar under lock even if a managed profile was loaded earlier in the request.
  @Query(value = "SELECT address_revision FROM users WHERE id=:id FOR NO KEY UPDATE", nativeQuery = true)
  fun lockAddressRevision(@Param("id") id: Int): Long?

  // Include disabled accounts when deciding whether a fallback is ambiguous.
  @Query("FROM User WHERE lower(trim(username)) = lower(trim(:address))")
  fun loginCandidates(@Param("address") address: String): List<User>

  @Query(
    value = """
      SELECT EXISTS (SELECT FROM users WHERE lower(trim(username)) = lower(trim(:email))
                     AND id IS DISTINCT FROM :exceptId)
    """,
    nativeQuery = true
  )
  fun addressTaken(email: String, exceptId: Int?): Boolean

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

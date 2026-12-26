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

  @Query(value = "SELECT 1 FROM pg_advisory_xact_lock(11706,1)", nativeQuery = true)
  fun lockProfileWrites(): Int

  @Query(value = "SELECT id FROM users WHERE id IN (:actor, :target) ORDER BY id FOR UPDATE", nativeQuery = true)
  fun lockAccounts(actor: Int, target: Int): List<Int>

  fun countByManagerId(managerId: Int): Long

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

  // Verify the credentials used to check the old password at the write boundary.
  // A balance or assignment edit also advances revision and must not end a password setup.
  @Transactional
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
    value = """
      UPDATE users SET password = :newHash, changed = true
      WHERE id = :id AND enabled AND credential_revision = :credentialRevision
        AND changed IS NOT TRUE AND password = :oldHash
    """,
    nativeQuery = true
  )
  fun completePasswordSetup(id: Int, credentialRevision: Long, oldHash: String, newHash: String): Int
}

package com.tunjicus.utsdpm.security

import com.tunjicus.utsdpm.BaseIntegrationTest
import com.tunjicus.utsdpm.enums.RoleName
import jakarta.transaction.Transactional
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.core.userdetails.UsernameNotFoundException

@Transactional
class CanonicalLoginTest : BaseIntegrationTest() {
  @Autowired lateinit var details: UserDetailsServiceImpl

  @Test
  fun `only a unique legacy address can supply a trimmed case insensitive fallback`() {
    val role = createRole(RoleName.SUPERVISOR)
    val account = createUser("Jamie", "Day", " Jamie@example.org ", role)
    fun login(address: String) = (details.loadUserByUsername(address) as UserPrincipal).accountId
    assertThat(login("jamie@example.org")).isEqualTo(account.id)

    // The old schema permitted collisions. Even a disabled account makes a fallback ambiguous.
    val other = createUser("J", "Day", "JAMIE@example.org", role)
    entityManager.createNativeQuery("update users set enabled=false where id=:id")
        .setParameter("id", other.id).executeUpdate()
    entityManager.clear()
    assertThrows<UsernameNotFoundException> { login("jamie@example.org") }
    assertThat(login(" Jamie@example.org ")).isEqualTo(account.id)
  }
}

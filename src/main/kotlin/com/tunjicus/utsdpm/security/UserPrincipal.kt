package com.tunjicus.utsdpm.security

import com.tunjicus.utsdpm.entities.User
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.userdetails.UserDetails

class UserPrincipal
private constructor(user: User, private val authorities: MutableCollection<GrantedAuthority>) :
    UserDetails {
  val accountId: Int = requireNotNull(user.id)
  val credentialRevision: Long = user.credentialRevision
  private val enabled = user.enabled
  private var username: String
  private var password: String

  init {
    username = user.username!!
    password = user.password!!
  }

  override fun getAuthorities(): MutableCollection<out GrantedAuthority> = authorities

  override fun getPassword(): String = password

  override fun getUsername(): String = username

  override fun isAccountNonExpired(): Boolean = true

  override fun isAccountNonLocked(): Boolean = true

  override fun isCredentialsNonExpired(): Boolean = true

  override fun isEnabled(): Boolean = enabled

  companion object {
    fun fromUser(user: User): UserPrincipal {
      val role = "ROLE_" + user.currentRole()
      return UserPrincipal(user, mutableListOf(SimpleGrantedAuthority(role)))
    }
  }
}

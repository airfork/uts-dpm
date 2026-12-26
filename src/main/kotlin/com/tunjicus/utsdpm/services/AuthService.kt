package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.auth.IAuthenticationFacade
import com.tunjicus.utsdpm.dtos.ChangePasswordDto
import com.tunjicus.utsdpm.dtos.ChangeRequiredDto
import com.tunjicus.utsdpm.dtos.LoginDto
import com.tunjicus.utsdpm.dtos.LoginResponseDto
import com.tunjicus.utsdpm.dtos.SessionDto
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.exceptions.PasswordChangeException
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.JwtProvider
import com.tunjicus.utsdpm.security.UserPrincipal
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service

@Service
class AuthService(
  private val userRepository: UserRepository,
  private val authenticationManager: AuthenticationManager,
  private val jwtProvider: JwtProvider,
  private val authenticationFacade: IAuthenticationFacade,
  private val passwordEncoder: PasswordEncoder
) {
  fun authenticateUser(dto: LoginDto): LoginResponseDto {
    val authentication =
      authenticationManager.authenticate(
        UsernamePasswordAuthenticationToken(dto.username, dto.password)
      )
    SecurityContextHolder.getContext().authentication = authentication

    return LoginResponseDto(jwtProvider.generateToken(authentication))
  }

  fun getCurrentUser(): User {
    val authentication = authenticationFacade.getAuthentication()?.takeIf { it.isAuthenticated }
      ?: throw UsernameNotFoundException("No authentication found")
    val principal = authentication.principal as? UserPrincipal
      ?: throw UsernameNotFoundException("Missing account identity")
    return userRepository.findByIdAndEnabledTrue(principal.accountId)
      ?.takeIf {
        it.credentialRevision == principal.credentialRevision &&
          it.currentRole() == getRole(authentication.authorities)
      }
      ?: throw UsernameNotFoundException("Account or permissions changed")
  }

  fun session(): SessionDto {
    val user = getCurrentUser()
    return SessionDto(user.id!!, user.username!!, user.displayName(), user.currentRole(), user.changed != true)
  }

  fun changeRequired(): ChangeRequiredDto {
    val currentUser = getCurrentUser()
    return ChangeRequiredDto(currentUser.changed != true)
  }

  fun changePassword(dto: ChangePasswordDto) {
    val currentUser = getCurrentUser()
    if (currentUser.changed == true) {
      throw PasswordChangeException("Password cannot be changed currently")
    }

    if (!passwordEncoder.matches(dto.currentPassword!!, currentUser.password!!)) {
      throw PasswordChangeException("Current password is incorrect")
    }

    if (dto.newPassword!! != dto.confirmPassword!!) {
      throw PasswordChangeException("Confirm password does not match the new password")
    }

    if (dto.newPassword!! == dto.currentPassword!!) {
      throw PasswordChangeException("New password cannot match the current password")
    }

    if (!validNewPassword(dto.newPassword!!)) {
      throw PasswordChangeException("Choose a valid new password")
    }
    val newHash = requireNotNull(passwordEncoder.encode(dto.newPassword!!))
    val updated = userRepository.completePasswordSetup(
      currentUser.id!!, currentUser.credentialRevision, currentUser.password!!, newHash
    )
    if (updated != 1) throw UsernameNotFoundException("Account changed during password setup")
  }

  companion object {
    fun getRole(authorities: Collection<GrantedAuthority>): String {
      if (authorities.isEmpty()) return "DRIVER"
      // prefix is ROLE_ (5 chars)
      val authority = authorities.first().authority ?: return "DRIVER"
      return authority.substring(5)
    }
  }
}

// Count characters for the minimum and encoded bytes for BCrypt's input limit.
// Never truncate a password or silently replace malformed Unicode.
internal fun validNewPassword(password: String): Boolean =
    password.length <= 72 && password.isNotBlank() &&
        password.codePointCount(0, password.length) >= 8 &&
        Charsets.UTF_8.newEncoder().canEncode(password) && password.encodeToByteArray().size <= 72

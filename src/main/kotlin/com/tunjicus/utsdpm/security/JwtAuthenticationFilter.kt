package com.tunjicus.utsdpm.security

import com.tunjicus.utsdpm.repositories.UserRepository
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource
import org.springframework.web.filter.OncePerRequestFilter

class JwtAuthenticationFilter(
  private val jwtProvider: JwtProvider,
  private val userRepository: UserRepository
) : OncePerRequestFilter() {

  override fun shouldNotFilter(request: HttpServletRequest) = publicAuthPost.matches(request)

  override fun doFilterInternal(
    request: HttpServletRequest,
    response: HttpServletResponse,
    filterChain: FilterChain
  ) {
    val user = request.getHeader("Authorization")
      ?.takeIf { it.startsWith("Bearer ") }
      ?.substring(7)
      ?.let(jwtProvider::verifiedSession)
      ?.let { session ->
        userRepository.findByIdAndEnabledTrue(session.accountId)
          ?.takeIf { it.credentialRevision == session.credentialRevision }
      }

    if (user != null) {
      if (user.changed != true && !request.isPasswordSetup()) {
        response.status = HttpServletResponse.SC_SEE_OTHER
        return
      }
      val principal = UserPrincipal.fromUser(user)
      val authentication =
        UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
      authentication.details = WebAuthenticationDetailsSource().buildDetails(request)
      SecurityContextHolder.getContext().authentication = authentication
    }
    filterChain.doFilter(request, response)
  }

  private fun HttpServletRequest.pathWithinApplication() = requestURI.removePrefix(contextPath)

  private fun HttpServletRequest.isPasswordSetup() = when (method) {
    "GET" -> pathWithinApplication() in setOf("/api/auth/session", "/api/auth/changeCheck")
    "PATCH" -> pathWithinApplication() == "/api/auth/changePassword"
    else -> false
  }
}

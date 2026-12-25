package com.tunjicus.utsdpm.security

import com.tunjicus.utsdpm.configs.JwtProperties
import com.tunjicus.utsdpm.services.AuthService
import io.jsonwebtoken.JwtException
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import java.util.Date
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component

@Component
class JwtProvider(private val jwtProperties: JwtProperties) {
  private val secretKey = Keys.hmacShaKeyFor(jwtProperties.secret.encodeToByteArray())
  private val parser = Jwts.parser().verifyWith(secretKey).build()

  fun generateToken(authentication: Authentication): String {
    val principal = authentication.principal as UserPrincipal
    val now = Date()
    return Jwts.builder()
        .subject(principal.username)
        .claim("accountId", principal.accountId)
        .claim("role", AuthService.getRole(authentication.authorities))
        .issuedAt(now)
        .expiration(Date(now.time + jwtProperties.expirationMs))
        .signWith(secretKey)
        .compact()
  }

  // The email and role in a token are snapshots for legacy clients, never authorization.
  fun verifiedAccountId(token: String): Int? {
    return try {
      val claims = parser.parseSignedClaims(token).payload
      if (claims.expiration == null || claims.subject.isNullOrBlank()) return null
      (claims["accountId"] as? Int)?.takeIf { it > 0 }
    } catch (_: JwtException) {
      null
    } catch (_: IllegalArgumentException) {
      null
    }
  }
}

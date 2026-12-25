package com.tunjicus.utsdpm.security

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.tunjicus.utsdpm.configs.JwtProperties
import com.tunjicus.utsdpm.services.AuthService
import java.text.ParseException
import java.time.Instant
import java.util.Date
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component

data class VerifiedSession(val accountId: Int, val credentialRevision: Long)

@Component
class JwtProvider(private val jwtProperties: JwtProperties) {
  private val signer = MACSigner(jwtProperties.secret.encodeToByteArray())
  private val verifier = MACVerifier(jwtProperties.secret.encodeToByteArray())
  private val header = JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build()
  private val mapper = ObjectMapper().enable(
    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
    DeserializationFeature.FAIL_ON_TRAILING_TOKENS
  )

  fun generateToken(authentication: Authentication): String {
    val principal = authentication.principal as UserPrincipal
    val now = Instant.now()
    val claims = JWTClaimsSet.Builder()
      .subject(principal.username)
      .claim("accountId", principal.accountId)
      .claim("credentialRevision", principal.credentialRevision)
      .claim("role", AuthService.getRole(authentication.authorities))
      .issueTime(Date.from(now))
      .expirationTime(Date.from(now.plusMillis(jwtProperties.expirationMs)))
      .build()
    return SignedJWT(header, claims).apply { sign(signer) }.serialize()
  }

  fun verifiedSession(token: String): VerifiedSession? {
    try {
      // Only accept our signed JWS format. Never decrypt or decompress bearer tokens.
      val signed = JWSObject.parse(token)
      if (signed.header.toJSONObject() != header.toJSONObject() || !signed.verify(verifier)) return null

      // Inspect the signed JSON before any JWT date or numeric coercion.
      val claims = mapper.readTree(signed.payload.toString())
      val id = claims.integer("accountId") ?: return null
      val revision = claims.integer("credentialRevision") ?: return null
      val issued = claims.integer("iat") ?: return null
      val expires = claims.integer("exp") ?: return null
      val now = Instant.now().epochSecond
      if (id !in 1..Int.MAX_VALUE || revision < 0 || issued !in 0..now || expires <= now) return null
      if (claims.has("nbf")) {
        val notBefore = claims.integer("nbf") ?: return null
        if (notBefore > now) return null
      }
      // Email and role are snapshots for legacy clients. Authorization uses the current account.
      if (claims.path("sub").textValue().isNullOrBlank() || claims.path("role").textValue().isNullOrBlank()) {
        return null
      }
      return VerifiedSession(id.toInt(), revision)
    } catch (_: ParseException) {
      return null
    } catch (_: JOSEException) {
      return null
    } catch (_: JsonProcessingException) {
      return null
    } catch (_: IllegalArgumentException) {
      return null
    }
  }

  private fun JsonNode.integer(name: String): Long? =
    path(name).takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
}

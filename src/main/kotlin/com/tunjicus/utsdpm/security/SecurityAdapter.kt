package com.tunjicus.utsdpm.security

import com.tunjicus.utsdpm.repositories.UserRepository
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.dao.DaoAuthenticationProvider
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.util.matcher.RequestMatcher

private val publicAuthPaths = setOf(
  "/api/auth/login",
  "/api/auth/access/request",
  "/api/auth/access/check",
  "/api/auth/access/save"
)

// The same exact routes must ignore existing credentials and allow anonymous access.
internal val publicAuthPost = RequestMatcher { request ->
  request.method == "POST" && request.requestURI.removePrefix(request.contextPath) in publicAuthPaths
}

@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true)
class SecurityAdapter(private val userDetailsService: UserDetailsService) {
  companion object {
    private val NO_AUTH_LIST =
        arrayOf(
            "/v3/api-docs/**",
            "/swagger-ui/**",
        )
  }

  @Bean
  fun jwtAuthenticationFilter(jwtProvider: JwtProvider, userRepository: UserRepository) =
    JwtAuthenticationFilter(jwtProvider, userRepository)

  @Bean fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

  @Bean
  fun filterChain(http: HttpSecurity, jwtAuthenticationFilter: JwtAuthenticationFilter): SecurityFilterChain {
    http
        .cors { it.configure(http) }
        .headers { headers -> headers.frameOptions { frameOptions -> frameOptions.sameOrigin() } }
        .csrf { it.disable() }
        .authorizeHttpRequests { authorize ->
          authorize
              .requestMatchers(publicAuthPost)
              .permitAll()
              .requestMatchers(*NO_AUTH_LIST)
              .permitAll()
              .requestMatchers(HttpMethod.OPTIONS, "/**")
              .permitAll()
              // Resolve role access before parsing a reviewed request, including
              // controller methods inherited from the shared command handler.
              .requestMatchers("/api/dpms/catalog/**")
              .hasRole("ADMIN")
              .requestMatchers("/api/autogen/**")
              .hasAnyRole("ADMIN", "ANALYST", "MANAGER", "SUPERVISOR")
              .requestMatchers("/api/**")
              .authenticated()
        }
        .exceptionHandling { exceptionHandling ->
          // sendError redispatches through /error and can turn a role denial into a
          // second authentication challenge. Keep the two outcomes distinct on the wire.
          exceptionHandling.authenticationEntryPoint { _, response, _ ->
            response.status = HttpServletResponse.SC_UNAUTHORIZED
          }
          exceptionHandling.accessDeniedHandler { _, response, _ ->
            response.status = HttpServletResponse.SC_FORBIDDEN
          }
        }
        .sessionManagement { sessionManagement ->
          sessionManagement.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
        }
        .addFilterBefore(
            jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter::class.java)

    return http.build()
  }

  @Bean
  fun authenticationProvider(): DaoAuthenticationProvider {
    return DaoAuthenticationProvider(userDetailsService).apply {
      setPasswordEncoder(passwordEncoder())
    }
  }

  @Bean
  fun authenticationManager(
      authenticationConfiguration: AuthenticationConfiguration
  ): AuthenticationManager = authenticationConfiguration.authenticationManager
}

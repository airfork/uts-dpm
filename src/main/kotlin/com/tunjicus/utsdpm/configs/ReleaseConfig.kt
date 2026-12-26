package com.tunjicus.utsdpm.configs

import jakarta.servlet.DispatcherType
import jakarta.servlet.Filter
import jakarta.servlet.ServletContext
import jakarta.servlet.http.HttpServletResponse
import java.util.EnumSet
import org.springframework.beans.factory.BeanFactory
import org.springframework.boot.web.servlet.ServletContextInitializer
import org.springframework.context.annotation.ImportSelector
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotationMetadata
import org.springframework.scheduling.annotation.EnableScheduling

// Choose once, before any servlet or scheduled task can start. A Spring
// property, command-line argument or request cannot supply the process switch.
internal class ReleaseConfig(private val env: Environment, private val beans: BeanFactory) : ImportSelector {
  override fun selectImports(importingClassMetadata: AnnotationMetadata): Array<String> {
    val state = (env as ConfigurableEnvironment).systemEnvironment["APP_RELEASE_STATE"]
    val open = when (env.activeProfiles.singleOrNull()) {
      "prod" -> state == "OPEN"
      "local" -> state == null && loopback() && localDatabase()
      // Only the isolated test launcher installs this singleton before imports.
      "paired" -> state == null && loopback() && beans.containsBean("pairedSink")
      else -> false
    }
    return arrayOf(if (open) Released::class.java.name else Held::class.java.name)
  }

  private fun loopback() = env.getProperty("server.address") == "127.0.0.1"

  private fun localDatabase(): Boolean {
    val url = env.getProperty("spring.datasource.url") ?: return false
    return !env.containsProperty("spring.datasource.hikari.jdbc-url") &&
        url.matches(Regex("""jdbc:postgresql://(localhost|127\.0\.0\.1|\[::1])(:[0-9]+)?/[A-Za-z0-9_-]+"""))
  }
}

@EnableScheduling
internal class Released

internal class Held : ServletContextInitializer, Ordered {
  override fun getOrder() = Ordered.HIGHEST_PRECEDENCE

  override fun onStartup(servletContext: ServletContext) {
    val hold = Filter { _, response, _ ->
      (response as HttpServletResponse).apply {
        setHeader("Cache-Control", "no-store")
        status = HttpServletResponse.SC_SERVICE_UNAVAILABLE
      }
    }
    servletContext.addFilter("releaseHold", hold)
        .addMappingForUrlPatterns(EnumSet.allOf(DispatcherType::class.java), false, "/*")
  }
}

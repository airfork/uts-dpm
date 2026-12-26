package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.CreateUserDto
import com.tunjicus.utsdpm.dtos.UserDetailDto
import com.tunjicus.utsdpm.exceptions.UserAlreadyExistsException
import com.tunjicus.utsdpm.paired.PairedServer
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

class UserAccessTest {
  private fun <T> asAdmin(server: PairedServer, block: () -> T): T {
    val admin = server.context.getBean(UserRepository::class.java).findByIdAndEnabledTrue(1)!!
    val principal = UserPrincipal.fromUser(admin)
    SecurityContextHolder.getContext().authentication =
        UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    return try {
      block()
    } finally {
      SecurityContextHolder.clearContext()
    }
  }

  @Test
  fun onlyCommittedAccountsReceiveAnOptionalSetupInvitation() {
    PairedServer(port = 0).use { server ->
      server.start()
      val users = server.context.getBean(UserService::class.java)
      val tx = server.context.getBean(TransactionTemplate::class.java)
      val db = server.context.getBean(JdbcTemplate::class.java)
      val dto = CreateUserDto().apply {
        email = "new@example.invalid"
        firstname = "New"
        lastname = "Driver"
        managerId = 4
        role = "Driver"
      }
      tx.executeWithoutResult {
        asAdmin(server) { users.createUser(dto) }
        assertThat(db.queryForObject("select status from access_links", String::class.java)).isEqualTo("PENDING")
        it.setRollbackOnly()
      }
      server.drain()
      assertThat(server.mail).isEmpty()
      assertThat(db.queryForObject("select count(*) from access_links", Int::class.java)).isZero()

      asAdmin(server) { users.createUser(dto) }
      server.drain()
      val welcome = server.mail.single()
      assertThat(welcome.to).isEqualTo(dto.email)
      assertThat(welcome.subject).isEqualTo("Welcome to UTS DPM")
      assertThat(welcome.text).contains("Set up my account", "seven days").doesNotContain("password")
      val token = welcome.text!!.substringAfter("http://localhost:4200/access#token=").lineSequence().first()
      assertThat(server.context.getBean(AccessService::class.java).check(token)).isEqualTo("SETUP")
      assertThat(welcome.html).contains("http://localhost:4200/access#token=$token")
    }
  }

  @Test
  fun nameEditCannotRestoreAnAddressChangedSinceTheAccountWasRead() {
    PairedServer(port = 0).use { server ->
      server.start()
      val users = server.context.getBean(UserService::class.java)
      val repository = server.context.getBean(UserRepository::class.java)
      val tx = server.context.getBean(TransactionTemplate::class.java)
      val db = server.context.getBean(JdbcTemplate::class.java)
      val access = server.context.getBean(AccessService::class.java)
      val stale = "driver@example.invalid"
      val current = "current@example.invalid"

      synchronized(access) {
        access.request(stale, "203.0.113.1")
        tx.executeWithoutResult {
          // The authenticated actor may already be managed by the request's JPA session.
          val original = repository.findById(8).orElseThrow()
          assertThat(original.username).isEqualTo(stale)
          CompletableFuture.runAsync {
            asAdmin(server) { users.updateUser(UserDetailDto().apply { addressRevision = 0; email = current }, 8) }
          }.get(10, TimeUnit.SECONDS)
          asAdmin(server) { users.updateUser(UserDetailDto().apply { firstname = "Renamed" }, 8) }
        }
        assertThat(db.queryForObject("select username from users where id=8", String::class.java)).isEqualTo(current)
        assertThat(db.queryForObject("select firstname from users where id=8", String::class.java)).isEqualTo("Renamed")
        access.request(current, "203.0.113.1")
      }
      server.drain()
      assertThat(server.mail.single().to).isEqualTo(current)
    }
  }

  @Test
  fun nameEditCannotOverwriteAnApprovalCommittedAfterTheAccountWasRead() {
    PairedServer(port = 0).use { server ->
      server.start()
      val users = server.context.getBean(UserService::class.java)
      val repository = server.context.getBean(UserRepository::class.java)
      val decisions = server.context.getBean(SubmissionReceiptService::class.java)
      val tx = server.context.getBean(TransactionTemplate::class.java)
      tx.executeWithoutResult {
        // Keep the pre-approval account managed by the profile editor's JPA session.
        val original = repository.findById(8).orElseThrow()
        assertThat(original.points).isEqualTo(4)
        val approved = CompletableFuture.supplyAsync {
          val id = UUID.randomUUID()
          val action = SubmissionAction(2, 8, 0, original.revision, Decision.APPROVE, proposedPoints = 2)
          decisions.register(4, id, action)
          decisions.execute(4, id)
        }.get(10, TimeUnit.SECONDS)
        assertThat(approved.balanceAfter).isEqualTo(6)
        asAdmin(server) { users.updateUser(UserDetailDto().apply { firstname = "Renamed" }, 8) }
      }
      val saved = repository.findById(8).orElseThrow()
      assertThat(saved.firstname).isEqualTo("Renamed")
      assertThat(saved.points).isEqualTo(6)
    }
  }

  @Test
  fun duplicateAssignedAfterProfileCheckReturnsSameConflictAndRollsBack() {
    PairedServer(port = 0).use { server ->
      server.start()
      val users = server.context.getBean(UserService::class.java)
      val db = server.context.getBean(JdbcTemplate::class.java)
      val tx = server.context.getBean(TransactionTemplate::class.java)
      val competingEdit = tx.execute {
        db.update("update users set username = 'claimed@example.invalid' where id = 9")
        val future = CompletableFuture.supplyAsync {
          runCatching {
            asAdmin(server) {
              users.updateUser(UserDetailDto().apply {
                addressRevision = 0
                email = "CLAIMED@example.invalid"
                firstname = "Rollback"
              }, 8)
            }
          }.exceptionOrNull()
        }
        // The other transaction passed the application check and is now waiting in the trigger.
        await().atMost(10, TimeUnit.SECONDS).until {
          db.queryForObject("""
              SELECT EXISTS (SELECT FROM pg_locks WHERE locktype='advisory' AND NOT granted
                AND classid=11704 AND database=(SELECT oid FROM pg_database WHERE datname=current_database()))
          """, Boolean::class.java) == true
        }
        future
      }
      assertThat(competingEdit!!.get(10, TimeUnit.SECONDS)).isInstanceOf(UserAlreadyExistsException::class.java)
      assertThat(db.queryForObject("select firstname from users where id=8", String::class.java)).isEqualTo("Ray")
      assertThat(db.queryForObject("select username from users where id=8", String::class.java))
          .isEqualTo("driver@example.invalid")
    }
  }
}

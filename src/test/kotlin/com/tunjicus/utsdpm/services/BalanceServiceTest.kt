package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.BalanceInput
import com.tunjicus.utsdpm.dtos.BalanceKind
import com.tunjicus.utsdpm.paired.PairedServer
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.*
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.server.ResponseStatusException

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BalanceServiceTest {
  private val server = PairedServer(port = 0)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val service get() = server.context.getBean(BalanceService::class.java)
  private val owner get() = UserPrincipal.fromUser(
      requireNotNull(server.context.getBean(UserRepository::class.java).findByIdAndEnabledTrue(1)))

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()

  @Test
  fun deletedRecipientsLosePrivateReviewsButRetainReservationAndEffectIdentity() {
    val id = UUID.randomUUID()
    val input = BalanceInput(BalanceKind.ADJUST, 11, 0, 20, "Correction")
    service.register(owner, id, input)
    assertThat(service.execute(owner, id).status).isEqualTo(SubmissionStatus.APPLIED)
    db.update("delete from users where id=11")
    fun count(table: String) = db.queryForObject("select count(*) from $table where request_id=?", Int::class.java, id)
    assertThat(count("balance_receipts")).isZero()
    assertThat(count("submission_request_keys")).isOne()
    assertThat(count("balance_effects")).isOne()
    assertThatThrownBy { service.register(owner, id, input) }
        .isInstanceOf(ResponseStatusException::class.java).hasMessageContaining("409")
  }

  @Test
  fun failedEffectRollsBackReversalAndOutboxAndLeavesReviewAvailable() {
    val id = UUID.randomUUID()
    val input = BalanceInput(BalanceKind.REVERSE, 8, 0, eventId = 1, eventRevision = 0)
    val review = service.register(owner, id, input)
    db.execute("alter table balance_effects add constraint reject_reversal check (kind <> 'REVERSE')")
    try {
      assertThatThrownBy { service.execute(owner, id) }.isInstanceOf(DataIntegrityViolationException::class.java)
      assertThat(service.lookup(owner, id)).isEqualTo(review)
      assertThat(db.queryForObject("select points from users where id=8", Int::class.java)).isEqualTo(4)
      assertThat(db.queryForObject("select ignored from user_dpms where user_dpm_id=1", Boolean::class.java)).isFalse()
      assertThat(db.queryForList("select * from decision_effects")).isEmpty()
      assertThat(db.queryForList("select * from mail_outbox")).isEmpty()
    } finally {
      db.execute("alter table balance_effects drop constraint reject_reversal")
    }
    assertThat(service.execute(owner, id).status).isEqualTo(SubmissionStatus.APPLIED)
  }

  @Test
  fun tiedTimestampsPreserveNewestFirstEvenWhenRequestIdsSortTheOtherWay() {
    val first = UUID(0, 1)
    val second = UUID(0, 2)
    val input = BalanceInput(BalanceKind.ADJUST, 9, 1, 20, "Correction")
    service.register(owner, first, input)
    service.execute(owner, first)
    service.acknowledge(owner, first)
    service.register(owner, second, input.copy(accountRevision = 2))
    service.execute(owner, second)
    val changes = service.state(owner, 9).changes
    assertThat(changes.map { it.requestId }).containsExactly(second, first)
    assertThat(changes.first().before).isEqualTo(changes.last().after)
  }
}

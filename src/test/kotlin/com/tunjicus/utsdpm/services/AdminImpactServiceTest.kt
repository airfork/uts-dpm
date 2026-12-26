package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.AdminInput
import com.tunjicus.utsdpm.paired.PairedServer
import java.time.Clock
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminImpactServiceTest {
  private val server = PairedServer(port = 0)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val service get() = server.context.getBean(AdminImpactService::class.java)
  private val now get() = server.context.getBean(Clock::class.java).instant()

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()

  private fun isolated(test: () -> Unit) {
    TransactionTemplate(server.context.getBean(PlatformTransactionManager::class.java)).executeWithoutResult {
      it.setRollbackOnly()
      test()
    }
  }

  private fun review(input: AdminInput) = checkNotNull(service.review(input))
  private fun count(table: String) = db.queryForObject("select count(*) from $table", Int::class.java)

  @Test
  fun resetIncludesDisabledPartTimersAndUsesInclusiveEasternEntryTime() = isolated {
    db.update("update users set enabled=false where id=10")
    db.update("update users set fulltime=true where id=9")
    db.update("update user_dpms set created_at='2026-06-25 12:00-04' where user_dpm_id=1")
    db.update("update user_dpms set created_at='2026-06-25 11:59:59.999999-04' where user_dpm_id=10")
    val input = AdminInput("RESET")
    val scope = review(input)
    val impact = scope.impact
    assertThat(impact.total).isEqualTo(9)
    assertThat(impact.changed).isOne()
    assertThat(impact.zero).isEqualTo(8)
    assertThat(impact.hidden).isEqualTo(13)
    assertThat(impact.recent).isEqualTo(12)
    assertThat(impact.pending).isOne()
    assertThat(impact.rows.single { it.id == 8 }.recent).isOne()
    assertThat(impact.rows.single { it.id == 10 }.recent).isEqualTo(11)

    service.apply(input, scope, 1, UUID.randomUUID(), now)
    assertThat(count("reset_effects")).isEqualTo(9)
    assertThat(count("reset_effects where recipient_id=10 and balance_before=0 and hidden=12")).isOne()
    assertThat(count("user_dpms where disposition='HIDDEN' and reset_by=1 and ignored and approved")).isEqualTo(13)
    assertThat(count("user_dpms where user_dpm_id in (2,3) and revision=0")).isEqualTo(2)
    assertThat(count("users where not fulltime and points<>0")).isZero()
    assertThat(count("users where id=9 and points=7")).isOne()
    assertThat(count("mail_outbox")).isZero()
    assertThat(review(input).impact.hidden).isZero()
  }

  @Test
  fun fingerprintsBindRelevantRevisionsWhenDisplayedCountsStayEqual() = isolated {
    val reset = AdminInput("RESET")
    val delete = AdminInput("DELETE", targetId = 4, replacementId = 5)
    val before = review(reset)
    val departure = review(delete)
    assertThat(review(reset)).isEqualTo(before)
    db.update("update user_dpms set notes='edited' where user_dpm_id=2")
    assertThat(review(reset).impact).isEqualTo(before.impact)
    assertThat(review(reset).fingerprint).isNotEqualTo(before.fingerprint)
    assertThat(review(delete).impact).isEqualTo(departure.impact)
    assertThat(review(delete).fingerprint).isNotEqualTo(departure.fingerprint)
    val changed = review(delete)
    db.update("update users set username=username where id=5")
    assertThat(review(delete).fingerprint).isNotEqualTo(changed.fingerprint)
    assertThat(review(delete).impact).isEqualTo(departure.impact)
  }

  @Test
  fun emailIncludesEnabledZeroBalancesAndTracksOnlyReviewedAccounts() = isolated {
    db.update("update users set enabled=false where id=8")
    val full = AdminInput("EMAIL", "FULL_TIME")
    val all = review(AdminInput("EMAIL", "ALL"))
    val part = review(AdminInput("EMAIL", "PART_TIME"))
    assertThat(all.impact.total).isEqualTo(10)
    assertThat(part.impact.rows.map { it.id }).doesNotContain(3, 8).contains(11)
    assertThat(service.review(AdminInput("EMAIL", "INDIVIDUAL", 8))).isNull()
    assertThat(review(AdminInput("EMAIL", "INDIVIDUAL", 11)).impact.target?.points).isZero()
    val original = review(full)
    assertThat(original.impact.rows.single().id).isEqualTo(3)
    db.update("update users set username=username where id=10")
    assertThat(review(full)).isEqualTo(original)
    db.update("update users set username=username where id=3")
    assertThat(review(full).fingerprint).isNotEqualTo(original.fingerprint)
  }

  @Test
  fun blankLegacyAddressCannotAuthorizeDeletion() = isolated {
    db.update("update users set username='   ' where id=8")
    assertThat(service.review(AdminInput("DELETE", targetId = 8))).isNull()
  }

  @Test
  fun legacyAddressPaddingIsNotPartOfTheDeletionChallenge() = isolated {
    db.update("update users set username='  Legacy@example.invalid  ' where id=8")
    val impact = review(AdminInput("DELETE", targetId = 8)).impact
    assertThat(impact.target?.email).isEqualTo("Legacy@example.invalid")
  }

  @Test
  fun deletionExcludesSelfAssignmentAndPreservesHistoricalAuthorAndOtherPrivateReceipts() = isolated {
    db.update("update users set managerid=4 where id=4")
    db.update("update user_dpms set user_id=4 where user_dpm_id=3")
    val input = AdminInput("DELETE", targetId = 4)
    for (replacement in listOf(null, 4, 8, 999)) {
      assertThat(service.review(input.copy(replacementId = replacement))).isNull()
    }
    val valid = input.copy(replacementId = 5)
    val scope = review(valid)
    assertThat(scope.impact.target?.email).isEqualTo("manager@example.invalid")
    assertThat(scope.impact.deleted).isOne()
    assertThat(scope.impact.surviving).isEqualTo(2)
    assertThat(scope.impact.rows.map { it.id }).containsExactly(8, 9)
    assertThat(scope.impact.pending).isOne()

    db.update("""
        insert into submission_request_keys select 1, gen_random_uuid() from generate_series(1,2)
    """)
    db.update("""
        insert into transfer_receipts(owner_id,request_id,input,labels,registered_at,status)
        select owner_id, request_id, '{}', case when row_number() over ()=1 then '{"4":"Morgan Brooks"}'::jsonb
            else '{"5":"Robin Patel"}'::jsonb end, now(), 'REJECTED' from submission_request_keys
    """)
    val manual = UUID.randomUUID()
    db.update("insert into submission_request_keys values(1,?)", manual)
    db.update("""
        insert into manual_receipts(owner_id,request_id,input,driver,type_name,group_name,registered_at,status,reason)
        values(1, ?, '{"recipientId":4,"notes":"private"}', 'Unavailable', 'type', 'group', now(), 'REJECTED', 'UNAVAILABLE_RECIPIENT')
    """, manual)
    service.apply(valid, scope, 1, UUID.randomUUID(), now)
    assertThat(count("users where id=4 or managerid=4")).isZero()
    assertThat(count("users where id in (8,9) and managerid=5")).isEqualTo(2)
    assertThat(count("user_dpms where user_id=4")).isZero()
    assertThat(count("user_dpms where create_id is null and author_id=4 and author_name='Morgan Brooks'")).isEqualTo(2)
    assertThat(count("manual_receipts")).isZero()
    assertThat(count("transfer_receipts")).isOne()
    assertThat(count("transfer_receipts where labels->>'5'='Robin Patel'")).isOne()
    assertThat(count("submission_request_keys")).isEqualTo(3)
  }

  @Test
  fun legacyCreatorReassignmentDoesNotCreditTheNextDepartingAccount() = isolated {
    // Before schema 6 deletion reassigned the FK to an admin, even after immutable authorship was introduced.
    db.update("update user_dpms set create_id=2 where user_dpm_id=1")
    val input = AdminInput("DELETE", targetId = 2)
    val scope = review(input)
    assertThat(scope.impact.total).isZero()
    assertThat(scope.impact.surviving).isZero()
    service.apply(input, scope, 1, UUID.randomUUID(), now)
    assertThat(count("user_dpms where user_dpm_id=1 and create_id is null and author_id=4")).isOne()
  }

  @Test
  fun deletionRedactsAllRecipientAmountsWithoutChangingAmbiguousOrAcceptedMailOutcomes() = isolated {
    val statuses = listOf("UNATTEMPTED", "FAILED", "ACCEPTED", "HELD", "UNCONFIRMED")
    for (status in statuses) {
      val id = UUID.randomUUID()
      db.update("insert into submission_request_keys values(1,?)", id)
      db.update("""
          insert into admin_jobs(owner_id,request_id,scope,input,fingerprint,status,created_at,resolved_at,acknowledged_at)
          values(1,?,'EMAIL:ALL:null','{"kind":"EMAIL","audience":"ALL"}','digest','APPLIED',now(),now(),now())
      """, id)
      db.update("""
          insert into balance_messages(reference,owner_id,request_id,recipient_id,points,address_revision,captured_at,status)
          values(gen_random_uuid(),1,?,8,4,0,now(),?)
      """, id, status)
    }
    val reset = AdminInput("RESET")
    service.apply(reset, review(reset), 1, UUID.randomUUID(), now)
    val delete = AdminInput("DELETE", targetId = 8)
    service.apply(delete, review(delete), 1, UUID.randomUUID(), now)
    assertThat(count("reset_effects where recipient_id=8")).isZero()
    assertThat(count("reset_effects")).isEqualTo(9)
    assertThat(count("balance_messages where points is not null")).isZero()
    assertThat(db.queryForList("select status from balance_messages", String::class.java))
        .containsExactlyInAnyOrder("HELD", "HELD", "HELD", "UNCONFIRMED", "ACCEPTED")
  }
}

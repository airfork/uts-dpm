package com.tunjicus.utsdpm.services

import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

enum class ResendResult { QUEUED, STALE, LIMITED }
enum class SaveResult { SAVED, GONE, INVALID_PASSWORD }

@Service
class AccessService(
    private val db: JdbcTemplate,
    transactions: PlatformTransactionManager,
    private val clock: Clock,
    private val encoder: PasswordEncoder,
    private val email: EmailService,
) {
  private val random = SecureRandom()
  private val tx = TransactionTemplate(transactions)
  private val independent = TransactionTemplate(transactions).apply {
    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
  }

  private class Account(
      val id: Int,
      val email: String,
      val kind: String,
      val addressRevision: Long,
      val credentialRevision: Long,
  )

  private fun usableAddress(address: String) =
      address.length in 1..255 && '\u0000' !in address && Charsets.UTF_8.newEncoder().canEncode(address)

  fun request(email: String, client: String) {
    // Pace every outcome outside the transaction. Delivery is always asynchronous.
    val start = System.nanoTime()
    val address = email.trim(' ')
    if (usableAddress(address)) {
      tx.executeWithoutResult {
        // Match resend's lock order. Account removal locks users before it
        // cascades to the access links that reserve may purge.
        val account = target(address)
        if (reserve(address, clientDigest(client))) account?.let(::enqueue)
      }
    }
    TimeUnit.NANOSECONDS.sleep(TimeUnit.MILLISECONDS.toNanos(75) - (System.nanoTime() - start))
  }

  fun resend(id: Int, email: String, kind: String): ResendResult = requireNotNull(tx.execute {
    if (!usableAddress(email)) return@execute ResendResult.STALE
    // Serialize the reviewed target with profile and credential edits before
    // waiting for the quota lock. KEY SHARE alone permits those updates.
    if (db.queryForList("select id from users where id=? for share", id).isEmpty()) {
      return@execute ResendResult.STALE
    }
    val account = target(email)
    when {
      account == null || account.id != id || account.email != email || account.kind != kind ->
          ResendResult.STALE
      !reserve(email, client = null) -> ResendResult.LIMITED
      else -> {
        enqueue(account)
        ResendResult.QUEUED
      }
    }
  })

  // Join the creating transaction. A new account's first invitation cannot
  // be blocked by unrelated public request traffic.
  fun enqueueSetup(userId: Int) {
    val address = db.queryForObject("select username from users where id=?", String::class.java, userId)
    val account = requireNotNull(target(requireNotNull(address)))
    require(account.id == userId && account.kind == "SETUP")
    enqueue(account)
  }

  // One IPv6 subscriber usually controls a whole /64, so count it as one client.
  private fun clientDigest(client: String): ByteArray {
    // A literal containing a colon is parsed without a name lookup.
    val network = if (':' in client) InetAddress.getByName(client) as? Inet6Address else null
    return digest(network?.address?.take(8)?.joinToString(":") ?: client)
  }

  // Admin resends have no client and keep a separate, smaller allowance.
  private fun reserve(address: String, client: ByteArray?): Boolean {
    val admin = client == null
    // Serialize the sliding window across app instances. Charge unknown,
    // ambiguous and disabled addresses equally, even without a target.
    db.queryForList("select pg_advisory_xact_lock(11705, 1)")
    val now = clock.instant()
    db.update("delete from access_requests where requested_at <= ?", Timestamp.from(now.minus(Duration.ofHours(1))))
    val inserted = db.update("""
        insert into access_requests (admin,address_digest,client_digest,requested_at)
        select ?, address, client, ? from (select sha256(convert_to(lower(trim(?)), 'UTF8')) as address, ?::bytea as client) x
        where (select count(*) from access_requests where admin=?) < ?
          and (select count(*) from access_requests where admin=? and address_digest=address) < 3
          and (select count(*) from access_requests where client_digest=client) < 20
    """, admin, Timestamp.from(now), address, client, admin, if (admin) 100 else 1000, admin)
    if (inserted == 1) purgeExpired()
    return inserted == 1
  }

  private fun purgeExpired() {
    db.update("""
        delete from access_links where id in (
            select id from access_links where expires_at<=? for update skip locked)
    """, Timestamp.from(clock.instant()))
  }

  // Always count disabled matches. The snapshots below are rechecked under
  // exclusive writer locks before either delivery or password replacement.
  private fun target(address: String): Account? = db.query("""
      select id,username,changed,enabled,address_revision,credential_revision
      from users where lower(trim(username))=lower(trim(?)) limit 2 for key share
  """, { row, _ ->
    if (!row.getBoolean("enabled")) null else Account(
        row.getInt("id"), row.getString("username"),
        if (row.getBoolean("changed")) "RESET" else "SETUP",
        row.getLong("address_revision"), row.getLong("credential_revision"))
  }, address).singleOrNull()

  private fun expiry(kind: String) =
      Timestamp.from(clock.instant().plus(if (kind == "SETUP") Duration.ofDays(7) else Duration.ofHours(1)))

  private fun enqueue(account: Account) {
    db.update("""
        insert into access_links (user_id,address_revision,credential_revision,kind,expires_at)
        values (?,?,?,?,?)
    """, account.id, account.addressRevision, account.credentialRevision, account.kind, expiry(account.kind))
  }

  @Synchronized
  fun drain() {
    independent.executeWithoutResult { purgeExpired() }
    while (!Thread.currentThread().isInterrupted && dispatchNext(email::sendAccess)) {
      // Claims are committed independently of any transport or shutdown error.
    }
  }

  private fun digest(token: String) = MessageDigest.getInstance("SHA-256").digest(token.encodeToByteArray())

  internal fun dispatchNext(send: (String, Boolean, String) -> Unit): Boolean {
    val token = independent.execute {
      val job = db.query("""
          select id,kind from access_links where status='PENDING' and expires_at>?
          order by id limit 1 for update skip locked
      """, { row, _ -> row.getLong("id") to row.getString("kind") },
          Timestamp.from(clock.instant())).singleOrNull() ?: return@execute null
      val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
      db.update("""
          update access_links set status='UNCONFIRMED',token_digest=?,expires_at=? where id=?
      """, digest(token), expiry(job.second), job.first)
      token
    } ?: return false

    independent.executeWithoutResult {
      val account = eligible(token)
      if (account == null) {
        db.update("update access_links set status='SUPPRESSED',token_digest=null where token_digest=?", digest(token))
      } else {
        send(account.email.trim(' '), account.kind == "SETUP", token)
        db.update("update access_links set status='ACCEPTED' where token_digest=?", digest(token))
      }
    }
    return true
  }

  fun check(token: String): String? = tx.execute { eligible(token)?.kind }

  fun save(token: String, password: String): SaveResult = requireNotNull(tx.execute {
    val account = eligible(token) ?: return@execute SaveResult.GONE
    if (!validNewPassword(password)) return@execute SaveResult.INVALID_PASSWORD
    val hash = requireNotNull(encoder.encode(password))
    db.update("update users set password=?,changed=true where id=?", hash, account.id)
    // The credential revision also revokes pending jobs and links after a
    // legacy password change. Preserve any unconfirmed provider evidence.
    db.update("update access_links set token_digest=null where user_id=?", account.id)
    SaveResult.SAVED
  })

  private fun eligible(token: String): Account? {
    if (token.length != 43) return null
    val digest = digest(token)
    // Discover the owner without locking the link. All writers acquire the
    // account first, and re-read the binding after any competing save commits.
    val address = db.queryForList("""
        select u.username from users u join access_links l on l.user_id=u.id
        where l.token_digest=? for no key update of u
    """, String::class.java, digest).singleOrNull() ?: return null
    db.queryForList("select pg_advisory_xact_lock(11704, hashtext(lower(trim(?))))", address)
    val account = target(address) ?: return null
    val expires = db.queryForList("""
        select expires_at from access_links where token_digest=? and user_id=?
          and address_revision=? and credential_revision=? and kind=?
          and status in ('UNCONFIRMED','ACCEPTED') for update
    """, Timestamp::class.java, digest, account.id, account.addressRevision,
        account.credentialRevision, account.kind).singleOrNull() ?: return null
    return account.takeIf { clock.instant() < expires.toInstant() }
  }
}

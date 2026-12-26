# Paired browser tests

Use a disposable backend checkout, a local Docker engine, Java 21 (`JAVA_HOME`), Bash and Python 3. Leave port 8080 free. The launcher uses the test classpath, generates a signing key and owns its PostgreSQL 16 container. It rejects inherited Spring, server, app and database configuration. Use a clean shell without credentials or active profiles.

Run `./paired.sh start` in the foreground. In a second shell in the same checkout, use the commands below. A private Unix socket under `target/` carries controls. The only HTTP listener is the normal Spring API on `127.0.0.1:8080`. Wait for readiness before starting the single browser worker.

| Command | Expected behavior |
| --- | --- |
| `./paired.sh advance-hour` | Advance the synthetic service clock one hour. Restart preserves elapsed time and reset returns it to noon. |
| `./paired.sh feed-default` | 20 synthetic shifts for Ray and three exclusions. Use `feed-large` for 120 with a second employee, `feed-change` for reassignment and a time change, or `feed-empty`, `feed-offline`, `feed-malformed`, `feed-duplicate` for failures. Reset restores the default. |
| `./paired.sh legacy-day` | Insert a timestamp without a snapshot on an unused fixture day. |
| `./paired.sh ready` | Verify schema and fixture version 9. Return both versions and the mail count as JSON. |
| `./paired.sh reset` | Drain work, close Spring, rebuild the owned database using `db_scripts/init.sql` and `src/test/resources/paired.sql`, empty the sink, invalidate tokens and restart. Run between scenarios. |
| `./paired.sh restart` | Drain work and restart Spring while preserving the database, signing key and mail sink. |
| `./paired.sh drain` | Drain committed access, decision and balance notices. |
| `./paired.sh mixed-mail` | For the next balance message to each fixture, reject account 8 before acceptance and lose the reply after accepting account 9. Reset clears the simulation. |
| `./paired.sh mail` | Drain, then print recorded recipient, subject, plain text and rendered HTML for each message. |
| `./paired.sh facts` | Drain, then count manual events, decision effects and accepted notices. Only fixed aggregate queries are exposed. |
| `./paired.sh stop` | Close Spring and dispose of the container. |

All accounts use `testAccount`. The clean install supplies `test@account.com` (Admin), `jane@doe.com` (Manager) and `john@doe.com` (Analyst). The version 9 seed adds these accounts at `@example.invalid`.

| Handle | ID | Case |
| --- | --- | --- |
| manager | 4 | Manages 8 and 9 |
| manager2 | 5 | Manages 10 and 11 |
| analyst | 6 | Analyst |
| supervisor | 7 | Supervisor |
| driver | 8 | Ray Test, part-time, +4 balance, event 1 approved +2 and event 2 pending −1 |
| alex-a and alex-b | 9 and 10 | Both named Alex Kim. ID 9 has +7 with no recent events. ID 10 has 12 recent approved events, IDs 10–21, and a historical ignored +120 event. |
| forced | 11 | Driver requiring password change |

The service clock reads noon Eastern on December 25, 2026. The shift provider returns 20 published Gold shifts. The mail transport records rendered messages in memory. To check startup guards, authentication, restart and reset independently, run `./mvnw test -Dtest=PairedServerTest`. This test uses an ephemeral API port.

## Optional walkthrough data

Use this only for exploratory sessions in a **separate disposable checkout**. The normal browser tests depend on the smaller original seed. From the root of the disposable copy, before first launch, run

```sh
cat docs/paired-preview.sql >> src/test/resources/paired.sql
./paired.sh start
```

This adds fictional accounts and events, using the built-in test password. It checks that the paired test database contains exactly 150 users, 4,000 DPMs and 80 pending decisions before committing. The default manager sees 24 pending decisions. Balance is independent of visible history. The historical rows have no new decision receipts. Approve a new entry to try reversing it.

Use `./paired.sh reset` in a second terminal in the same directory to restore the expanded data and sign in again. Stop with `./paired.sh stop`. Never append twice or commit the modified test resource. Use a new copy for automated tests.

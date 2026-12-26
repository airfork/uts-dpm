# PostgreSQL recovery rehearsal · 2026-12-25

**Synthetic recovery passed on PostgreSQL 16.13 and 17.12. Keep release on hold.** Both versions reproduced an independent bootstrap failure in the source associated with the previous release. The hosted patch reported for planning was 17.11. These runs establish neither the live schema nor enough free space in a 1 GB plan.

The figures below describe schema version 8. Version 9 adds [one nullable column](../../db_scripts/migrations/014-client-limits.sql) for recovery limits. `drill.py`, `observed.py` and `preflight-test.py` passed again with it.

## Reproduce

Use Python 3, Git history containing `cd40d563`, Docker and the two cached images below. Run from the backend root.

```sh
python3 docs/rehearsal/drill.py --sentinel
python3 -u docs/rehearsal/drill.py
```

Run the commands separately. The first intentionally exited 1 before the drill and again after implementation. It passed one marker instead of two for December 24 to the same comparator used by the drill, which raised `Mismatch in Eastern marker multiplicities`. The second exited 0 on both majors combined. An early run caught a comparison bug that excluded the existing `dpm_groups.group_name` along with the new `user_dpms.group_name`. The final exclusions are specific to each table.

The drill accepts no connection arguments, disables image pulls, creates a fresh networkless container per major, disables TCP listening and uses only its local socket through Docker. There are no host mounts, published ports, application workers or external services. The archive stays in the container. The script stops its own auto-removed container after each run. All recovery targets are additional empty databases in the same disposable cluster.

| Input | Identity |
| --- | --- |
| Backend SQL and fixtures | `297cb863c45490dd3cfc4cf0983386eea6434385` |
| Git trees for `db_scripts` and `src/test/resources/legacy` | `0c2b974584a15db9de56591218f875eb95909793` and `d231c8d739214068dc7b6fade3b13dbc3fa065c5` |
| `postgres:16-alpine` image | `sha256:4e6e670bb069649261c9c18031f0aded7bb249a5b6664ddec29c013a89310d50` |
| `postgres:17` image | `sha256:1b1eb5b6a5814539681da4115da7c68dba070af277f94e0a771b05d3b2ff4b3a` |

## Three separate starting points

The deployed-source probe runs first. Before the clean bootstrap, the legacy bootstrap and the upgrade, the script moves the previous include directory aside and creates an empty one. Each bootstrap gets only its own files. The upgrade gets only the candidate migrations. Missing inputs cannot be supplied by a prior bootstrap.

1. The current `db_scripts/init.sql` completed against a clean database. It installed version 8. The normalized schema-only dump matched the upgraded database on the same major, excluding only randomized psql restrict keys.
2. The populated path used the curated bootstrap in `src/test/resources/legacy/35e9444`, its synthetic identities, the adjacent `legacy/records.sql` and [scale.sql](scale.sql). The test bootstrap substitutes account seeds and omits an unused historical table script. The resulting nine tables are the full legacy scope of this drill.
3. An independent empty database received the init script and first four referenced DDL files from `cd40d563eedd7a67356912e76f1ae0231b566795`. Both runs stopped in `create_dpms.sql` with `relation "dpm_groups" does not exist` before any seeds. Inspection with `git diff 35e9444 cd40d563 -- db_scripts` also shows missing order setup, creation of types before colors, and a missing type foreign key in the event DDL. This failure rules out assuming that source bootstrap models the deployed database. Reconcile actual schema, keys, order, relationship integrity, occupied days and eligibility under separate authority before relying on this upgrade.

## What the checks proved

- The synthetic dataset has 1,004 accounts and 20,004 events. Each approved/ignored flag combination occurs 5,001 times. It includes the historical overnight case, a hidden 120-point event and a stored balance of 4 that differs from visible history. The drill compares all legacy rows grouped by table using sorted JSON and SHA-256 plus counts, including IDs, exact balances, roles, assignments, labels, timestamps, notes, and event flags. It compares every legacy sequence's last value and called flag, eight in total.
- The script independently checked that all three clean accounts and all 1,004 upgraded accounts were enabled, with account, address, credential and report revisions at zero. All 30 type revisions and all six group revisions also started at zero. These checks include accounts and catalog entries outside the pending queue. Existing roles and catalog rows were seeded before the revision triggers were installed, so zero is expected for these fixtures. The legacy password-change flag is preserved independently. An enabled account does not itself establish valid credentials or access.
- All 5,001 pending events were visible to the synthetic admin and 2,500 to the assigned manager. The 7,501 ordered event, recipient, assignment and eligible viewer tuples matched before and after, including the enabled and disposition checks after migration. Every event joined to its recipient, eligible manager, creator, type and group. All author and catalog snapshots matched, revisions started at zero and unknown historical source, suggestion and disposition stayed null. New tables for mail, access links, private receipts, effects and batch details were empty. This checks database state only. Delivery, login and application hold behavior require separate tests.
- After fixture writers exited, the script verified zero client backends on the target. It took a custom-format `pg_dump` and restored with `pg_restore --exit-on-error` to a new database created from `template0`. The schema, all legacy rows, sequence states, scope and marker counts matched before migration. No application or mail drain is simulated here.
- Without acknowledgement the installer refused the timestamps and reported all counts. Eastern November 1 held two markers in the repeated hour. December 24 held two, including 04:59:59 UTC on December 25. December 25 held one at 05:00 UTC. Refusal and acknowledged rehearsal rollback each left the legacy comparisons intact. Acknowledgement here covers deliberately ambiguous synthetic data only.
- After commit, database restart and installer rerun, version 8, legacy checks, exact marker IDs and timestamps, and all three reserved days matched. No details were invented. All upgraded table fingerprints and sequences matched across restart and retry. Before any write probe, the same archive restored again to a different new database with the original schema and all legacy comparisons intact. Finally, for each day a transaction deleted the old timestamp rows and tried to insert a replacement marker with an explicit ID. Each hit `autogen_days_pkey`, rolled back and left the committed snapshot unchanged.

## Timing and sampled space

Wall seconds include Docker exec, client startup and sampling overhead. Max takes the largest start, concurrent and end observation of `pg_database_size`, which includes indexes. Samples counts the additional observations from a separate database during each command. The last column sums `pg_indexes_size` for public tables at the end and is already part of DB size. All sizes in bytes.

| PG | Phase | Seconds | Start | Sampled max | End | Samples | End indexes |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 16 | Clean | 0.267 | 7537167 | 9362455 | 9362455 | 60 | 638976 |
| 16 | Backup | 0.140 | 13073431 | 13073431 | 13073431 | 21 | 1163264 |
| 16 | First restore | 0.359 | 7537167 | 13360151 | 13360151 | 55 | 1163264 |
| 16 | Rollback | 1.118 | 13081623 | 26917911 | 24910871 | 210 | 2965504 |
| 16 | Commit | 1.236 | 24910871 | 36723735 | 36723735 | 221 | 4767744 |
| 16 | Retry | 0.093 | 36723735 | 36723735 | 36723735 | 3 | 4767744 |
| 16 | Second restore | 0.283 | 7537167 | 13360151 | 13360151 | 46 | 1163264 |
| 17 | Clean | 0.164 | 7602703 | 9418419 | 9418419 | 6 | 638976 |
| 17 | Backup | 0.117 | 13129395 | 13129395 | 13129395 | 4 | 1163264 |
| 17 | First restore | 0.189 | 7602703 | 13416115 | 13416115 | 8 | 1163264 |
| 17 | Rollback | 0.509 | 13129395 | 26973875 | 24966835 | 25 | 2965504 |
| 17 | Commit | 0.522 | 24966835 | 36787891 | 36787891 | 27 | 4767744 |
| 17 | Retry | 0.084 | 36787891 | 36787891 | 36787891 | 2 | 4767744 |
| 17 | Second restore | 0.188 | 7602703 | 13416115 | 13416115 | 7 | 1163264 |

Custom archives occupied another 148,297 bytes on PG16 and 148,728 on PG17. Logical rollback left roughly 11.8 MB additional database space allocated on both versions. Allow for this growth before attempting a subsequent commit. Sampling can miss short spikes. The measurements exclude WAL, other databases, backup storage and infrastructure overhead. The workload has repetitive synthetic data and no live traffic. These times cannot establish a maintenance window or hosted recovery objective.

## Recovery boundary

Before accepting work, keep writers and schedulers closed, verify the archive by restoring elsewhere and reconcile all facts against the paused source. The second restore tested recovery after schema commit while that point was still current. Routing to the restored database, compatibility with actual previous artifacts, real operational controls and hosted capacity remain open. After any accepted write, pause again, preserve current transactions and receipts and reconcile forward. Never overlay an old dump or replay uncertain mail. This database-only exercise ends before accepting work.

## Spring cutover and stale clients

Run `shasum -a 256 -c docs/rehearsal/schema.sha256` from this repository to check the install entry point, scripts and migrations. Run `./mvnw -Dkotlin.compiler.daemon=false test -Dtest=CutoverDrillTest,LegacyClientTest` with Java 21, the two PostgreSQL images and Docker. Neither test accepts an external database or mail destination.

The application drill is a separate, smaller upgrade. CutoverDrillTest starts Spring over the upgraded 35e9444 synthetic records on PostgreSQL 17. A test filter allows login and a short read list, and a test scheduler holds polls. A valid correction and mail request must receive 503 while closed. The migrated queue and dump must match through an explicit empty drain. With writes admitted, an eligible message must stay unattempted until polls are admitted. A row lock holds a delivery in flight while admission closes. Closing must wait. After drain the stored balance is 3 with one matching effect, the job is applied and the one accepted test message has an unconfirmed acknowledgement. Restart closed, verify receipts and all persisted data, then reopen. Replays must preserve the result and another attempt at that delivery must return 409.

LegacyClientTest starts a normal paired instance with no hold. It checks fresh authorized reads around incompatible old requests, all public table and sequence state, and zero sink delivery. Missing endpoints can dispatch to a 401 even with a current session. The separate checks for retired profile, AutoGen and file reads require 410. The profile and AutoGen response directs the caller to refresh. An already open old browser can hide that guidance.

The filter and scheduler are confined to test sources. They do not establish an operator-controlled pause on Heroku or a drain of real in-flight requests. Do not use these tests as permission to open production writes.

## Release preparation · startup hold

The earlier drill above uses a **test-only drain**. This candidate separately enforces **closed startup**. In a valid production configuration, only the sole active profile `prod` and the exact process environment entry `APP_RELEASE_STATE=OPEN` together admit requests and register the scheduler. The switch is read at startup. It cannot be opened by a request, a Spring property, a JVM property or an entry that start.sh converts into a JVM property. An absent or unrecognized value keeps production closed. Mixed profiles are unsupported. Always verify the actual profile, provider, recipient and transport configuration separately.

While held, every request reaching the servlet filter receives HTTP 503 with no-store, including login and reads. Scheduled workers and cache maintenance are absent. A bad configuration or an old schema may prevent startup entirely. An upstream maintenance page or a failed process is insufficient evidence. Require a healthy application process, a direct isolated 503 probe and unchanged queues. Verify authorized reads and stale responses separately on an isolated copy with synthetic providers.

Local development requires the sole local profile, no release setting, the loopback server address and a simple loopback PostgreSQL URL. Avoid tunnels and forwarded databases. The paired test launcher uses its own sink and isolated profile. Neither is an operational mode.

**External controls are still essential.** Block traffic first. Account for pending responses, legacy async email, scheduled cleanup, other writers and one-off processes. Prove drain and zero overlapping processes before the recovery snapshot or migration. A restart cannot retroactively quiesce another process. [Heroku maintenance mode](https://devcenter.heroku.com/articles/maintenance-mode) controls routing. [Preboot](https://devcenter.heroku.com/articles/preboot) can overlap releases. Keep that overlap out of the cutover. Once an open process starts, expect worker transactions and external effects immediately, even with HTTP admission blocked upstream. From that point preserve current state, pause and reconcile forward. Never replay ambiguous mail or replace accepted work with a prior backup.

## Additional isolated checks

See [preflight instructions](preflight.md) for the independently testable legacy read checks. Use the backend root, Java 21, Python 3, Docker and cached postgres:17. The commands below have no production target. The held JAR check uses a private temporary working directory, an explicit synthetic environment, a loopback database on a random port, and an application port assigned by the OS. It never requests delivery.

```sh
python3 -B docs/rehearsal/preflight-test.py
python3 -B -u docs/rehearsal/observed.py
shasum -a 256 -c docs/rehearsal/schema.sha256
./mvnw -Dkotlin.compiler.daemon=false clean verify
python3 -B docs/rehearsal/held-jar.py
```

- [observed.py](observed.py) uses an offline synthetic variant with 20,004 active-table events and 5,000 archive rows, including historical IDs without current owners. It adds an independent archive sequence, renames the current type sequence and removes the event-to-type foreign key. An unacknowledged migration must fail. The rehearsal checks rollback, commit and restoration into another empty database. It compares every original row in all ten tables, the nine legacy sequence states, reviewer scope, exact marker timestamps and IDs, and Eastern reservations without invented details. It checks the upgraded snapshots and empty work tables.
- The installer preserves this variant's missing type key. In the restored copy, an injected orphan must cause SQLSTATE 23503 on validation. The test rolls that change back, checks the baseline and validates the original relationship on clean records before upgrade. No installer or pinned SQL changed. Treat any real correction as a separate reviewed database action requiring a current snapshot, drained traffic, bounded locks and explicit approval. Preserve historical archives separately. Do not join them into current balances or remap their departed identities.
- [ReleaseStartupTest](../../src/test/kotlin/com/tunjicus/utsdpm/paired/ReleaseStartupTest.kt) uses fresh application contexts with an injected environment and test transports. Held starts preserve an eligible queued message through shutdown. Opening registers the tasks and delivers once to the fake sink. [held-jar.py](held-jar.py) separately tests the packaged production profile against the upgraded synthetic variant with no release switch.

### Optional local workbook measurement

The [isolated measurement](ExportLoadTest.kt) adds synthetic DPMs to the paired PG16 fixture. Use a **disposable checkout** of this candidate with a clean environment, the same prerequisites as the paired launcher and no running paired server. Run these commands in that copy only. The extra test is outside the ordinary build.

```sh
cp -n docs/rehearsal/ExportLoadTest.kt src/test/kotlin/com/tunjicus/utsdpm/controllers/
TMP_LOAD=$(mktemp -d)
./mvnw -Dkotlin.compiler.daemon=false -Djava.io.tmpdir="$TMP_LOAD" -Dtest=ExportLoadTest test
```

Both workbooks opened as ZIP archives with the expected worksheet row count. The first measured 4,015 rows, 331,400 bytes, 148 ms preview and a 605 ms download window. The second measured 20,015 rows, 1,532,338 bytes, 114 ms preview and a 461 ms window after warm-up. Respectively, 27 and 20 concurrent database updates to an unchanged balance took at most 3 ms and 1 ms. Sampled JVM heap use was 228,336,968 and 224,561,656 bytes. Sampled POI temporary file sizes reached 331,271 and 1,532,172 bytes and returned to zero.

These numbers are two local observations. They include the test runtime and sampling loop. They exclude native memory and do not bound peaks. The client read promptly. The updates may miss the short interval of the final lock. They do not represent user workflow latency. Repeat on target-sized hardware with realistic data and slow or interrupted clients before accepting the limit.

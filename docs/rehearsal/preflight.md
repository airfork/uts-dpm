# Legacy PostgreSQL preflight

**Keep the release on hold.** [preflight.sql](preflight.sql) collects schema metadata, sizes and aggregate counts only. A complete report means the queries ran. It grants no authority to change a database, resolve a service day or open the service.

## Reproduce offline

From the backend root, use Python 3 and the cached Docker image `postgres:17` with a local Docker daemon.

```sh
python3 -B docs/rehearsal/preflight-test.py
shasum -a 256 -c docs/rehearsal/schema.sha256
```

The test accepts no arguments. It uses the [rehearsal](README.md) cluster helper with no network or host mounts. It loads the curated bootstrap, synthetic records and scale fixture. One copy has an extra archive, a missing event type foreign key, synthetic orphans, ambiguous access, bad sequence state and corrupt catalog order. Separate checks exercise the populated baseline, compare schema, rows and all eight sequence states before and after inspection, then introduce additional drift and a permissions failure. The installer is never invoked.

## Read the report

Use a fresh PostgreSQL 17 psql session with startup files disabled and file input only within the approved scope. The script sets stop-on-error, terse errors and one read-only repeatable-read transaction. Lock, statement and whole-transaction limits are 2, 10 and 30 seconds. It ends with rollback. Require successful exit, completed rollback and `complete=true`. Treat errors, timeouts, missing output or unknown shape as stops. Discard a partial report. Do not troubleshoot by printing samples.

- Compare encoding, locale, collation versions and extensions with the intended restore environment, including PL/pgSQL. Index bytes are included in public relation bytes and both are included in database size. These observations cannot establish free capacity, transient growth, backup space or a recovery window.
- The baseline has nine ordinary public tables, eight owned serials and no application routines or user triggers. The optional tenth table `dpms_og` is reported separately and expected to have an owned serial, primary key, unique ID index and no foreign keys. Its historical references may no longer resolve. Preserve the archive and assess those counts separately. Compare the exact schema before making any change.
- Missing required columns, incompatible base types or missing tables suppress row checks. Other differences still permit diagnostic counts. Review each nonzero drift counter. Column comparisons cover types, lengths, nullability, collations and defaults. Serial defaults are counted separately. Key comparison includes validation and referential actions. Index comparisons include multiplicity. Names of indexes and owned sequences can vary. Missing primary keys can inflate join counts. A missing type FK requires separate resolution even when all events join.
- Sequence state can change independently of the transaction snapshot. Compare expected serial count with both owned and public counts. Check ownership/default drift, options, lag and exhaustion. Invisible state or an uncalled serial with existing positive IDs needs separate review. Recheck after all writers have drained.
- Every finite Eastern day needs reconciliation, including days with a single marker. Duplicate days count groups with multiple submissions. Extra markers count rows after the first on those days. Nonfinite timestamps block conversion. No actual date is returned.
- Check all event and pending references, blank labels, missing assignments, role discrepancies and canonical username collisions. An account without a role is a driver. Review eligibility counts assume enabled on upgrade, the legacy password-change flag and a single recognized reviewer membership. Require at least one eligible admin. Verify real access separately. Each such admin can see each pending event with a recipient. A qualified assigned manager adds one reviewer pair.
- Only the latest saved catalog order by update time and then descending ID is parsed. Malformed input and invalid group or type shapes require review. The application ignores retired IDs and appends unlisted active entries. Review omissions, duplicates, misplaced references and missing color or group links before trusting the resulting order.

Any uncertainty requires a separate decision. These counts alone cannot establish schema equivalence, successful migration, operational readiness or recovery.

"""Exercise only a fresh, offline postgres:17 cluster. No connection arguments."""
import json
import sys

from drill import Cluster, FIXTURES, HERE, INIT, LEGACY, ROOT, equal, run


def inspect(pg, db, **expected):
    sql = (HERE / 'preflight.sql').read_text()
    output = pg.execute('psql', '-XqAt', '-U', 'postgres', '-d', db, '-f', '-', stdin=sql)
    facts = {}
    for line in output.splitlines():
        row = json.loads(line)
        equal('duplicate keys', set(row) & facts.keys(), set())
        facts.update(row)
    for key, value in expected.items():
        if facts.get(key) != value:
            raise AssertionError(f'{db} {key} expected {value}, got {facts.get(key)}')
    for value in ('example.invalid', '2026-', '2023-', '999999', 'SENSITIVE'):
        equal('private values in output', value in output, False)
    return facts


def test(pg):
    pg.ready()
    pg.stage('legacy', f'{LEGACY}/.')
    pg.execute('createdb', '-U', 'postgres', 'legacy')
    pg.psql('legacy', '-f', f'{INIT}/init.sql')
    pg.psql('legacy', stdin=(FIXTURES / 'records.sql').read_text() + '\n' + (HERE / 'scale.sql').read_text())
    pg.execute('createdb', '-U', 'postgres', '-T', 'legacy', 'broken')
    pg.sql('broken', (ROOT / 'db_scripts/scripts/create_old_user_dpms.sql').read_text() + """
        ALTER TABLE old_user_dpms RENAME TO dpms_og;
        ALTER TABLE dpms_og DROP CONSTRAINT users_id_dpms_createid_fk, DROP CONSTRAINT users_id_dpms_userid;
        ALTER TABLE user_dpms DROP CONSTRAINT dpms_id_new_user_dpms_dpm_id_fk;
        ALTER SEQUENCE users_id_seq RENAME TO custom_users;
        ALTER INDEX users_id_uindex RENAME TO custom_index;
        UPDATE user_dpms SET dpm_id=999999 WHERE user_dpm_id IN (-701,-702);
        UPDATE users SET managerid=999999, username=' ADMIN@EXAMPLE.INVALID ' WHERE id=-701;
        INSERT INTO roles(name) VALUES ('ADMIN'), ('SENSITIVE');
        INSERT INTO auto_submissions(submitted) VALUES ('infinity');
        UPDATE dpm_order SET dpm_order='SENSITIVE';
        SELECT setval('custom_users', 1);
        SELECT setval('roles_role_id_seq', 2147483647);
        SET session_replication_role=replica;
        INSERT INTO user_roles(user_id,role_id) VALUES (-701,999999), (999999,2);
        INSERT INTO dpms_og(createid,userid,block,date,dpmtype,points,created,location,starttime,endtime)
        VALUES (999999,999999,'SENSITIVE',current_date,' ',1,now(),'OFF','12:00','13:00');
        UPDATE user_dpms SET create_id=999999 WHERE user_dpm_id=-703;
        UPDATE user_dpms SET user_id=999999 WHERE user_dpm_id=-704;
        UPDATE dpms SET dpm_group_id=999999, w2w_color_id=999999 WHERE dpm_id=3;
    """)
    inspect(pg, 'broken', archive_tables=1, missing_keys=1, missing_type_fk=True, index_drift=0,
            archive_events=1, archive_missing_creator=1, archive_missing_recipient=1,
            archive_blank_label=1, missing_type=2, pending_missing_type=1, missing_creator=1,
            missing_recipient=1, missing_group=10001, orphan_group=1, orphan_color=1,
            missing_manager=1, pending_unassigned=1, duplicate_usernames=1, invalid_roles=1,
            duplicate_roles=1, orphan_role=1, orphan_member=1, nonfinite_markers=1,
            malformed_order=1, serial_drift=0, serial_lag=1, serial_exhausted=1, serials=9)
    print('PASS historical table, absent type FK, unreadable order, broken references, role and serial drift')

    pg.sql('broken', """
        INSERT INTO dpm_order(dpm_order,updated_at) VALUES
            ('[{"group":6,"dpms":[1,1,29,999999]}]',now()),
            ('SENSITIVE',now()-interval '1 day');
        UPDATE dpm_order SET updated_at=now() WHERE dpm_order_id=1;
    """)
    inspect(pg, 'broken', extra_keys=0, malformed_order=0, duplicate_types=1, omitted_groups=5,
            unknown_or_misplaced_types=3, omitted_types=28)
    pg.sql('broken', """
        UPDATE dpm_order SET dpm_order='[null,{},{"group":0,"dpms":1},
            {"group":1,"dpms":["1",1.5,2147483648,null,{}]},{"group":9999999999,"dpms":[]}]';
    """)
    inspect(pg, 'broken', malformed_order=0, invalid_groups=4, invalid_types=5)
    for value in ('{}', '[{"group":1,"group":2,"dpms":[]}]', '[1e999999]', r'["\u0000"]'):
        pg.sql('broken', f"UPDATE dpm_order SET dpm_order='{value}'")
        inspect(pg, 'broken', malformed_order=1)
    pg.sql('broken', 'DELETE FROM dpm_order')
    inspect(pg, 'broken', order_rows=0, omitted_groups=6, omitted_types=29)
    print('PASS latest order, ties, misplaced, duplicate, missing and malformed entries')

    def snapshot():
        return pg.schema('legacy'), pg.facts('legacy'), pg.sequences('legacy')

    before = snapshot()
    inspect(pg, 'legacy', archive_tables=0, missing_keys=0, extra_keys=0, missing_type_fk=False,
            index_drift=0, column_drift=0, serial_drift=0, serial_lag=0, serial_exhausted=0,
            serials=8, accounts=1004, no_role=1001, eligible_admins=1, eligible_managers=1,
            missing_roles=0, invalid_roles=0, duplicate_roles=0, duplicate_usernames=0,
            missing_manager=0, ineligible_manager=0, events=20004, pending=5001,
            pending_unassigned=0, pending_reviewer_pairs=7501, missing_type=0, missing_group=0,
            blank_labels=0, nonfinite_markers=0, finite_markers=5, eastern_days=3,
            duplicate_days=2, extra_markers=2, malformed_order=0, invalid_groups=0,
            invalid_types=0, omitted_groups=0, omitted_types=0, read_only='on',
            isolation='repeatable read', complete=True)
    equal('legacy schema, rows and sequence states', snapshot(), before)
    print('PASS populated drill, read-only isolation, no logical changes')

    pg.sql('legacy', """
        SET session_replication_role=replica;
        UPDATE users SET changed=false WHERE id=1;
        UPDATE dpm_groups SET group_name=' ' WHERE dpm_group_id=2;
        UPDATE roles SET name='OTHER' WHERE name='ANALYST';
        ALTER TABLE user_roles DROP CONSTRAINT user_roles_pk;
        INSERT INTO user_roles VALUES (3,2);
        ALTER TABLE users ALTER COLUMN changed DROP DEFAULT, ALTER COLUMN managerid DROP NOT NULL;
        ALTER TABLE users ALTER COLUMN firstname TYPE varchar(61);
        ALTER SEQUENCE users_id_seq OWNED BY NONE;
        ALTER TABLE dpms ALTER COLUMN dpm_id SET DEFAULT nextval('roles_role_id_seq');
        DROP INDEX new_user_dpms_id_uindex;
        SELECT setval('dpm_groups_dpm_group_id_seq',1,false);
    """)
    inspect(pg, 'legacy', eligible_admins=0, ineligible_manager=504, pending_unassigned=2501,
            pending_reviewer_pairs=2500, missing_roles=1, multi_role=1, blank_labels=10002,
            missing_keys=1, column_drift=3, serial_drift=2, serial_uncertain=2, index_drift=2)
    pg.sql('legacy', """
        CREATE ROLE limited;
        GRANT SELECT ON ALL TABLES IN SCHEMA public TO limited;
        REVOKE SELECT ON public.users FROM limited;
    """)
    # No ON_ERROR_STOP command-line option. The file must set it itself.
    pg.execute('psql', '-XqAt', '-U', 'postgres', '-d', 'legacy', '-f', '-',
               stdin='SET ROLE limited;\n' + (HERE / 'preflight.sql').read_text(),
               expect_error='permission denied for table users')
    pg.sql('legacy', 'DROP TABLE dpm_order')
    result = inspect(pg, 'legacy', shape_usable=False)
    equal('no data queries after missing table', 'accounts' in result, False)
    print('PASS missing order table, bad keys, ownership, defaults, labels and assignments')


if __name__ == '__main__':
    if sys.argv[1:]:
        raise SystemExit('No arguments accepted')
    cluster = Cluster('postgres:17')
    try:
        test(cluster)
    finally:
        run('docker', 'stop', cluster.id)

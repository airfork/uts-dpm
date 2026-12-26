-- PG17 psql file. Aggregate reconnaissance only. Any error, incomplete report,
-- drift or unresolved marker keeps the release on hold. No installer calls.
\set ON_ERROR_STOP on
\set VERBOSITY terse
\pset pager off
\pset format unaligned
\pset tuples_only on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '10s';
SET LOCAL transaction_timeout = '30s';
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL row_security = off;

SELECT json_build_object(
    'server',current_setting('server_version_num'), 'read_only',current_setting('transaction_read_only'),
    'isolation',current_setting('transaction_isolation'), 'encoding',pg_encoding_to_char(encoding),
    'collation',datcollate, 'ctype',datctype, 'provider',datlocprovider,
    'collation_version',datcollversion, 'actual_version',pg_database_collation_actual_version(oid),
    'extensions',(SELECT json_object_agg(extname,extversion ORDER BY extname) FROM pg_extension),
    'database_bytes',pg_database_size(oid),
    'public_bytes',(SELECT sum(pg_total_relation_size(relid)) FROM pg_stat_user_tables WHERE schemaname='public'),
    'index_bytes',(SELECT sum(pg_indexes_size(relid)) FROM pg_stat_user_tables WHERE schemaname='public')
) FROM pg_database WHERE datname=current_database();

-- Curated 35e9444 baseline plus optional historical archive. Accept renamed
-- sequences only when ownership and default agree. Never emit default text.
SELECT to_regclass('public.dpms_og') IS NOT NULL AS archive \gset
WITH columns_expected(tbl,col,kind,required,def) AS (VALUES
    ('auto_submissions','submitted','timestamp with time zone',true,NULL),
    ('auto_submissions','auto_submission_id','integer',true,'serial'),
    ('dpm_groups','dpm_group_id','integer',true,'serial'),
    ('dpm_groups','group_name','character varying(500)',true,NULL),
    ('dpm_groups','active','boolean',true,'true'),
    ('dpm_groups','created_at','timestamp with time zone',true,'now()'),
    ('dpm_groups','updated_at','timestamp with time zone',true,'now()'),
    ('dpm_order','dpm_order_id','integer',true,'serial'),
    ('dpm_order','dpm_order','character varying',true,NULL),
    ('dpm_order','created_at','timestamp with time zone',true,'now()'),
    ('dpm_order','updated_at','timestamp with time zone',true,'now()'),
    ('dpms','dpm_id','integer',true,'serial'),
    ('dpms','dpm_group_id','integer',true,NULL),
    ('dpms','name','character varying(255)',true,NULL),
    ('dpms','points','smallint',true,NULL),
    ('dpms','active','boolean',true,'true'),
    ('dpms','w2w_color_id','integer',false,NULL),
    ('dpms','created_at','timestamp with time zone',true,'now()'),
    ('dpms','updated_at','timestamp with time zone',true,'now()'),
    ('dpms_og','id','integer',true,'serial'),
    ('dpms_og','createid','integer',true,NULL),
    ('dpms_og','userid','integer',true,NULL),
    ('dpms_og','block','character varying(20)',true,NULL),
    ('dpms_og','date','date',true,NULL),
    ('dpms_og','dpmtype','text',true,NULL),
    ('dpms_og','points','smallint',true,NULL),
    ('dpms_og','notes','text',false,NULL),
    ('dpms_og','created','timestamp with time zone',true,NULL),
    ('dpms_og','approved','boolean',true,'false'),
    ('dpms_og','location','character varying(10)',true,'''N/A''::character varying'),
    ('dpms_og','starttime','time without time zone',true,NULL),
    ('dpms_og','endtime','time without time zone',true,NULL),
    ('dpms_og','ignored','boolean',true,'false'),
    ('roles','role_id','integer',true,'serial'),
    ('roles','name','character varying(100)',true,NULL),
    ('user_dpms','user_dpm_id','integer',true,'serial'),
    ('user_dpms','create_id','integer',true,NULL),
    ('user_dpms','user_id','integer',true,NULL),
    ('user_dpms','block','character varying(20)',true,NULL),
    ('user_dpms','date','date',true,NULL),
    ('user_dpms','dpm_id','integer',true,NULL),
    ('user_dpms','points','smallint',true,NULL),
    ('user_dpms','notes','text',false,NULL),
    ('user_dpms','created_at','timestamp with time zone',true,NULL),
    ('user_dpms','approved','boolean',true,'false'),
    ('user_dpms','location','character varying(10)',true,'''N/A''::character varying'),
    ('user_dpms','start_time','time without time zone',true,NULL),
    ('user_dpms','end_time','time without time zone',true,NULL),
    ('user_dpms','ignored','boolean',true,'false'),
    ('user_roles','user_id','integer',true,NULL),
    ('user_roles','role_id','integer',true,NULL),
    ('users','id','integer',true,'serial'),
    ('users','managerid','integer',true,NULL),
    ('users','username','character varying(255)',true,NULL),
    ('users','password','character(60)',true,NULL),
    ('users','firstname','character varying(60)',true,NULL),
    ('users','lastname','character varying(255)',true,NULL),
    ('users','fulltime','boolean',true,'false'),
    ('users','changed','boolean',true,'false'),
    ('users','points','smallint',true,'0'),
    ('users','added','timestamp without time zone',false,'now()'),
    ('w2w_colors','w2w_color_id','integer',true,'serial'),
    ('w2w_colors','color_code','character varying(10)',true,NULL),
    ('w2w_colors','color_name','character varying(100)',true,NULL),
    ('w2w_colors','hex_code','character(7)',true,NULL),
    ('w2w_colors','active','boolean',true,'true'),
    ('w2w_colors','created_at','timestamp with time zone',true,'now()'),
    ('w2w_colors','updated_at','timestamp with time zone',true,'now()')
), expected AS (
    SELECT * FROM columns_expected WHERE tbl <> 'dpms_og' OR :'archive'::boolean
), relations AS (
    SELECT * FROM pg_class WHERE relnamespace='public'::regnamespace
), actual AS (
    SELECT c.relname::text tbl, a.attname::text col, format_type(a.atttypid,a.atttypmod) kind,
           a.attnotnull required, a.attcollation<>t.typcollation custom_collation,
           pg_get_expr(d.adbin,d.adrelid) def,
           pg_get_serial_sequence(format('public.%I',c.relname),a.attname) owned
    FROM relations c JOIN pg_attribute a ON a.attrelid=c.oid
    JOIN pg_type t ON a.atttypid=t.oid
    LEFT JOIN pg_attrdef d ON d.adrelid=c.oid AND d.adnum=a.attnum
    WHERE c.relkind='r' AND a.attnum>0 AND NOT a.attisdropped
), diff AS (
    SELECT tbl,col,
        e.tbl IS NOT NULL AND (a.tbl IS NULL OR
            split_part(a.kind,'(',1)<>split_part(e.kind,'(',1)) AS unusable,
        e.kind IS DISTINCT FROM a.kind OR e.required IS DISTINCT FROM a.required OR a.custom_collation
            OR (e.def IS DISTINCT FROM 'serial' AND e.def IS DISTINCT FROM a.def) AS changed,
        e.def='serial' AND (a.owned IS NULL OR
            a.def IS DISTINCT FROM format('nextval(%L::regclass)',a.owned)) AS serial_error
    FROM expected e FULL JOIN actual a USING(tbl,col)
), ids AS (
    SELECT tbl,col FROM expected WHERE def='serial' OR (tbl='user_roles' AND col='user_id')
), keys_expected AS (
    SELECT tbl,format('PRIMARY KEY (%s)',col) FROM ids
    UNION ALL VALUES
    ('user_roles','FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE'),
    ('user_roles','FOREIGN KEY (role_id) REFERENCES public.roles(role_id) ON DELETE CASCADE'),
    ('dpms','FOREIGN KEY (dpm_group_id) REFERENCES public.dpm_groups(dpm_group_id)'),
    ('dpms','FOREIGN KEY (w2w_color_id) REFERENCES public.w2w_colors(w2w_color_id)'),
    ('user_dpms','FOREIGN KEY (create_id) REFERENCES public.users(id)'),
    ('user_dpms','FOREIGN KEY (user_id) REFERENCES public.users(id)'),
    ('user_dpms','FOREIGN KEY (dpm_id) REFERENCES public.dpms(dpm_id)')
), keys_actual AS (
    SELECT c.relname::text tbl, pg_get_constraintdef(k.oid) definition
    FROM pg_constraint k JOIN relations c ON c.oid=k.conrelid
), missing AS (
    TABLE keys_expected EXCEPT ALL TABLE keys_actual
), extra AS (
    TABLE keys_actual EXCEPT ALL TABLE keys_expected
), indexes_expected AS (
    SELECT tbl,format('USING btree (%s)',col) FROM ids
    CROSS JOIN LATERAL generate_series(1, CASE WHEN tbl IN
        ('dpms','user_dpms','users','w2w_colors','dpms_og') THEN 2 ELSE 1 END)
), indexes_actual AS (
    SELECT c.relname::text, CASE WHEN i.indisunique AND i.indisvalid AND i.indisready
        THEN substring(pg_get_indexdef(i.indexrelid) FROM 'USING .*$') END
    FROM pg_index i JOIN relations c ON c.oid=i.indrelid
), index_diff AS (
    (TABLE indexes_expected EXCEPT ALL TABLE indexes_actual)
    UNION ALL (TABLE indexes_actual EXCEPT ALL TABLE indexes_expected)
), checks AS (
    SELECT NOT bool_or(unusable) AS shape_usable,
        :'archive'::boolean::integer AS archive_tables,
        (SELECT count(*) FROM relations WHERE relkind NOT IN ('S','i')
            AND relname NOT IN (SELECT tbl FROM ids)) AS extra_relations,
        count(*) FILTER (WHERE changed) AS column_drift,
        count(*) FILTER (WHERE serial_error) AS serial_drift,
        (SELECT count(*) FROM missing) AS missing_keys,
        EXISTS (SELECT FROM missing WHERE tbl='user_dpms' AND format LIKE 'FOREIGN KEY (dpm_id)%') AS missing_type_fk,
        (SELECT count(*) FROM extra) AS extra_keys,
        (SELECT count(*) FROM index_diff) AS index_drift,
        (SELECT count(*) FROM relations WHERE relkind='S') AS public_sequences,
        (SELECT count(*) FROM relations WHERE relrowsecurity OR relhassubclass OR relpersistence<>'p') AS special_relations,
        (SELECT count(*) FROM pg_trigger JOIN relations ON tgrelid=relations.oid
            WHERE NOT tgisinternal OR tgenabled<>'O') AS unexpected_triggers,
        (SELECT count(*) FROM pg_proc WHERE pronamespace='public'::regnamespace) AS public_routines
    FROM diff
)
SELECT row_to_json(checks) AS metadata, shape_usable FROM checks \gset
\echo :metadata
\if :shape_usable

-- No nextval, setval, dynamic execution or ID output. Sequence state is
-- non-MVCC. An uncalled serial with positive rows requires separate review.
WITH maxima(tbl,col,largest) AS (
    SELECT 'auto_submissions','auto_submission_id',max(auto_submission_id) FROM public.auto_submissions
    UNION ALL SELECT 'dpm_groups','dpm_group_id',max(dpm_group_id) FROM public.dpm_groups
    UNION ALL SELECT 'dpm_order','dpm_order_id',max(dpm_order_id) FROM public.dpm_order
    UNION ALL SELECT 'dpms','dpm_id',max(dpm_id) FROM public.dpms
    UNION ALL SELECT 'roles','role_id',max(role_id) FROM public.roles
    UNION ALL SELECT 'user_dpms','user_dpm_id',max(user_dpm_id) FROM public.user_dpms
    UNION ALL SELECT 'users','id',max(id) FROM public.users
    UNION ALL SELECT 'w2w_colors','w2w_color_id',max(w2w_color_id) FROM public.w2w_colors
\if :archive
    UNION ALL SELECT 'dpms_og','id',max(id) FROM public.dpms_og
\endif
), states AS (
    SELECT largest,s.*,has_sequence_privilege(c.oid,'SELECT,USAGE') AS readable
    FROM maxima m LEFT JOIN pg_class c
        ON c.oid=pg_get_serial_sequence('public.'||tbl,col)::regclass
    LEFT JOIN pg_sequences s ON s.schemaname='public' AND s.sequencename=c.relname
)
SELECT json_build_object(
    'serials',count(sequencename),
    'serial_options',count(*) FILTER (WHERE cycle OR increment_by<>1 OR cache_size<>1 OR min_value<>1
        OR max_value<>2147483647 OR start_value<>1 OR data_type<>'integer'::regtype),
    'serial_uncertain',count(*) FILTER (WHERE readable IS NOT TRUE OR (last_value IS NULL AND largest>=1)),
    'serial_lag',count(*) FILTER (WHERE last_value<largest),
    'serial_exhausted',count(*) FILTER (WHERE last_value>=least(max_value,2147483647))
) FROM states;

WITH days AS (
    SELECT (submitted AT TIME ZONE 'America/New_York')::date, count(*) n
    FROM public.auto_submissions WHERE isfinite(submitted) GROUP BY 1
)
SELECT json_build_object(
    'nonfinite_markers',(SELECT count(*) FROM public.auto_submissions WHERE isfinite(submitted) IS NOT TRUE),
    'finite_markers',coalesce(sum(n),0), 'eastern_days',count(*),
    'duplicate_days',count(*) FILTER (WHERE n>1), 'extra_markers',coalesce(sum(n-1),0)
) FROM days;

\if :archive
SELECT json_build_object(
    'archive_events',count(*),
    'archive_missing_creator',count(*) FILTER (WHERE creator.id IS NULL),
    'archive_missing_recipient',count(*) FILTER (WHERE recipient.id IS NULL),
    'archive_blank_label',count(*) FILTER (WHERE coalesce(dpmtype,'') ~ '^[[:space:]]*$')
) FROM public.dpms_og e LEFT JOIN public.users creator ON creator.id=e.createid
LEFT JOIN public.users recipient ON recipient.id=e.userid;
\endif

-- No role is a driver. Only changed accounts with a single matching
-- membership can review after the migration's enabled=true backfill.
WITH allowed(name) AS (VALUES ('ADMIN'),('MANAGER'),('SUPERVISOR'),('ANALYST')),
members AS (
    SELECT ur.user_id, count(*) n, min(r.name) AS role
    FROM public.user_roles ur LEFT JOIN public.roles r USING(role_id) GROUP BY ur.user_id
), accounts AS (
    SELECT u.id,u.managerid,m.n,
        CASE WHEN u.changed AND m.n=1 THEN m.role END AS reviewer
    FROM public.users u LEFT JOIN members m ON m.user_id=u.id
), assignments AS (
    SELECT a.*, b.id AS manager, b.reviewer IN ('ADMIN','MANAGER') AS eligible,
        b.reviewer='MANAGER' AS scoped
    FROM accounts a LEFT JOIN accounts b ON b.id=a.managerid
), reviewers AS (
    SELECT count(*) FILTER (WHERE reviewer='ADMIN') AS admins,
           count(*) FILTER (WHERE reviewer='MANAGER') AS managers FROM accounts
), events AS (
    SELECT e.approved IS NOT TRUE AND e.ignored IS NOT TRUE AS pending,
        e.approved,e.ignored,a.id AS recipient,a.eligible,a.scoped,c.id AS creator,
        d.dpm_id,g.dpm_group_id,
        trim(c.firstname||' '||c.lastname) AS author,d.name,g.group_name
    FROM public.user_dpms e LEFT JOIN assignments a ON a.id=e.user_id
    LEFT JOIN public.users c ON c.id=e.create_id
    LEFT JOIN public.dpms d ON d.dpm_id=e.dpm_id
    LEFT JOIN public.dpm_groups g ON g.dpm_group_id=d.dpm_group_id
)
SELECT json_build_object(
    'accounts',(SELECT count(*) FROM accounts),
    'no_role',(SELECT count(*) FROM accounts WHERE n IS NULL),
    'multi_role',(SELECT count(*) FROM members WHERE n>1),
    'missing_roles',(SELECT count(*) FROM allowed WHERE name NOT IN (SELECT name FROM public.roles WHERE name IS NOT NULL)),
    'invalid_roles',(SELECT count(*) FROM public.roles WHERE name IS NULL OR name NOT IN (TABLE allowed)),
    'duplicate_roles',(SELECT count(*) FROM (SELECT name FROM public.roles GROUP BY name HAVING count(*)>1) q),
    'orphan_member',(SELECT count(*) FROM public.user_roles ur LEFT JOIN public.users u ON u.id=ur.user_id WHERE u.id IS NULL),
    'orphan_role',(SELECT count(*) FROM public.user_roles LEFT JOIN public.roles r USING(role_id) WHERE r.role_id IS NULL),
    'duplicate_usernames',(SELECT count(*) FROM (SELECT lower(trim(username)) FROM public.users GROUP BY 1 HAVING count(*)>1) q),
    'blank_usernames',(SELECT count(*) FROM public.users WHERE coalesce(username,'') ~ '^[[:space:]]*$'),
    'eligible_admins',(SELECT admins FROM reviewers), 'eligible_managers',(SELECT managers FROM reviewers),
    'missing_manager',(SELECT count(*) FROM assignments WHERE manager IS NULL),
    'ineligible_manager',(SELECT count(*) FROM assignments WHERE manager IS NOT NULL AND eligible IS NOT TRUE),
    'events',count(*), 'pending',count(*) FILTER (WHERE pending),
    'approved_only',count(*) FILTER (WHERE approved AND NOT ignored),
    'ignored_only',count(*) FILTER (WHERE ignored AND NOT approved),
    'both_flags',count(*) FILTER (WHERE approved AND ignored),
    'pending_unassigned',count(*) FILTER (WHERE pending AND eligible IS NOT TRUE),
    'pending_reviewer_pairs',count(*) FILTER (WHERE pending AND recipient IS NOT NULL)*(SELECT admins FROM reviewers)
        +count(*) FILTER (WHERE pending AND scoped),
    'missing_creator',count(*) FILTER (WHERE creator IS NULL),
    'missing_recipient',count(*) FILTER (WHERE recipient IS NULL),
    'missing_type',count(*) FILTER (WHERE dpm_id IS NULL),
    'missing_group',count(*) FILTER (WHERE dpm_id IS NOT NULL AND dpm_group_id IS NULL),
    'pending_missing_creator',count(*) FILTER (WHERE pending AND creator IS NULL),
    'pending_missing_recipient',count(*) FILTER (WHERE pending AND recipient IS NULL),
    'pending_missing_type',count(*) FILTER (WHERE pending AND dpm_id IS NULL),
    'pending_missing_group',count(*) FILTER (WHERE pending AND dpm_id IS NOT NULL AND dpm_group_id IS NULL),
    'blank_labels',count(*) FILTER (WHERE name ~ '^[[:space:]]*$' OR group_name ~ '^[[:space:]]*$' OR author ~ '^[[:space:]]*$')
) FROM events;

-- Match CatalogService selection, then validate structure before expanding
-- arrays or casting untrusted values. Retired and unlisted IDs need review.
WITH latest AS (
    SELECT dpm_order FROM public.dpm_order ORDER BY updated_at DESC,dpm_order_id DESC LIMIT 1
), parsed AS MATERIALIZED (
    SELECT CASE WHEN dpm_order IS JSON ARRAY WITH UNIQUE KEYS AND pg_input_is_valid(dpm_order,'jsonb')
           THEN dpm_order::jsonb END AS doc FROM latest
), groups_saved AS MATERIALIZED (
    SELECT CASE WHEN jsonb_typeof(item->'group')='number' AND pg_input_is_valid(item->>'group','integer')
                THEN (item->>'group')::integer END AS gid,
           CASE WHEN jsonb_typeof(item->'dpms')='array' THEN item->'dpms' END AS types
    FROM parsed, jsonb_array_elements(doc) AS item
), types_saved AS MATERIALIZED (
    SELECT gid, CASE WHEN jsonb_typeof(item)='number' AND pg_input_is_valid(item::text,'integer')
                     THEN item::text::integer END AS tid
    FROM groups_saved, jsonb_array_elements(types) AS item
), active AS (
    SELECT d.* FROM public.dpms d JOIN public.dpm_groups g USING(dpm_group_id) WHERE d.active AND g.active
)
SELECT json_build_object(
    'order_rows',(SELECT count(*) FROM public.dpm_order),
    'malformed_order',(SELECT count(*) FROM parsed WHERE doc IS NULL),
    'invalid_groups',(SELECT count(*) FROM groups_saved WHERE gid IS NULL OR types IS NULL),
    'invalid_types',(SELECT count(*) FROM types_saved WHERE tid IS NULL),
    'duplicate_groups',(SELECT count(gid)-count(DISTINCT gid) FROM groups_saved),
    'duplicate_types',(SELECT count(tid)-count(DISTINCT tid) FROM types_saved),
    'unknown_groups',(SELECT count(*) FROM groups_saved s WHERE NOT EXISTS
        (SELECT FROM public.dpm_groups WHERE active AND dpm_group_id=s.gid)),
    'unknown_or_misplaced_types',(SELECT count(*) FROM types_saved s WHERE NOT EXISTS
        (SELECT FROM active WHERE dpm_id=s.tid AND dpm_group_id=s.gid)),
    'omitted_groups',(SELECT count(*) FROM public.dpm_groups g WHERE active AND NOT EXISTS
        (SELECT FROM groups_saved WHERE gid=g.dpm_group_id)),
    'omitted_types',(SELECT count(*) FROM active d WHERE NOT EXISTS
        (SELECT FROM types_saved WHERE tid=d.dpm_id AND gid=d.dpm_group_id)),
    'orphan_group',count(*) FILTER (WHERE g.dpm_group_id IS NULL),
    'orphan_color',count(*) FILTER (WHERE d.w2w_color_id IS NOT NULL AND c.w2w_color_id IS NULL),
    'blank_types',count(*) FILTER (WHERE coalesce(d.name,'') ~ '^[[:space:]]*$'),
    'blank_groups',(SELECT count(*) FROM public.dpm_groups WHERE coalesce(group_name,'') ~ '^[[:space:]]*$')
) FROM public.dpms d LEFT JOIN public.dpm_groups g USING(dpm_group_id)
LEFT JOIN public.w2w_colors c USING(w2w_color_id);
\endif
SELECT json_build_object('complete',:'shape_usable'::boolean);
ROLLBACK;

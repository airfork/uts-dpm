-- For a disposable paired.sh checkout only. Append after paired.sql before starting.
BEGIN;
DO $$
BEGIN
  IF current_database() <> 'paired' OR current_user <> 'paired'
     OR (SELECT version FROM paired_fixture) IS DISTINCT FROM 9
     OR (SELECT count(*) FROM users) <> 11 OR (SELECT count(*) FROM user_dpms) <> 15 THEN
    RAISE EXCEPTION 'Expected a fresh paired v9 test fixture';
  END IF;
END $$;

-- Mix of long and short names. The original two Alex Kims remain distinct.
INSERT INTO users (id, managerid, username, password, firstname, lastname, changed, points, added, fulltime)
SELECT n, (ARRAY[4,5,2,4,5,2,1])[1+n%7], 'staff' || n || '@example.invalid', a.password,
       (ARRAY['Amara','Miles','Jules','Iris','Diego','Priya','Jordan','Eden','Mina','Elijah','Theo',
              'Nora','Camila','Leo','Avery','Ali','Maya','Tess','James','François','Kai','Noah','Lena'])[1+n%23],
       (ARRAY['Anders','Brown','Chen','Díaz','Ellis','Foster','Grant','Harris','Ibrahim','Jones',
              'Kaur','Liu','Martínez-Santos','Nguyen','O’Neil','Park','Quinn','Rivera','Shah','Taylor',
              'Underwood','Vega','Williams','Xu','Young','Zhang','Walker','Sullivan','Reyes'])[1+(11*n)%29],
       true, (17*n)%21 + (11*n)%13 - 12, date '2023-06-01' + n, n%6=0
FROM generate_series(12,150) n CROSS JOIN users a WHERE a.id=1;
SELECT setval(pg_get_serial_sequence('users','id'),150);
INSERT INTO user_roles (user_id, role_id)
SELECT n, role_id FROM generate_series(145,148) n CROSS JOIN roles WHERE name='SUPERVISOR';
UPDATE users SET firstname='Jamie', lastname='Taylor' WHERE id=1;
UPDATE users SET added='2023-03-01' WHERE id<=11;

-- Historic approvals and a few hidden rows. Keep the last two accounts empty.
-- Each cycle visits 138 recipients once. Later entries are still awaiting review.
WITH series AS (
  SELECT n, n>3906 AS pending, ((n*59)%138) AS person,
    CASE WHEN n>3906 THEN (3985-n)/9 ELSE 11+(3906-n)*1090/3906 END AS days_ago,
    (ARRAY[1,1,2,6,1,4,7,2,1,3,11,1,13,2,9,1,10,1,2,29,1,1,8])[1+((n*7+n/23)%23)] AS kind,
    (ARRAY[6,7,10,12,14,17,19,22])[1+n%8] AS hour
  FROM generate_series(1,3985) n
), shifts AS (
  SELECT *, CASE WHEN person=0 THEN 8 WHEN person=1 THEN 10 ELSE person+10 END AS recipient,
    date '2026-12-24'-days_ago AS service_day, make_time(hour,(n%4)*15,0) AS start_at
  FROM series
)
INSERT INTO user_dpms(create_id,user_id,block,date,dpm_id,points,notes,created_at,approved,
                      location,start_time,end_time,ignored)
SELECT (ARRAY[7,145,146,147,148,6])[1+n%6], recipient,
       (ARRAY['EB','NL','GL','SL','BL','OL','IL'])[1+n%7] || (1+n%14), service_day,
       kind, d.points,
       CASE kind
         WHEN 1 THEN (ARRAY['Covered an open block after a call-out.', 'Extended through the afternoon rush.',
                             'Picked up the last loop at short notice.',NULL])[1+n%4]
         WHEN 2 THEN (ARRAY['Helped a new operator at the transfer point.', 'Returned a passenger’s lost bag to dispatch.',
                             'Kept passengers informed during a detour.','Stayed to assist with a wheelchair transfer.'])[1+n%4]
         WHEN 3 THEN 'Completed the voluntary road assessment.'
         WHEN 4 THEN 'Safe driving milestone verified by training staff.'
         WHEN 6 THEN 'Arrived ' || (1+n%5) || ' minutes after report time.'
         WHEN 7 THEN 'Late relief at the stop. Dispatch confirmed the handoff.'
         WHEN 8 THEN 'Missed the detour bulletin.'
         WHEN 9 THEN 'Interior lights left on after pull-in.'
         WHEN 10 THEN 'Missed the turn at the hospital stop and called dispatch for directions.'
         WHEN 11 THEN 'Relief arrived ' || (6+n%10) || ' minutes late. Previous operator finished the trip.'
         WHEN 13 THEN 'Reminded operator to use the assigned radio channel.'
         WHEN 29 THEN 'No operator at the relief point. Dispatch arranged a replacement.'
       END,
       (service_day + start_at + interval '4 hours' + n%45 * interval '1 minute') AT TIME ZONE 'America/New_York',
       NOT pending, (ARRAY['OFF','HOSP','GAR','HUB','LIB'])[1+n%5],
       start_at, start_at + interval '4 hours', NOT pending AND n%109=0
FROM shifts JOIN dpms d ON d.dpm_id=kind ORDER BY n;

DO $$
BEGIN
  IF (SELECT count(*) FROM users) <> 150 OR (SELECT count(*) FROM user_dpms) <> 4000
     OR (SELECT count(*) FROM user_dpms WHERE NOT approved AND NOT ignored) <> 80 THEN
    RAISE EXCEPTION 'Unexpected preview totals';
  END IF;
END $$;
COMMIT;

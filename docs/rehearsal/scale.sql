-- In addition to legacy/records.sql. Two distinct assignees with review access.
INSERT INTO users(managerid,username,password,firstname,lastname,changed,points)
SELECT 1 + n%2, 'synthetic-' || n || '@example.invalid', 'disabled', 'Synthetic',
       n::text, true, n%101 - 50
FROM generate_series(1,1000) n ORDER BY n;

INSERT INTO user_dpms(create_id,user_id,block,date,dpm_id,points,notes,created_at,
                      approved,ignored,location,start_time,end_time)
SELECT 1 + batch%2, u.id, 'TEST', date '2026-12-20' - batch*14,
       3 + batch%2*3, batch%11 - 5, repeat('synthetic ',8),
       timestamptz '2026-12-20 18:00:00+00' - batch*interval '14 days',
       batch%2=1, batch%4>=2, 'OFF', time '09:00', time '10:00'
FROM users u CROSS JOIN generate_series(0,19) batch
WHERE u.username LIKE 'synthetic-%' ORDER BY u.id,batch;

-- The repeated hour on the Eastern fall-back day is occupied twice.
INSERT INTO auto_submissions(submitted) VALUES
    ('2026-11-01 05:30:00+00'), ('2026-11-01 06:30:00+00');

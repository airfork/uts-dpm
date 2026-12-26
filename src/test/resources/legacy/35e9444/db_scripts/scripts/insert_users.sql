INSERT INTO users (managerid, username, password, firstname, lastname, fulltime, changed, points, added)
VALUES (1, 'admin@example.invalid', 'disabled', 'Test', 'Admin', false, true, 0, now()),
       (1, 'manager@example.invalid', 'disabled', 'Test', 'Manager', false, true, 0, now()),
       (1, 'analyst@example.invalid', 'disabled', 'Test', 'Analyst', true, true, 0, now());
INSERT INTO user_roles (user_id, role_id) VALUES (1, 1), (2, 2), (3, 3);

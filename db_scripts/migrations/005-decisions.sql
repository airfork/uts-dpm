-- Legacy receipts never recorded what the reviewer saw. Keep those fields
-- unknown and require fresh review before applying unresolved v1 approvals.
ALTER TABLE submission_receipts
    DROP CONSTRAINT submission_receipts_decision_check,
    ADD CHECK (decision IN ('APPROVE', 'DENY', 'REVERSE')),
    ADD COLUMN proposed_points smallint
        CHECK (proposed_points IS NULL OR (decision = 'APPROVE' AND proposed_points BETWEEN -50 AND 50)),
    ADD COLUMN aged_out boolean,
    ADD COLUMN outcome text CHECK (outcome IN ('APPROVED', 'DENIED', 'REVERSED', 'CLOSED')),
    ADD COLUMN final_points smallint,
    ADD COLUMN driver text,
    ADD COLUMN distinguishing_label text,
    ADD COLUMN type_name text,
    ADD COLUMN service_date date,
    ADD COLUMN block text,
    ADD COLUMN recorded_points smallint,
    ADD COLUMN original_suggestion smallint,
    ADD COLUMN balance_before smallint;

ALTER TABLE decision_effects
    DROP CONSTRAINT decision_effects_decision_check,
    ADD CHECK (decision IN ('APPROVE', 'DENY', 'REVERSE')),
    ADD CHECK (decision <> 'DENY' OR adjustment = 0);

UPDATE submission_receipts r
SET outcome = CASE e.decision WHEN 'APPROVE' THEN 'APPROVED' WHEN 'REVERSE' THEN 'REVERSED' END,
    final_points = e.recorded_points
FROM decision_effects e
WHERE r.status = 'APPLIED' AND r.owner_id = e.actor_id AND r.request_id = e.request_id;

-- A competing request can recover the winning receipt after a lost response.
-- Keep only a digest to reject changed retries. Private cleanup erases the link
-- and digest, leaving both request IDs reserved in submission_request_keys.
CREATE TABLE decision_redirects (
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    original_id uuid NOT NULL CHECK (original_id <> request_id),
    action_digest bytea NOT NULL CHECK (octet_length(action_digest) = 32),
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    FOREIGN KEY (owner_id, original_id) REFERENCES submission_receipts ON DELETE CASCADE
);
CREATE INDEX decision_redirect_target ON decision_redirects (owner_id, original_id);

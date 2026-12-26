-- Keep the exact review, including display labels, private to its submitting
-- admin. Acknowledgement only removes it from the recovery list. Ownership
-- follows submission_request_keys and disappears with the owner's account.
CREATE TABLE transfer_receipts (
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    input jsonb NOT NULL,
    labels jsonb NOT NULL,
    registered_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('REGISTERED', 'APPLIED', 'REJECTED')),
    acknowledged_at timestamptz,
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    CHECK (acknowledged_at IS NULL OR status <> 'REGISTERED')
);
CREATE INDEX recover_transfers ON transfer_receipts (owner_id, registered_at, request_id)
    WHERE acknowledged_at IS NULL;

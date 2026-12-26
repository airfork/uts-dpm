-- Owner-scoped request IDs outlive deletion of the private receipt. No
-- payload, event, recipient or result survives in this reservation.
CREATE TABLE submission_request_keys (
    owner_id integer NOT NULL REFERENCES users (id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    request_id uuid NOT NULL,
    PRIMARY KEY (owner_id, request_id)
);

-- Included in the upgrade transaction. Keep the typed, normalized request in the
-- owner's private record. A different revision or decision cannot bypass a
-- still-unresolved request for this same event.
CREATE TABLE submission_receipts (
    -- Defer reference checks until request and authorization locks are held.
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    event_id integer NOT NULL REFERENCES user_dpms (user_dpm_id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    recipient_id integer NOT NULL REFERENCES users (id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    event_revision bigint NOT NULL,
    account_revision bigint NOT NULL,
    decision text NOT NULL CHECK (decision IN ('APPROVE', 'REVERSE')),
    status text NOT NULL DEFAULT 'REGISTERED' CHECK (status IN ('REGISTERED', 'REJECTED', 'APPLIED')),
    registered_at timestamptz NOT NULL,
    resolved_at timestamptz,
    acknowledged_at timestamptz,
    reason text,
    balance_after smallint,
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    CHECK (acknowledged_at IS NULL OR resolved_at IS NOT NULL),
    CHECK ((status = 'REGISTERED') = (resolved_at IS NULL)),
    CHECK ((status = 'REJECTED') = (reason IS NOT NULL)),
    CHECK ((status = 'APPLIED') = (balance_after IS NOT NULL))
);
CREATE INDEX recover_receipts ON submission_receipts (owner_id, registered_at, request_id)
    WHERE acknowledged_at IS NULL;
CREATE UNIQUE INDEX outstanding_event ON submission_receipts (owner_id, event_id)
    WHERE status = 'REGISTERED';

-- Historical IDs survive deletion. No private payloads, live account links or
-- addresses in the audit trail or the dispatch queue.
CREATE TABLE decision_effects (
    actor_id integer NOT NULL,
    request_id uuid NOT NULL,
    recipient_id integer NOT NULL,
    event_id integer NOT NULL,
    decision text NOT NULL CHECK (decision IN ('APPROVE', 'REVERSE')),
    decided_at timestamptz NOT NULL,
    recorded_points smallint NOT NULL,
    balance_before smallint NOT NULL,
    adjustment integer NOT NULL,
    balance_after smallint NOT NULL,
    PRIMARY KEY (actor_id, request_id),
    UNIQUE (event_id, recipient_id, decision),
    CHECK (balance_before + adjustment = balance_after)
);

CREATE TABLE mail_outbox (
    reference uuid PRIMARY KEY,
    event_id integer NOT NULL,
    recipient_id integer NOT NULL,
    decision text NOT NULL,
    address_revision bigint NOT NULL,
    status text NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'UNCONFIRMED', 'SUPPRESSED', 'ACCEPTED')),
    attempted_at timestamptz,
    UNIQUE (event_id, recipient_id, decision),
    FOREIGN KEY (event_id, recipient_id, decision)
        REFERENCES decision_effects (event_id, recipient_id, decision),
    CHECK ((status = 'PENDING') = (attempted_at IS NULL))
);
CREATE INDEX pending_notice ON mail_outbox (reference) WHERE status = 'PENDING';

-- Only the live account link is removable. preserve_event_facts still
-- captures the original author on insert and prevents historical edits.
ALTER TABLE user_dpms
    ALTER COLUMN create_id DROP NOT NULL,
    ADD COLUMN reset_by integer,
    ADD COLUMN reset_at timestamptz,
    ADD CHECK ((reset_by IS NULL) = (reset_at IS NULL)),
    ADD CHECK (reset_by IS NULL OR
               (disposition IS NOT DISTINCT FROM 'HIDDEN' AND ignored AND approved));

CREATE TABLE admin_jobs (
    seq bigint GENERATED ALWAYS AS IDENTITY,
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    scope text NOT NULL,
    input jsonb NOT NULL,
    fingerprint text NOT NULL,
    status text NOT NULL CHECK (status IN ('REGISTERED','APPLIED','REJECTED')),
    created_at timestamptz NOT NULL,
    resolved_at timestamptz,
    acknowledged_at timestamptz,
    reason text CHECK (reason IN ('CANCELED','STALE','NO_CHANGE')),
    impact jsonb,
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    CHECK ((status = 'REGISTERED') = (resolved_at IS NULL)),
    CHECK ((status = 'REJECTED') = (reason IS NOT NULL)),
    CHECK (acknowledged_at IS NULL OR resolved_at IS NOT NULL)
);
CREATE UNIQUE INDEX outstanding_admin_scope ON admin_jobs (owner_id, scope)
    WHERE acknowledged_at IS NULL;
CREATE INDEX recent_admin_jobs ON admin_jobs (owner_id, seq DESC);

-- Retain the effect when the acting admin leaves. Remove it with the recipient.
CREATE TABLE reset_effects (
    effect_id bigint NOT NULL DEFAULT nextval('balance_effects_effect_id_seq'),
    actor_id integer NOT NULL,
    request_id uuid NOT NULL,
    recipient_id integer NOT NULL REFERENCES users ON DELETE CASCADE,
    occurred_at timestamptz NOT NULL,
    balance_before smallint NOT NULL,
    hidden integer NOT NULL CHECK (hidden >= 0),
    PRIMARY KEY (actor_id, request_id, recipient_id)
);
CREATE INDEX recipient_resets ON reset_effects (recipient_id, occurred_at DESC);

-- The address is resolved under lock at dispatch. Amounts are redacted on
-- account removal without treating uncertain delivery as a proven failure.
CREATE TABLE balance_messages (
    reference uuid PRIMARY KEY,
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    recipient_id integer NOT NULL,
    points smallint,
    address_revision bigint NOT NULL,
    captured_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'UNATTEMPTED'
        CHECK (status IN ('UNATTEMPTED','UNCONFIRMED','ACCEPTED','FAILED','HELD')),
    attempt integer NOT NULL DEFAULT 1 CHECK (attempt > 0),
    FOREIGN KEY (owner_id, request_id) REFERENCES admin_jobs ON DELETE CASCADE,
    UNIQUE (owner_id, request_id, recipient_id)
);
CREATE INDEX queued_balances ON balance_messages (captured_at, reference)
    WHERE status='UNATTEMPTED';
CREATE INDEX recipient_messages ON balance_messages (recipient_id);

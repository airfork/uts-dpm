-- Legacy hidden events have no known closure actor or time.
ALTER TABLE user_dpms
    ADD COLUMN closed_by integer,
    ADD COLUMN closed_at timestamptz,
    ADD CHECK ((closed_by IS NULL) = (closed_at IS NULL)),
    ADD CHECK (closed_by IS NULL OR
               (disposition IS NOT DISTINCT FROM 'CLOSED' AND ignored AND NOT approved));

-- A private review disappears with either account. Keep the request key
-- reserved after recipient deletion, as for decision receipts.
CREATE TABLE balance_receipts (
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    recipient_id integer NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    input jsonb NOT NULL,
    preview jsonb,
    pending_snapshot jsonb NOT NULL DEFAULT '[]',
    registered_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('REGISTERED', 'REJECTED', 'APPLIED')),
    resolved_at timestamptz,
    rejection text CHECK (rejection IN ('STALE_REVIEW', 'IMPACT_UNAVAILABLE', 'BALANCE_OUT_OF_RANGE', 'CANCELED')),
    acknowledged_at timestamptz,
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    CHECK (acknowledged_at IS NULL OR resolved_at IS NOT NULL),
    CHECK ((status = 'REGISTERED') = (resolved_at IS NULL)),
    CHECK ((status = 'REJECTED') = (rejection IS NOT NULL)),
    CHECK (status = 'REJECTED' OR preview IS NOT NULL)
);
CREATE UNIQUE INDEX recover_balance ON balance_receipts (owner_id, recipient_id)
    WHERE acknowledged_at IS NULL;
CREATE INDEX balance_recipient ON balance_receipts (recipient_id);

-- Historical IDs intentionally survive deletion, including a reversal's
-- link to the decision under the same actor and request.
CREATE TABLE balance_effects (
    effect_id bigint GENERATED ALWAYS AS IDENTITY,
    actor_id integer NOT NULL,
    request_id uuid NOT NULL,
    recipient_id integer NOT NULL,
    kind text NOT NULL CHECK (kind IN ('ADJUST', 'FULL_TIME', 'PART_TIME', 'REVERSE')),
    occurred_at timestamptz NOT NULL,
    balance_before smallint NOT NULL,
    adjustment integer NOT NULL,
    balance_after smallint NOT NULL,
    closed integer NOT NULL CHECK (closed >= 0),
    reason text,
    event_id integer,
    PRIMARY KEY (actor_id, request_id),
    CHECK (balance_before + adjustment = balance_after),
    CHECK ((kind = 'ADJUST') = (reason IS NOT NULL)),
    CHECK (kind <> 'ADJUST' OR (adjustment <> 0 AND length(reason) BETWEEN 1 AND 240)),
    CHECK ((kind = 'REVERSE') = (event_id IS NOT NULL)),
    CHECK (kind = 'FULL_TIME' OR closed = 0),
    CHECK (kind <> 'FULL_TIME' OR balance_after = 0),
    CHECK (kind <> 'PART_TIME' OR adjustment = 0)
);
CREATE INDEX balance_history ON balance_effects (recipient_id, occurred_at DESC, effect_id DESC);

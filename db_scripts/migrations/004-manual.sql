-- The immutable input includes reviewed IDs and revisions. A recipient already
-- absent at registration has no live reference and can only be rejected.
CREATE TABLE manual_receipts (
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    input jsonb NOT NULL,
    recipient_id integer REFERENCES users(id) ON DELETE CASCADE,
    driver text NOT NULL,
    distinguishing_label text,
    type_name text NOT NULL,
    group_name text NOT NULL,
    suggestion smallint,
    registered_at timestamptz NOT NULL,
    acknowledged_at timestamptz,
    status text NOT NULL CHECK (status IN ('REGISTERED', 'DUPLICATE', 'REJECTED', 'APPLIED')),
    reason text,
    event_id integer UNIQUE REFERENCES user_dpms(user_dpm_id) ON DELETE CASCADE,
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    CHECK (recipient_id = (input->>'recipientId')::integer),
    CHECK (status = 'REJECTED' OR (recipient_id IS NOT NULL AND suggestion IS NOT NULL)),
    CHECK ((status = 'REJECTED') = (reason IS NOT NULL)),
    CHECK ((status = 'APPLIED') = (event_id IS NOT NULL)),
    CHECK (acknowledged_at IS NULL OR status IN ('REJECTED', 'APPLIED'))
);

CREATE INDEX recover_manual ON manual_receipts (owner_id, registered_at, request_id)
    WHERE acknowledged_at IS NULL;
CREATE UNIQUE INDEX outstanding_manual_window ON manual_receipts (
    owner_id, recipient_id, (input->>'date'), (input->>'typeId'),
    upper(input->>'block'), (input->>'startTime'), (input->>'endTime')
) WHERE acknowledged_at IS NULL AND status <> 'REJECTED';

-- A losing registration can be retried after the original is acknowledged.
-- Bind it to that same response without giving it execution or cancel rights.
CREATE TABLE manual_redirects (
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    input jsonb NOT NULL,
    original_id uuid NOT NULL,
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    FOREIGN KEY (owner_id, original_id) REFERENCES manual_receipts ON DELETE CASCADE
);
CREATE INDEX manual_redirect_target ON manual_redirects (owner_id, original_id);
CREATE INDEX manual_duplicate_lookup ON user_dpms (user_id, date, dpm_id, upper(trim(block)))
    WHERE NOT ignored;

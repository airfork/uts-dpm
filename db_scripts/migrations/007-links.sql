-- Sliding one-hour window. Include unknown addresses without storing their text.
CREATE TABLE access_requests (
    admin boolean NOT NULL,
    address_digest bytea NOT NULL CHECK (octet_length(address_digest) = 32),
    requested_at timestamptz NOT NULL
);

-- One durable job per invitation. A claim records only the token digest.
-- A provider timeout can follow delivery, so UNCONFIRMED links are usable
-- until expiry but must never be claimed a second time.
CREATE TABLE access_links (
    id bigserial PRIMARY KEY,
    user_id integer NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    address_revision bigint NOT NULL,
    credential_revision bigint NOT NULL,
    kind text NOT NULL CHECK (kind IN ('SETUP','RESET')),
    status text NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING','UNCONFIRMED','ACCEPTED','SUPPRESSED')),
    token_digest bytea UNIQUE CHECK (octet_length(token_digest) = 32),
    expires_at timestamptz NOT NULL,
    CHECK (token_digest IS NULL OR status IN ('UNCONFIRMED','ACCEPTED'))
);
CREATE INDEX access_links_recipient ON access_links (user_id);
CREATE INDEX access_links_pending ON access_links (id) WHERE status='PENDING';
CREATE INDEX access_links_expiry ON access_links (expires_at);

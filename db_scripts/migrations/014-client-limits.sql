-- Limit public recovery by client as well as by address. Rows written before
-- this upgrade and admin resends have no client. Never store the address text.
ALTER TABLE access_requests ADD COLUMN client_digest bytea
    CHECK (octet_length(client_digest) = 32);

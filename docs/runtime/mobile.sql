-- WT-Bot mobile.sqlite v3. Rust creates the identity in the same transaction.
-- This database is separate from host.sqlite and is only opened for mobile access.
CREATE TABLE identity (
    id INTEGER PRIMARY KEY CHECK (id=1),
    cert BLOB NOT NULL CHECK (length(cert) BETWEEN 1 AND 16384),
    key BLOB NOT NULL CHECK (length(key) BETWEEN 1 AND 16384)
) STRICT;
CREATE TABLE devices (
    device_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    paired_at_ms INTEGER NOT NULL,
    token_hash BLOB NOT NULL UNIQUE CHECK (length(token_hash)=32),
    relay_hash BLOB CHECK (relay_hash IS NULL OR length(relay_hash)=32),
    can_manage INTEGER NOT NULL DEFAULT 0 CHECK (can_manage IN (0,1))
) STRICT;
PRAGMA user_version=3;

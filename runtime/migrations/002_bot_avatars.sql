
-- v2. A version remembers the thumbnail identity, never its bytes. Retain
-- only the current JPEG for each bot, independently of message history.
ALTER TABLE bot_versions ADD COLUMN avatar_id TEXT
    CHECK (avatar_id IS NULL OR (length(avatar_id) = 64 AND avatar_id NOT GLOB '*[^0-9a-f]*'));

CREATE TABLE bot_avatars (
    bot_id TEXT PRIMARY KEY REFERENCES bots ON DELETE CASCADE,
    jpeg BLOB NOT NULL CHECK (length(jpeg) BETWEEN 1 AND 65536)
) STRICT;

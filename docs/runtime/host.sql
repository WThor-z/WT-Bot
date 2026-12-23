-- WT-Bot host schema v1. Rust enables foreign keys on every connection and wraps migrations in a transaction.
-- Pi 存储独立管理。设备授权见 docs/runtime/mobile.sql，设备凭据、文件原件和模型密钥不写入下列表。

CREATE TABLE bots (
    bot_id TEXT PRIMARY KEY,
    enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
    created_at_ms INTEGER NOT NULL
) STRICT;

-- 最新版本用于新工作，旧版本供在途工作恢复。
CREATE TABLE bot_versions (
    bot_id TEXT NOT NULL REFERENCES bots,
    version INTEGER NOT NULL CHECK (version > 0),
    config_json TEXT NOT NULL CHECK (json_valid(config_json) AND json_type(config_json) = 'object'),
    PRIMARY KEY (bot_id, version)
) STRICT;

CREATE TABLE discussions (
    discussion_id TEXT PRIMARY KEY,
    bot_id TEXT NOT NULL UNIQUE REFERENCES bots,
    revision INTEGER NOT NULL DEFAULT 0 CHECK (revision >= 0),
    UNIQUE (discussion_id, bot_id)
) STRICT;

-- 每个 session_id 对应一个独立的 Pi 存储。epoch 在每次打开前递增。
CREATE TABLE sessions (
    session_id TEXT PRIMARY KEY,
    discussion_id TEXT NOT NULL REFERENCES discussions,
    role TEXT NOT NULL CHECK (role IN ('chat', 'job')),
    conversation_id INTEGER CHECK (conversation_id > 0),
    epoch INTEGER NOT NULL DEFAULT 0 CHECK (epoch >= 0),
    needs_check INTEGER NOT NULL DEFAULT 0 CHECK (needs_check IN (0, 1)),
    wake_at_ms INTEGER,
    retry_at_ms INTEGER,
    failures INTEGER NOT NULL DEFAULT 0 CHECK (failures >= 0),
    blocked_reason TEXT,
    UNIQUE (session_id, discussion_id, role)
) STRICT;

CREATE UNIQUE INDEX one_chat_per_discussion ON sessions(discussion_id) WHERE role = 'chat';
CREATE INDEX wake_due ON sessions(wake_at_ms) WHERE wake_at_ms IS NOT NULL;
CREATE INDEX retry_due ON sessions(retry_at_ms) WHERE retry_at_ms IS NOT NULL;
-- Keep the recovery walk proportional to unclosed or scheduled sessions.
CREATE INDEX recovery_scan ON sessions(session_id) WHERE role = 'chat' AND blocked_reason IS NULL
    AND (needs_check = 1 OR wake_at_ms IS NOT NULL OR retry_at_ms IS NOT NULL);

-- 一条私聊输入和它的回复共用一行。独立工作关联发起它的原工作。
CREATE TABLE works (
    work_id TEXT PRIMARY KEY,
    discussion_id TEXT NOT NULL,
    bot_id TEXT NOT NULL,
    config_version INTEGER NOT NULL,
    session_id TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('chat', 'job')),
    device_id TEXT,
    request_id TEXT,
    sender_seq INTEGER,
    parent_work_id TEXT,
    input_json TEXT NOT NULL CHECK (json_valid(input_json) AND json_type(input_json) = 'object'),
    position INTEGER NOT NULL CHECK (position > 0),
    revision INTEGER NOT NULL CHECK (revision >= position),
    state TEXT NOT NULL CHECK (state IN ('queued', 'dispatching', 'admitted', 'done', 'stopped', 'failed')),
    stop_requested INTEGER NOT NULL DEFAULT 0 CHECK (stop_requested IN (0, 1)),
    submission_id INTEGER CHECK (submission_id > 0),
    answer_id INTEGER CHECK (answer_id > 0),
    reply_json TEXT CHECK (reply_json IS NULL OR (json_valid(reply_json) AND json_type(reply_json) = 'object')),
    stop_reason TEXT,
    reason TEXT,
    received_at_ms INTEGER NOT NULL,
    finished_at_ms INTEGER,
    FOREIGN KEY (discussion_id, bot_id) REFERENCES discussions(discussion_id, bot_id),
    FOREIGN KEY (bot_id, config_version) REFERENCES bot_versions(bot_id, version),
    FOREIGN KEY (session_id, discussion_id, role) REFERENCES sessions(session_id, discussion_id, role),
    FOREIGN KEY (parent_work_id, discussion_id) REFERENCES works(work_id, discussion_id),
    UNIQUE (work_id, discussion_id),
    UNIQUE (work_id, session_id),
    UNIQUE (device_id, request_id),
    UNIQUE (discussion_id, device_id, sender_seq),
    UNIQUE (discussion_id, position),
    UNIQUE (discussion_id, revision),
    UNIQUE (session_id, submission_id),
    CHECK (
        (role = 'chat' AND device_id IS NOT NULL AND request_id IS NOT NULL
            AND sender_seq IS NOT NULL AND sender_seq > 0 AND parent_work_id IS NULL)
        OR (role = 'job' AND device_id IS NULL AND request_id IS NULL
            AND sender_seq IS NULL AND parent_work_id IS NOT NULL AND parent_work_id <> work_id)
    ),
    CHECK (state NOT IN ('queued', 'dispatching') OR submission_id IS NULL),
    CHECK (state NOT IN ('admitted', 'done') OR submission_id IS NOT NULL),
    CHECK ((state IN ('done', 'stopped', 'failed')) = (finished_at_ms IS NOT NULL)),
    CHECK ((state = 'done') = (answer_id IS NOT NULL)),
    CHECK ((state = 'done') = (stop_reason IS NOT NULL)),
    CHECK (state <> 'done' OR reply_json IS NOT NULL),
    CHECK (state IN ('done', 'stopped') OR reply_json IS NULL),
    CHECK ((state IN ('stopped', 'failed')) = (reason IS NOT NULL))
) STRICT;

CREATE UNIQUE INDEX one_in_flight ON works(session_id) WHERE state IN ('dispatching', 'admitted');
CREATE INDEX session_queue ON works(session_id, position) WHERE state = 'queued';
CREATE INDEX runnable_queue ON works(role, received_at_ms, work_id, session_id, state, position)
    WHERE state IN ('queued', 'dispatching', 'admitted');
CREATE INDEX history_page ON works(discussion_id, position) WHERE role = 'chat';

-- 写入时检查旧状态。没有确认过 Pi 结果的工作不得回到队尾。
CREATE TRIGGER guard_work_update BEFORE UPDATE ON works
WHEN OLD.state IN ('done', 'stopped', 'failed')
    OR NEW.revision <= OLD.revision
    OR NEW.stop_requested < OLD.stop_requested
    OR (OLD.submission_id IS NOT NULL AND NEW.submission_id IS NOT OLD.submission_id)
    OR (OLD.state = 'queued' AND NEW.state NOT IN ('queued', 'dispatching', 'stopped', 'failed'))
    OR (OLD.state = 'dispatching' AND NEW.state = 'queued')
    OR (OLD.state = 'admitted' AND NEW.state IN ('queued', 'dispatching'))
BEGIN
    SELECT RAISE(ABORT, 'invalid work transition');
END;

CREATE TRIGGER immutable_work_input BEFORE UPDATE OF
    work_id, discussion_id, bot_id, config_version, session_id, role, device_id,
    request_id, sender_seq, parent_work_id, input_json, position, received_at_ms ON works
BEGIN
    SELECT RAISE(ABORT, 'immutable work input');
END;

CREATE TABLE approvals (
    operation_id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    task_id INTEGER NOT NULL CHECK (task_id > 0),
    signal_key TEXT NOT NULL,
    action_json TEXT NOT NULL CHECK (json_valid(action_json) AND json_type(action_json) = 'object'),
    expires_at_ms INTEGER NOT NULL,
    decision TEXT NOT NULL DEFAULT 'pending'
        CHECK (decision IN ('pending', 'approved', 'denied', 'expired', 'superseded')),
    delivery TEXT NOT NULL DEFAULT 'none'
        CHECK (delivery IN ('none', 'pending', 'confirmed', 'closed')),
    FOREIGN KEY (work_id, session_id) REFERENCES works(work_id, session_id),
    UNIQUE (session_id, task_id, signal_key),
    CHECK ((decision = 'pending') = (delivery = 'none'))
) STRICT;

CREATE INDEX approval_expiry ON approvals(expires_at_ms) WHERE decision = 'pending';
CREATE INDEX signal_outbox ON approvals(session_id) WHERE delivery = 'pending';

-- v2. A version remembers the thumbnail identity, never its bytes. Retain
-- only the current JPEG for each bot, independently of message history.
ALTER TABLE bot_versions ADD COLUMN avatar_id TEXT
    CHECK (avatar_id IS NULL OR (length(avatar_id) = 64 AND avatar_id NOT GLOB '*[^0-9a-f]*'));

CREATE TABLE bot_avatars (
    bot_id TEXT PRIMARY KEY REFERENCES bots ON DELETE CASCADE,
    jpeg BLOB NOT NULL CHECK (length(jpeg) BETWEEN 1 AND 65536)
) STRICT;

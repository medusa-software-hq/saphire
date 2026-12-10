-- Conversations, what was said in them, the files their agent keeps, and the jobs that answer them.
-- Times are milliseconds since the epoch; IDs of conversations are UUIDs, as text.

CREATE TABLE conversations (
  id text PRIMARY KEY,
  title text NOT NULL,
  created_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)),
  updated_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER))
);

CREATE INDEX conversations_by_update ON conversations (updated_at DESC);

-- In the shape of OpenAI's chat completions API, in the order they were said
CREATE TABLE messages (
  id integer PRIMARY KEY AUTOINCREMENT,
  conversation_id text NOT NULL REFERENCES conversations ON DELETE CASCADE,
  role text NOT NULL CHECK (role IN ('user', 'assistant', 'tool')),
  content text,
  -- An assistant's calls of tools, as JSON, as the API gives them
  tool_calls text,
  -- Which call a tool's message answers
  tool_call_id text,
  created_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER))
);

CREATE INDEX messages_by_conversation ON messages (conversation_id, id);

-- The agent's own files, one set a conversation, which its tools read and write
CREATE TABLE files (
  conversation_id text NOT NULL REFERENCES conversations ON DELETE CASCADE,
  path text NOT NULL,
  content text NOT NULL,
  updated_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)),
  PRIMARY KEY (conversation_id, path)
);

-- Answering a conversation's latest message: the runner takes a queued job and saves what the
-- agent does as it goes, so a job cut short as Saphire stopped carries on from its last saved step
CREATE TABLE jobs (
  id integer PRIMARY KEY AUTOINCREMENT,
  conversation_id text NOT NULL REFERENCES conversations ON DELETE CASCADE,
  state text NOT NULL CHECK (state IN ('queued', 'running', 'done', 'failed', 'cancelled')),
  -- How many times it was started, counting starts cut short as Saphire stopped
  attempts integer NOT NULL DEFAULT 0,
  -- The answer being written, until it's saved as a message
  partial text,
  error text,
  created_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)),
  updated_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER))
);

-- A conversation is answered by one job at a time
CREATE UNIQUE INDEX jobs_active_by_conversation ON jobs (conversation_id)
  WHERE state IN ('queued', 'running');

CREATE INDEX jobs_by_state ON jobs (state, id);

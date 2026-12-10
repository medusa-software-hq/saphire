-- The remote servers the agent works on, over SSH. One of them may be the primary: where the work
-- is done first, and what GIT-SYNC copies from unless told otherwise.

CREATE TABLE servers (
  -- What the agent and the user call it, like `work-a`
  name text PRIMARY KEY,
  host text NOT NULL,
  port integer NOT NULL DEFAULT 22,
  user text NOT NULL,
  -- A private key file on this machine; none to sign in with the ssh-agent
  identity_file text,
  is_primary integer NOT NULL DEFAULT 0 CHECK (is_primary IN (0, 1)),
  -- The server's host key, in OpenSSH's form, kept the first time Saphire connects to it; a
  -- different key afterwards is refused
  host_key text,
  created_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER))
);

CREATE UNIQUE INDEX servers_one_primary ON servers (is_primary) WHERE is_primary = 1;

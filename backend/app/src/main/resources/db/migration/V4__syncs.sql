-- When each repository was last synced to a server from another, as GIT-SYNC did it. `git
-- receive-pack` leaves no mark of when it ran on the server, so this is Saphire's own record.

CREATE TABLE syncs (
  -- The server synced to
  server text NOT NULL REFERENCES servers ON DELETE CASCADE,
  -- The repository's directory name in `~/work/repos/`
  repo text NOT NULL,
  -- The server synced from
  source text NOT NULL REFERENCES servers ON DELETE CASCADE,
  synced_at integer NOT NULL DEFAULT (CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)),
  PRIMARY KEY (server, repo, source)
);

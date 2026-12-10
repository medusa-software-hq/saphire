import { useCallback, useEffect, useState } from 'react';
import { messageOf } from './http.ts';
import { type ServerRepos, type RepoView, listRepos } from './repos.ts';
import { type ServerView, connect } from './servers.ts';
import { ConnectionStatus } from './Servers.tsx';
import { useAct, useToasts } from './Toasts.tsx';

const units = ['bytes', 'KB', 'MB', 'GB', 'TB'] as const;

/** A size, in the largest unit that keeps it at 1 or more. */
function sizeOf(bytes: number) {
  let value = bytes;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return `${unit === 0 ? value : value.toFixed(value < 10 ? 1 : 0)} ${units[unit]}`;
}

const timeUnits = [
  ['year', 365 * 24 * 3600],
  ['month', 30 * 24 * 3600],
  ['week', 7 * 24 * 3600],
  ['day', 24 * 3600],
  ['hour', 3600],
  ['minute', 60],
] as const;

const relative = new Intl.RelativeTimeFormat(undefined, { numeric: 'auto' });

/** How long ago [time] was, in words, like "3 hours ago". */
function ago(time: number, now: number) {
  const seconds = (now - time) / 1000;
  for (const [unit, length] of timeUnits) {
    if (Math.abs(seconds) >= length) {
      return relative.format(-Math.round(seconds / length), unit);
    }
  }
  return 'just now';
}

/** A time, as how long ago it was, with the exact time on hover. */
function Ago({ time, now }: { readonly time: number; readonly now: number }) {
  return <time title={new Date(time).toLocaleString()}>{ago(time, now)}</time>;
}

function RepoRow({ view, now }: { readonly view: RepoView; readonly now: number }) {
  const { repo, syncs } = view;
  return (
    <tr>
      <td className="repo-name">
        {repo.name}
        {repo.bare && <span className="badge">bare</span>}
      </td>
      <td>
        {repo.branch ?? <span className="hint">detached</span>}
        {repo.commit === undefined ? (
          <div className="hint">
            {repo.branch === undefined ? 'No commits' : `No commits on ${repo.branch}`}
          </div>
        ) : (
          <div className="hint">
            <code>{repo.commit}</code>
            {repo.committedAt !== undefined && (
              <>
                {' · '}
                <Ago time={repo.committedAt} now={now} />
              </>
            )}
          </div>
        )}
      </td>
      <td className="number">{repo.branches}</td>
      <td className="number">{sizeOf(repo.sizeBytes)}</td>
      <td>
        {repo.fetchedAt === undefined && syncs.length === 0 && <span className="hint">—</span>}
        {repo.fetchedAt !== undefined && (
          <div title="When `git fetch` last wrote FETCH_HEAD">
            Last fetch <Ago time={repo.fetchedAt} now={now} />
          </div>
        )}
        {syncs.map((sync) => (
          <div key={sync.source} title="When Saphire last synced it here">
            Last sync from {sync.source} <Ago time={sync.syncedAt} now={now} />
          </div>
        ))}
      </td>
    </tr>
  );
}

function ServerSection({
  view,
  listed,
  now,
}: {
  readonly view: ServerView;
  readonly listed: ServerRepos | undefined;
  readonly now: number;
}) {
  const act = useAct();
  const { name, primary } = view.server;
  const connected = view.connection.status === 'CONNECTED';
  const repos = listed?.repos;
  const others = listed?.otherDirectories ?? [];

  const body = () => {
    if (!connected) {
      return (
        <p className="hint">
          Saphire lists repositories only on servers it's connected to.{' '}
          <button type="button" className="link" onClick={() => void act(() => connect(name))}>
            Connect
          </button>
        </p>
      );
    }
    if (listed?.error !== undefined) {
      return <p className="server-error">{listed.error}</p>;
    }
    if (repos === undefined) {
      return <p className="hint">Listing…</p>;
    }
    if (repos.length === 0) {
      return (
        <p className="hint">
          No repositories in <code>~/work/repos/</code>.
        </p>
      );
    }
    return (
      <table>
        <thead>
          <tr>
            <th>Repository</th>
            <th>HEAD</th>
            <th className="number">Branches</th>
            <th className="number">Size</th>
            <th>Updated</th>
          </tr>
        </thead>
        <tbody>
          {repos.map((repo) => (
            <RepoRow key={repo.repo.name} view={repo} now={now} />
          ))}
        </tbody>
      </table>
    );
  };

  return (
    <section className="repos-server">
      <h3>
        {name}
        {primary && <span className="badge">primary</span>}
        <ConnectionStatus view={view} />
      </h3>
      {body()}
      {connected && others.length > 0 && (
        <p className="hint">
          Also in <code>~/work/repos/</code>, but not Git repositories: {others.join(', ')}
        </p>
      )}
    </section>
  );
}

/**
 * The Git repositories in `~/work/repos/` on each server. Only servers Saphire is connected to are
 * listed, so looking never asks a key to sign; they're listed again as servers connect.
 */
export function ReposPage({ servers }: { readonly servers: readonly ServerView[] }) {
  const { notify } = useToasts();
  const [listed, setListed] = useState<ReadonlyMap<string, ServerRepos>>(new Map());
  const [loading, setLoading] = useState(false);
  const [now, setNow] = useState(Date.now);

  const refresh = useCallback(async () => {
    setLoading(true);
    try {
      const all = await listRepos();
      setListed(new Map(all.map((server) => [server.server, server])));
      setNow(Date.now());
    } catch (error) {
      notify({ kind: 'error', text: messageOf(error), key: 'repos' });
    } finally {
      setLoading(false);
    }
  }, [notify]);

  // Listed again whenever a server connects, or goes
  const connected = servers
    .filter((view) => view.connection.status === 'CONNECTED')
    .map((view) => view.server.name)
    .join(' ');
  useEffect(() => {
    void refresh();
  }, [connected, refresh]);

  return (
    <div className="repos-page">
      <div className="page-header">
        <h2>Repositories</h2>
        <button type="button" disabled={loading} onClick={() => void refresh()}>
          {loading ? 'Refreshing…' : 'Refresh'}
        </button>
      </div>
      <p className="hint">
        The Git repositories in <code>~/work/repos/</code> on each server Saphire is connected to.
      </p>
      {servers.length === 0 && <p className="hint">No servers yet.</p>}
      {servers.map((view) => (
        <ServerSection
          key={view.server.name}
          view={view}
          listed={listed.get(view.server.name)}
          now={now}
        />
      ))}
    </div>
  );
}

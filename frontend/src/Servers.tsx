import { useEffect, useRef, useState } from 'react';
import {
  type ConnectionState,
  type ServerSettings,
  type ServerView,
  addServer,
  connect,
  deleteServer,
  disconnect,
  followServers,
  forgetHostKey,
  isOpening,
  isProblem,
  makePrimary,
  updateServer,
} from './servers.ts';
import { useAct, useToasts } from './Toasts.tsx';

const problemTitles = {
  FAILED: "Couldn't connect",
  HOST_KEY_CHANGED: 'Host key changed',
  LOST: 'Connection lost',
} as const;

/**
 * The servers, as the backend tells of them as they change. Shows a toast when a connection fails
 * or is lost, and when the backend can't be reached.
 */
export function useServers(): readonly ServerView[] {
  const { notify, dismiss } = useToasts();
  const [servers, setServers] = useState<readonly ServerView[]>([]);
  /** How each connection was, as last told; null before the first time. */
  const previous = useRef<ReadonlyMap<string, ConnectionState> | null>(null);

  useEffect(
    () =>
      followServers(
        (next) => {
          const before = previous.current;
          for (const { server, connection } of next) {
            const was = before?.get(server.name);
            const key = `server:${server.name}`;
            const changed = was?.status !== connection.status || was.since !== connection.since;
            // Those that failed before the page opened aren't news
            if (before !== null && changed && isProblem(connection.status)) {
              notify({
                kind: connection.status === 'LOST' ? 'warning' : 'error',
                title: `${server.name}: ${problemTitles[connection.status as keyof typeof problemTitles]}`,
                text: connection.error ?? '',
                key,
              });
            } else if (
              changed &&
              (isOpening(connection.status) || connection.status === 'CONNECTED')
            ) {
              dismiss(key);
            }
          }
          previous.current = new Map(next.map((view) => [view.server.name, view.connection]));
          setServers(next);
        },
        (up) => {
          if (up) {
            dismiss('backend');
          } else {
            notify({
              kind: 'error',
              text: "Can't reach Saphire's backend. Trying again…",
              key: 'backend',
              sticky: true,
            });
          }
        },
      ),
    [notify, dismiss],
  );

  return servers;
}

/** The time now, in milliseconds since the epoch, ticking each second while [ticking]. */
function useNow(ticking: boolean) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (!ticking) {
      return;
    }
    setNow(Date.now());
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [ticking]);
  return now;
}

const minutesAndSeconds = (milliseconds: number) => {
  const seconds = Math.max(0, Math.ceil(milliseconds / 1000));
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
};

/** What the connection is doing, in a few words. */
function describe(view: ServerView, now: number): string {
  const { status, attempt, attempts, deadline } = view.connection;
  const retry = attempt !== undefined && attempt > 1 ? ` (try ${attempt} of ${attempts})` : '';
  switch (status) {
    case 'DISCONNECTED':
      return 'Not connected';
    case 'CONNECTING':
      return `Connecting…${retry}`;
    case 'EXCHANGING_KEYS':
      return `Checking the host key…${retry}`;
    case 'SIGNING_IN':
      return `Signing in…${retry}`;
    case 'AWAITING_SIGNATURE':
      return `Awaiting signature · ${minutesAndSeconds((deadline ?? now) - now)} left`;
    case 'CONNECTED':
      return 'Connected';
    case 'LOST':
      return 'Connection lost';
    case 'FAILED':
      return "Couldn't connect";
    case 'HOST_KEY_CHANGED':
      return 'Host key changed';
  }
}

/** A server's connection: a dot of its color, then what it's doing, in a few words. */
export function ConnectionStatus({ view }: { readonly view: ServerView }) {
  const { status, error } = view.connection;
  const now = useNow(status === 'AWAITING_SIGNATURE');
  const text = describe(view, now);
  return (
    <span className="connection" title={error ?? text}>
      <span className={`status-dot ${status.toLowerCase()}`} />
      <span className="connection-text">{text}</span>
    </span>
  );
}

/** Opens or closes the server's connection, or stops it being opened, as fits how it is. */
function ConnectButton({ view }: { readonly view: ServerView }) {
  const act = useAct();
  const { name } = view.server;
  const { status } = view.connection;
  const [label, action] =
    status === 'CONNECTED'
      ? ['Disconnect', disconnect]
      : isOpening(status)
        ? ['Cancel', disconnect]
        : [isProblem(status) ? 'Try again' : 'Connect', connect];
  return (
    <button type="button" className="link" onClick={() => void act(() => action(name))}>
      {label}
    </button>
  );
}

/**
 * The servers, in the sidebar: each one's connection, which a click opens or closes, with the way to
 * their repositories and to setting them up.
 */
export function ServerList({
  servers,
  onManage,
  onRepos,
}: {
  readonly servers: readonly ServerView[];
  readonly onManage: () => void;
  readonly onRepos: () => void;
}) {
  return (
    <section className="server-list">
      <h2>
        Servers
        <span className="heading-actions">
          <button type="button" className="link" onClick={onRepos}>
            Repos
          </button>
          <button type="button" className="link" onClick={onManage}>
            Manage
          </button>
        </span>
      </h2>
      {servers.length === 0 && <p className="hint">None yet.</p>}
      {servers.map((view) => {
        const { name, primary } = view.server;
        return (
          <div key={name} className="server-row">
            <div className="server-row-top">
              <span className="server-name">
                {name}
                {primary && <span className="badge">primary</span>}
              </span>
              {view.connection.status === 'HOST_KEY_CHANGED' ? (
                <button type="button" className="link" onClick={onManage}>
                  Review
                </button>
              ) : (
                <ConnectButton view={view} />
              )}
            </div>
            <ConnectionStatus view={view} />
          </div>
        );
      })}
    </section>
  );
}

const emptySettings: ServerSettings = {
  name: '',
  host: '',
  port: 22,
  user: '',
  identityFile: '',
  primary: false,
};

const settingsOf = (view: ServerView): ServerSettings => ({
  name: view.server.name,
  host: view.server.host,
  port: view.server.port,
  user: view.server.user,
  identityFile: view.server.identityFile ?? '',
  primary: view.server.primary,
});

/** Setting up the servers: adding, changing and removing them, and their host keys. */
export function ServersPage({ servers }: { readonly servers: readonly ServerView[] }) {
  const act = useAct();
  /** The server being changed, or null while one is added. */
  const [editing, setEditing] = useState<string | null>(null);
  const [settings, setSettings] = useState<ServerSettings>(emptySettings);

  const edit = (view: ServerView | null) => {
    setEditing(view?.server.name ?? null);
    setSettings(view === null ? emptySettings : settingsOf(view));
  };

  const save = async () => {
    const saved = await act(() =>
      editing === null ? addServer(settings) : updateServer(editing, settings),
    );
    if (saved) {
      edit(null);
    }
  };

  const field = (key: 'name' | 'host' | 'user' | 'identityFile', label: string, hint?: string) => (
    <label>
      {label}
      <input
        value={settings[key]}
        disabled={key === 'name' && editing !== null}
        placeholder={hint}
        onChange={(event) => setSettings({ ...settings, [key]: event.target.value })}
      />
    </label>
  );

  return (
    <div className="servers-page">
      <h2>Remote servers</h2>
      <p className="hint">
        The agent works on these over SSH, and on nothing else. Repositories are in{' '}
        <code>~/work/repos/</code> on each. Saphire keeps a server's host key the first time it
        connects and refuses any other afterwards.
      </p>
      <table>
        <thead>
          <tr>
            <th>Name</th>
            <th>Connection</th>
            <th>Address</th>
            <th>Host key</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {servers.map((view) => {
            const { server, connection } = view;
            const keyChanged = connection.status === 'HOST_KEY_CHANGED';
            return (
              <tr key={server.name}>
                <td>
                  {server.name}
                  {server.primary && <span className="badge">primary</span>}
                </td>
                <td>
                  <ConnectionStatus view={view} />
                  {isProblem(connection.status) && connection.error !== undefined && (
                    <div className="server-error">{connection.error}</div>
                  )}
                </td>
                <td>
                  {server.user}@{server.host}:{server.port}
                  <div className="hint">Signs in with {server.identityFile ?? 'the ssh-agent'}</div>
                </td>
                <td className="host-key" title={server.hostKey}>
                  {server.hostKey === undefined ? (
                    'Not seen yet'
                  ) : (
                    <>
                      Kept{' '}
                      <button
                        type="button"
                        className={keyChanged ? 'danger' : 'link'}
                        title="Trust the next host key the server shows, e.g. after a reinstall"
                        onClick={() => void act(() => forgetHostKey(server.name))}
                      >
                        Forget
                      </button>
                    </>
                  )}
                </td>
                <td>
                  <div className="actions">
                    {!keyChanged && <ConnectButton view={view} />}
                    {!server.primary && (
                      <button
                        type="button"
                        className="link"
                        onClick={() => void act(() => makePrimary(server.name))}
                      >
                        Make primary
                      </button>
                    )}
                    <button type="button" className="link" onClick={() => edit(view)}>
                      Edit
                    </button>
                    <button
                      type="button"
                      className="link"
                      onClick={() => void act(() => deleteServer(server.name))}
                    >
                      Remove
                    </button>
                  </div>
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>

      <form
        className="server-form"
        onSubmit={(event) => {
          event.preventDefault();
          void save();
        }}
      >
        <h3>{editing === null ? 'Add a server' : `Change ${editing}`}</h3>
        {field('name', 'Name', 'work-a')}
        {field('host', 'Host', 'work-a.example.com')}
        <label>
          Port
          <input
            type="number"
            min={1}
            max={65535}
            value={settings.port}
            onChange={(event) => setSettings({ ...settings, port: Number(event.target.value) })}
          />
        </label>
        {field('user', 'User')}
        {field('identityFile', 'Key file', 'Empty for the ssh-agent')}
        <label className="checkbox">
          <input
            type="checkbox"
            checked={settings.primary}
            onChange={(event) => setSettings({ ...settings, primary: event.target.checked })}
          />
          Primary
        </label>
        <div className="form-buttons">
          <button type="submit">{editing === null ? 'Add' : 'Save'}</button>
          {editing !== null && (
            <button type="button" onClick={() => edit(null)}>
              Cancel
            </button>
          )}
        </div>
      </form>
    </div>
  );
}

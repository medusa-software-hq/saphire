import { useState } from 'react';
import {
  type ServerSettings,
  type ServerView,
  addServer,
  connect,
  deleteServer,
  disconnect,
  forgetHostKey,
  makePrimary,
  updateServer,
} from './servers.ts';

const statusLabels = {
  DISCONNECTED: 'Not connected',
  CONNECTING: 'Connecting…',
  CONNECTED: 'Connected',
  FAILED: 'Failed',
} as const;

/** A server's connection, as a dot of its color. */
export function StatusDot({ view }: { readonly view: ServerView }) {
  const { status, error } = view.connection;
  return (
    <span
      className={`status-dot ${status.toLowerCase()}`}
      title={error === undefined ? statusLabels[status] : `${statusLabels[status]}: ${error}`}
      aria-label={statusLabels[status]}
    />
  );
}

/** The servers, in the sidebar: each one's connection, which a click opens or closes. */
export function ServerList({
  servers,
  onAct,
  onManage,
}: {
  readonly servers: readonly ServerView[];
  readonly onAct: (action: () => Promise<unknown>) => void;
  readonly onManage: () => void;
}) {
  return (
    <section className="server-list">
      <h2>
        Servers
        <button type="button" className="link" onClick={onManage}>
          Manage
        </button>
      </h2>
      {servers.length === 0 && <p className="hint">None yet.</p>}
      {servers.map((view) => {
        const { name, primary } = view.server;
        const connected = view.connection.status === 'CONNECTED';
        return (
          <div key={name} className="server-row">
            <StatusDot view={view} />
            <span className="server-name">
              {name}
              {primary && <span className="badge">primary</span>}
            </span>
            <button
              type="button"
              className="link"
              disabled={view.connection.status === 'CONNECTING'}
              onClick={() => onAct(() => (connected ? disconnect(name) : connect(name)))}
            >
              {connected ? 'Disconnect' : 'Connect'}
            </button>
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
export function ServersPage({
  servers,
  onAct,
}: {
  readonly servers: readonly ServerView[];
  readonly onAct: (action: () => Promise<unknown>) => Promise<boolean>;
}) {
  /** The server being changed, or null while one is added. */
  const [editing, setEditing] = useState<string | null>(null);
  const [settings, setSettings] = useState<ServerSettings>(emptySettings);

  const edit = (view: ServerView | null) => {
    setEditing(view?.server.name ?? null);
    setSettings(view === null ? emptySettings : settingsOf(view));
  };

  const save = async () => {
    const saved = await onAct(() =>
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
            <th />
            <th>Name</th>
            <th>Address</th>
            <th>Signs in with</th>
            <th>Host key</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {servers.map((view) => {
            const { server } = view;
            return (
              <tr key={server.name}>
                <td>
                  <StatusDot view={view} />
                </td>
                <td>
                  {server.name}
                  {server.primary && <span className="badge">primary</span>}
                  {view.connection.error !== undefined && (
                    <div className="server-error">{view.connection.error}</div>
                  )}
                </td>
                <td>
                  {server.user}@{server.host}:{server.port}
                </td>
                <td>{server.identityFile ?? 'ssh-agent'}</td>
                <td className="host-key" title={server.hostKey}>
                  {server.hostKey === undefined ? (
                    'Not seen yet'
                  ) : (
                    <>
                      {server.hostKey.split(' ')[0]}{' '}
                      <button
                        type="button"
                        className="link"
                        onClick={() => void onAct(() => forgetHostKey(server.name))}
                      >
                        Forget
                      </button>
                    </>
                  )}
                </td>
                <td>
                  <div className="actions">
                    {!server.primary && (
                      <button
                        type="button"
                        className="link"
                        onClick={() => void onAct(() => makePrimary(server.name))}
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
                      onClick={() => void onAct(() => deleteServer(server.name))}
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

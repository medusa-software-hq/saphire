/** A remote server the agent works on, over SSH. */
export type RemoteServer = {
  readonly name: string;
  readonly host: string;
  readonly port: number;
  readonly user: string;
  /** A private key file on the machine Saphire runs on; none to sign in with the ssh-agent. */
  readonly identityFile?: string;
  readonly primary: boolean;
  /** The host key Saphire kept the first time it connected, in OpenSSH's form. */
  readonly hostKey?: string;
};

export type ConnectionStatus = 'DISCONNECTED' | 'CONNECTING' | 'CONNECTED' | 'FAILED';

export type ServerView = {
  readonly server: RemoteServer;
  readonly connection: { readonly status: ConnectionStatus; readonly error?: string };
};

/** A server as the user sets it up. */
export type ServerSettings = {
  readonly name: string;
  readonly host: string;
  readonly port: number;
  readonly user: string;
  readonly identityFile: string;
  readonly primary: boolean;
};

async function errorOf(response: Response): Promise<string> {
  try {
    const body: unknown = await response.json();
    if (typeof body === 'object' && body !== null && 'error' in body) {
      return String(body.error);
    }
  } catch {
    // Not the backend's JSON
  }
  return `The backend answered ${response.status}.`;
}

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const response = await fetch(`/api/servers${path}`, {
    method,
    ...(body === undefined
      ? {}
      : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
  });
  if (!response.ok) {
    throw new Error(await errorOf(response));
  }
  return (response.status === 204 ? undefined : await response.json()) as T;
}

const named = (name: string) => `/${encodeURIComponent(name)}`;

export const listServers = () => call<ServerView[]>('GET', '');

export const addServer = (settings: ServerSettings) => call<ServerView>('POST', '', settings);

export const updateServer = (name: string, settings: ServerSettings) =>
  call<ServerView>('PUT', named(name), settings);

export const deleteServer = (name: string) => call<void>('DELETE', named(name));

export const makePrimary = (name: string) => call<ServerView>('POST', `${named(name)}/primary`);

/** Connects to the server; the ssh-agent may ask for a touch of a hardware key. */
export const connect = (name: string) => call<ServerView>('POST', `${named(name)}/connect`);

export const disconnect = (name: string) => call<ServerView>('POST', `${named(name)}/disconnect`);

export const forgetHostKey = (name: string) =>
  call<ServerView>('DELETE', `${named(name)}/host-key`);

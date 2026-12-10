import { request } from './http.ts';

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

/**
 * A connection goes through `CONNECTING`, `EXCHANGING_KEYS` and `SIGNING_IN` to `CONNECTED`, or
 * stops at one of them, in `FAILED` or `HOST_KEY_CHANGED`. One that dies once open is `LOST`; one
 * the user closes, or cancels, is `DISCONNECTED`.
 */
export type ConnectionStatus =
  | 'DISCONNECTED'
  | 'CONNECTING'
  | 'EXCHANGING_KEYS'
  | 'SIGNING_IN'
  | 'CONNECTED'
  | 'LOST'
  | 'FAILED'
  | 'HOST_KEY_CHANGED';

export type ConnectionState = {
  readonly status: ConnectionStatus;
  /** Why it failed, or was lost. */
  readonly error?: string;
  /** Which try this is, from 1, while connecting. */
  readonly attempt?: number;
  /** How many tries there are at most, while connecting. */
  readonly attempts?: number;
  /** When this step gives up, in milliseconds since the epoch, while connecting. */
  readonly deadline?: number;
  /**
   * Whether the ssh-agent, signing in, is signing with a security key (an `sk-…` key) that waits
   * for a touch; none until it signs.
   */
  readonly touchNeeded?: boolean;
  /** When the connection came to this state, in milliseconds since the epoch. */
  readonly since: number;
};

export type ServerView = {
  readonly server: RemoteServer;
  readonly connection: ConnectionState;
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

export const isOpening = (status: ConnectionStatus) =>
  status === 'CONNECTING' || status === 'EXCHANGING_KEYS' || status === 'SIGNING_IN';

export const isProblem = (status: ConnectionStatus) =>
  status === 'FAILED' || status === 'HOST_KEY_CHANGED' || status === 'LOST';

const call = <T>(method: string, path: string, body?: unknown) =>
  request<T>(method, `/servers${path}`, body);

const named = (name: string) => `/${encodeURIComponent(name)}`;

/** How long the backend may stay silent before it's taken as gone: it pings every 10 s. */
const silenceAllowed = 25_000;

/** How long to wait before following the servers again, once the backend is gone. */
const retryDelay = 2000;

/**
 * Follows the servers: [onServers] gets all of them at once, then again each time anything about
 * them changes. [onLink] tells when the backend can't be reached, and when it can again, as it's
 * tried again every few seconds. Gives the function that stops following them.
 */
export function followServers(
  onServers: (servers: readonly ServerView[]) => void,
  onLink: (up: boolean) => void,
): () => void {
  let source: EventSource | null = null;
  let watchdog: ReturnType<typeof setTimeout> | undefined;
  let stopped = false;

  /** Starts again from the beginning, a little later, as the backend is gone. */
  const lost = () => {
    source?.close();
    clearTimeout(watchdog);
    onLink(false);
    if (!stopped) {
      watchdog = setTimeout(open, retryDelay);
    }
  };

  /** Takes the backend as gone unless it says something soon. */
  const heard = () => {
    clearTimeout(watchdog);
    watchdog = setTimeout(lost, silenceAllowed);
  };

  function open() {
    source = new EventSource('/api/servers/events');
    source.addEventListener('open', () => {
      onLink(true);
      heard();
    });
    source.addEventListener('ping', heard);
    source.addEventListener('message', (event: MessageEvent<string>) => {
      heard();
      const snapshot = JSON.parse(event.data) as { readonly servers: readonly ServerView[] };
      onServers(snapshot.servers);
    });
    // The browser tries again by itself only after some failures, so it's always done here
    source.addEventListener('error', lost);
    heard();
  }

  open();
  return () => {
    stopped = true;
    clearTimeout(watchdog);
    source?.close();
  };
}

export const addServer = (settings: ServerSettings) => call<ServerView>('POST', '', settings);

export const updateServer = (name: string, settings: ServerSettings) =>
  call<ServerView>('PUT', named(name), settings);

export const deleteServer = (name: string) => call<void>('DELETE', named(name));

export const makePrimary = (name: string) => call<ServerView>('POST', `${named(name)}/primary`);

/** Starts connecting to the server; [followServers] tells how it goes. */
export const connect = (name: string) => call<ServerView>('POST', `${named(name)}/connect`);

/** Closes the connection to the server, or stops it being opened. */
export const disconnect = (name: string) => call<ServerView>('POST', `${named(name)}/disconnect`);

export const forgetHostKey = (name: string) =>
  call<ServerView>('DELETE', `${named(name)}/host-key`);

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
 * A connection goes through `CONNECTING`, `EXCHANGING_KEYS` and `SIGNING_IN` (with
 * `AWAITING_SIGNATURE` while the ssh-agent signs) to `CONNECTED`, or
 * stops at one of them, in `FAILED` or `HOST_KEY_CHANGED`. One that dies once open is `LOST`; one
 * the user closes, or cancels, is `DISCONNECTED`.
 */
export type ConnectionStatus =
  | 'DISCONNECTED'
  | 'CONNECTING'
  | 'EXCHANGING_KEYS'
  | 'SIGNING_IN'
  | 'AWAITING_SIGNATURE'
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
  status === 'CONNECTING' ||
  status === 'EXCHANGING_KEYS' ||
  status === 'SIGNING_IN' ||
  status === 'AWAITING_SIGNATURE';

export const isProblem = (status: ConnectionStatus) =>
  status === 'FAILED' || status === 'HOST_KEY_CHANGED' || status === 'LOST';

const call = <T>(method: string, path: string, body?: unknown) =>
  request<T>(method, `/servers${path}`, body);

const named = (name: string) => `/${encodeURIComponent(name)}`;

/** How long the backend may stay silent before it's taken as gone: it pings every 10 s. */
const silenceAllowed = 25_000;

/** How long to wait before following the servers again, once the stream broke. */
const retryDelay = 2000;

/** How long the backend may stay out of reach before it's said to be gone, as it may just restart. */
const outageGrace = 5000;

/**
 * Follows the servers: [onServers] gets all of them at once, then again each time anything about
 * them changes. [onLink] tells, once, when the backend has been out of reach for a few seconds, and
 * once when it's back: the stream is opened again every few seconds meanwhile. Gives the function
 * that stops following them.
 */
export function followServers(
  onServers: (servers: readonly ServerView[]) => void,
  onLink: (up: boolean) => void,
): () => void {
  let source: EventSource | null = null;
  let watchdog: ReturnType<typeof setTimeout> | undefined;
  let outage: ReturnType<typeof setTimeout> | undefined;
  /** Whether the page was told the backend is gone. */
  let down = false;
  let stopped = false;

  /** Opens the stream again a little later; says the backend is gone if it stays so. */
  const broke = () => {
    source?.close();
    clearTimeout(watchdog);
    if (stopped) {
      return;
    }
    if (!down && outage === undefined) {
      outage = setTimeout(() => {
        down = true;
        onLink(false);
      }, outageGrace);
    }
    watchdog = setTimeout(open, retryDelay);
  };

  /** Takes the stream as broken unless the backend says something soon. */
  const heard = () => {
    clearTimeout(watchdog);
    watchdog = setTimeout(broke, silenceAllowed);
  };

  const reached = () => {
    clearTimeout(outage);
    outage = undefined;
    if (down) {
      down = false;
      onLink(true);
    }
    heard();
  };

  function open() {
    source = new EventSource('/api/servers/events');
    source.addEventListener('open', reached);
    source.addEventListener('ping', heard);
    source.addEventListener('message', (event: MessageEvent<string>) => {
      heard();
      const snapshot = JSON.parse(event.data) as { readonly servers?: readonly ServerView[] };
      onServers(snapshot.servers ?? []);
    });
    // The browser tries again by itself only after some failures, so it's always done here
    source.addEventListener('error', broke);
    heard();
  }

  open();
  return () => {
    stopped = true;
    clearTimeout(watchdog);
    clearTimeout(outage);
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

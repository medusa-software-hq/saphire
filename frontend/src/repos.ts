import { request } from './http.ts';

/** A Git repository in `~/work/repos/` on a server, as it is there now. */
export type Repo = {
  /** Its directory's name. */
  readonly name: string;
  /** Whether it has no working tree. */
  readonly bare: boolean;
  /** The branch HEAD is on; none if it's detached. */
  readonly branch?: string;
  /** HEAD's commit, abbreviated; none before the first commit. */
  readonly commit?: string;
  /** When HEAD's commit was committed, in milliseconds since the epoch. */
  readonly committedAt?: number;
  /** How many local branches it has. */
  readonly branches: number;
  /** How much room its objects take. */
  readonly sizeBytes: number;
  /** When `git fetch` last wrote its `FETCH_HEAD`; none if nothing was ever fetched into it. */
  readonly fetchedAt?: number;
};

/** A repository's last sync from [source], as Saphire recorded it. */
export type Sync = {
  readonly source: string;
  readonly syncedAt: number;
};

export type RepoView = {
  readonly repo: Repo;
  /** Its last sync from each other server, the latest first. */
  readonly syncs: readonly Sync[];
};

/**
 * The repositories on one server: listed only if Saphire is connected to it, as listing them never
 * connects. [error] says why listing them failed, if it did.
 */
export type ServerRepos = {
  readonly server: string;
  readonly connected: boolean;
  readonly repos?: readonly RepoView[];
  /** Directories of `~/work/repos/` that aren't Git repositories of their own. */
  readonly otherDirectories?: readonly string[];
  readonly error?: string;
};

/** The repositories on every server Saphire is connected to; the others are said to be not. */
export const listRepos = () => request<ServerRepos[]>('GET', '/repos');

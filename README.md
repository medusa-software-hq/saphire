# Saphire

A local desktop AI harness. For now, it's a web app served on this machine.

## Running it

Give it an OpenRouter key, run the backend, then the frontend, and open the URL Vite prints:

```sh
export SAPHIRE_LLM_API_KEY=sk-or-...
task gradle:run
task frontend:dev
```

The backend listens on `localhost:8080` (`SAPHIRE_PORT`) and keeps its data in `~/.saphire/saphire.db` (`SAPHIRE_DATA_DIR`), so conversations outlive a restart. `SAPHIRE_LLM_BASE_URL` and `SAPHIRE_LLM_MODEL` point it at another OpenAI-compatible API or model. Without a key it still starts, and each answer fails saying the key is missing.

The frontend's dev server forwards `/api/*` to the backend. Nobody signs in: the backend listens on `127.0.0.1` only.

## How it works

The backend is one process, with one SQLite database:

- The **API** keeps the conversations. When a message comes, it saves it with a job to answer it, and wakes the runner.
- The **runner** runs the agent on the queued jobs, a few at a time, on virtual threads: it asks the model, runs the tools the model calls, and asks again until the model answers without calling any. It saves every step as it goes, and the answer being written every 300 ms, so the browser follows the answer by reading the conversation again. Stopping an answer stops the agent at once. Jobs cut short as Saphire stopped are carried on from their last saved step as it starts again.

The agent's tools are its own, besides those on the remote servers below: files kept for each conversation, which it can list, read, write and delete, and which the page shows beside the conversation; and a calculator.

The model is DeepSeek V4 Flash through OpenRouter by default.

## Remote servers

The agent works on remote servers, over SSH, and on nothing else: it has no tool that runs anything on this machine. Add them on the Servers page (the sidebar's **Manage**): a name, like `work-a`, the host, port and user, and either a private key file or nothing, to sign in with the ssh-agent at `SSH_AUTH_SOCK`. One of them is the primary. Saphire reads nothing of `~/.ssh`.

- **Connections.** Saphire holds one SSH session to each server, in its own process ([Apache MINA SSHD](https://mina.apache.org/sshd-project/)), opened at the first command or when you press **Connect**. With a hardware key in the agent, that's one touch per connection. Every command and every sync is a channel of that session; nothing is forwarded and no socket is opened on this machine. A quiet connection is checked every 15 seconds, and one that died shows in the sidebar and is opened again when it's next needed.
- **Connection states.** The sidebar shows each step of a connection as it happens: connecting, checking the host key, signing in (with a countdown when the ssh-agent signs with a security key, an `sk-…` key, which waits for a touch), connected, lost, failed, or host key changed. **Connect** only starts it: `GET /api/servers/events` pushes all the servers again, as server-sent events, each time anything about them changes, and **Cancel** stops a connection being opened. Failures show as notifications in the corner.
- **Host keys.** A server's host key is kept the first time Saphire connects to it, and any other key is refused afterwards, until you **Forget** it.
- **`exec(server, command)`** runs a command with the user's shell, in their home directory, with no input and no terminal, and gives the model its output (the first and last 16 KiB) and exit status. It stops after 10 minutes by default.
- **`git_sync(from, to, repo)`** copies `~/work/repos/<repo>` from one server to another, though they can't reach each other: Saphire runs `git upload-pack` on `from` and `git receive-pack` on `to`, and passes the pack from one to the other through its memory, writing nothing to this machine's disk. `from`'s branches become `refs/remotes/<from>/*` on `to`, as after a fetch, so nothing of `to`'s own (its branches, checkouts, working tree) is overwritten; branches `from` no longer has are pruned there. Tags `to` lacks are copied, and a tag it has, pointing elsewhere, is kept. A repository missing on `to` is made with `git init`. Only committed work moves.

Saphire runs with `-XX:+DisableAttachMechanism`, so no other process can load an agent into the JVM that holds the sessions.

The tests run two servers in containers (OpenSSH and Git on Ubuntu, with Testcontainers), so they need Docker, and `ssh-agent` for the agent's test.

## Modules

- `backend/app`: the whole backend, in the packages `api` (the HTTP controllers), `agent` (the agent, its tools, the model's client and the runner), `remote` (the SSH connections, and running commands and syncing Git over them) and `storage` (SQLite, its Flyway migrations and the stores over it). `SaphireStarter` wires and starts it; `Main.kt` reads its settings from the environment.
- `frontend`: the React page, built with Vite.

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

The agent's tools are its own: files kept for each conversation, which it can list, read, write and delete, and which the page shows beside the conversation; and a calculator.

The model is DeepSeek V4 Flash through OpenRouter by default.

## Modules

- `backend/app`: the whole backend, in the packages `api` (the HTTP controllers), `agent` (the agent, its tools, the model's client and the runner) and `storage` (SQLite, its Flyway migrations and the stores over it). `SaphireStarter` wires and starts it; `Main.kt` reads its settings from the environment.
- `frontend`: the React page, built with Vite.

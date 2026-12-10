/** A call of a tool the agent made, which a `tool` message with the same `id` answers. */
export type ToolCall = {
  readonly id: string;
  readonly function: { readonly name: string; readonly arguments: string };
};

/** A message of a conversation, in the shape of OpenAI's chat completions API. */
export type Message = {
  readonly role: 'user' | 'assistant' | 'tool';
  readonly content?: string;
  readonly tool_calls?: readonly ToolCall[];
  readonly tool_call_id?: string;
};

export type ConversationSummary = {
  readonly id: string;
  readonly title: string;
  /** When it last changed, in milliseconds since the epoch. */
  readonly updatedAt: number;
  /** Whether the agent is answering it. */
  readonly busy: boolean;
};

export type JobState = 'queued' | 'running' | 'done' | 'failed' | 'cancelled';

/** How the latest answer of a conversation is going. */
export type Job = {
  readonly state: JobState;
  /** The answer being written. */
  readonly partial?: string;
  readonly error?: string;
};

/** A file the agent keeps for a conversation. */
export type AgentFile = { readonly path: string; readonly content: string };

export type Conversation = {
  readonly id: string;
  readonly title: string;
  readonly messages: readonly Message[];
  readonly files: readonly AgentFile[];
  /** Its latest answer, if any was asked for. */
  readonly job: Job | null;
};

export const isBusy = (job: Job | null | undefined) =>
  job?.state === 'queued' || job?.state === 'running';

/** Reads the backend's error message, if its answer has one. */
async function errorOf(response: Response): Promise<string> {
  try {
    const body: unknown = await response.json();
    if (typeof body === 'object' && body !== null && 'error' in body) {
      return String(body.error);
    }
  } catch {
    // Not the backend's JSON, e.g. the dev server's page as the backend isn't running
  }
  return `The backend answered ${response.status}.`;
}

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const response = await fetch(`/api/conversations${path}`, {
    method,
    ...(body === undefined
      ? {}
      : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
  });

  if (!response.ok) {
    throw new Error(await errorOf(response));
  }

  return (
    response.status === 200 || response.status === 201 ? await response.json() : undefined
  ) as T;
}

export const listConversations = () => call<ConversationSummary[]>('GET', '');

export const getConversation = (id: string) => call<Conversation>('GET', `/${id}`);

/** Starts a conversation with its first message, which the agent then answers. */
export const startConversation = async (content: string) =>
  (await call<{ id: string }>('POST', '', { content })).id;

export const sendMessage = (id: string, content: string) =>
  call<void>('POST', `/${id}/messages`, { content });

export const retry = (id: string) => call<void>('POST', `/${id}/retry`);

export const cancel = (id: string) => call<void>('POST', `/${id}/cancel`);

export const deleteConversation = (id: string) => call<void>('DELETE', `/${id}`);

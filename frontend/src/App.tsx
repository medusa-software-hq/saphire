import './App.css';
import { useCallback, useEffect, useRef, useState } from 'react';
import {
  type AgentFile,
  type Conversation,
  type ConversationSummary,
  type Message,
  type ToolCall,
  cancel,
  deleteConversation,
  getConversation,
  isBusy,
  listConversations,
  retry,
  sendMessage,
  startConversation,
} from './api.ts';
import { MarkdownText } from './Markdown.tsx';
import { type ServerView, listServers } from './servers.ts';
import { ServerList, ServersPage } from './Servers.tsx';

/** How often a conversation being answered is read again, to follow the answer. */
const followInterval = 500;

/** How often the list is read again while any of its conversations is being answered. */
const listInterval = 3000;

/** How often the servers' connections are read again, to show one that was lost. */
const serversInterval = 3000;

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

/**
 * Chats with the agent, which Saphire's backend runs. The backend keeps the conversations, and the
 * files the agent writes for each; this page reads them again while an answer is written.
 */
export function App() {
  const [summaries, setSummaries] = useState<readonly ConversationSummary[]>([]);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [active, setActive] = useState<Conversation | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [servers, setServers] = useState<readonly ServerView[]>([]);
  const [showServers, setShowServers] = useState(false);

  const refreshServers = useCallback(async () => {
    try {
      setServers(await listServers());
    } catch (error) {
      setFailure(messageOf(error));
    }
  }, []);

  useEffect(() => {
    void refreshServers();
    const timer = setInterval(() => void refreshServers(), serversInterval);
    return () => clearInterval(timer);
  }, [refreshServers]);

  const refreshList = useCallback(async () => {
    try {
      setSummaries(await listConversations());
    } catch (error) {
      setFailure(messageOf(error));
    }
  }, []);

  const refreshActive = useCallback(async (id: string) => {
    try {
      const conversation = await getConversation(id);
      // Ignores an answer for a conversation that's no longer open
      setActive((current) => (current === null || current.id === id ? conversation : current));
      return conversation;
    } catch (error) {
      setFailure(messageOf(error));
      return null;
    }
  }, []);

  useEffect(() => {
    void refreshList();
  }, [refreshList]);

  // Opens the conversation chosen
  useEffect(() => {
    setActive(null);
    setFailure(null);
    if (activeId !== null) {
      void refreshActive(activeId);
    }
  }, [activeId, refreshActive]);

  // Follows the answer while it's written, then shows the list its new order
  const busy = active !== null && isBusy(active.job);
  useEffect(() => {
    if (!busy || activeId === null) {
      return;
    }
    const timer = setInterval(() => {
      void (async () => {
        const conversation = await refreshActive(activeId);
        if (conversation !== null && !isBusy(conversation.job)) {
          void refreshList();
        }
      })();
    }, followInterval);
    return () => clearInterval(timer);
  }, [busy, activeId, refreshActive, refreshList]);

  // Shows when other conversations are answered
  const anyBusy = summaries.some((summary) => summary.busy);
  useEffect(() => {
    if (!anyBusy) {
      return;
    }
    const timer = setInterval(() => void refreshList(), listInterval);
    return () => clearInterval(timer);
  }, [anyBusy, refreshList]);

  /** Runs [action], showing why it failed if it did; tells whether it went well. */
  const act = async (action: () => Promise<unknown>) => {
    setFailure(null);
    try {
      await action();
      return true;
    } catch (error) {
      setFailure(messageOf(error));
      return false;
    }
  };

  /** Runs [action] on the servers, then shows them as they are after it. */
  const actOnServers = async (action: () => Promise<unknown>) => {
    const done = await act(action);
    await refreshServers();
    return done;
  };

  const send = (text: string) =>
    act(async () => {
      if (active === null) {
        const id = await startConversation(text);
        setActiveId(id);
      } else {
        // Shows the message at once, before the backend has it
        setActive({
          ...active,
          messages: [...active.messages, { role: 'user', content: text }],
          job: { state: 'queued' },
        });
        await sendMessage(active.id, text);
        await refreshActive(active.id);
      }
      await refreshList();
    });

  const tryAgain = () =>
    act(async () => {
      if (active !== null) {
        await retry(active.id);
        await refreshActive(active.id);
        await refreshList();
      }
    });

  const stop = () =>
    act(async () => {
      if (active !== null) {
        await cancel(active.id);
        await refreshActive(active.id);
        await refreshList();
      }
    });

  const remove = (id: string) =>
    act(async () => {
      await deleteConversation(id);
      if (activeId === id) {
        setActiveId(null);
      }
      await refreshList();
    });

  const job = active?.job;
  const lastMessage = active?.messages.at(-1);
  const answered = lastMessage?.role === 'assistant' && lastMessage.tool_calls === undefined;

  return (
    <div
      className={`app${!showServers && active !== null && active.files.length > 0 ? ' with-files' : ''}`}
    >
      <aside className="sidebar">
        <h1 className="brand">Saphire</h1>
        <button
          type="button"
          className="new-chat"
          onClick={() => {
            setShowServers(false);
            setActiveId(null);
          }}
        >
          New chat
        </button>
        <nav>
          {summaries.map((summary) => (
            <div
              key={summary.id}
              className={`conversation-link${summary.id === activeId ? ' active' : ''}`}
            >
              <button
                type="button"
                onClick={() => {
                  setShowServers(false);
                  setActiveId(summary.id);
                }}
              >
                {summary.busy && <span className="busy-dot" aria-label="Being answered" />}
                {summary.title}
              </button>
              <button
                type="button"
                className="remove"
                aria-label={`Delete “${summary.title}”`}
                title="Delete"
                onClick={() => void remove(summary.id)}
              >
                ×
              </button>
            </div>
          ))}
        </nav>
        <ServerList
          servers={servers}
          onAct={(action) => void actOnServers(action)}
          onManage={() => setShowServers(true)}
        />
      </aside>
      {showServers ? (
        <main className="chat">
          <ServersPage servers={servers} onAct={actOnServers} />
          {failure !== null && <p className="failure">{failure}</p>}
        </main>
      ) : (
        <main className="chat">
          <Messages
            messages={active?.messages ?? []}
            partial={isBusy(job) ? (job?.partial ?? '') : null}
            loading={activeId !== null && active === null}
          />
          {active !== null && !isBusy(job) && !answered && (
            <p className="failure">
              {job?.state === 'failed'
                ? (job.error ?? 'The answer failed.')
                : job?.state === 'cancelled'
                  ? 'Stopped.'
                  : null}{' '}
              <button type="button" onClick={() => void tryAgain()}>
                Try again
              </button>
            </p>
          )}
          {failure !== null && <p className="failure">{failure}</p>}
          <Composer
            busy={isBusy(job)}
            onSend={(text) => void send(text)}
            onStop={() => void stop()}
            focusKey={activeId}
          />
        </main>
      )}
      {!showServers && active !== null && active.files.length > 0 && <Files files={active.files} />}
    </div>
  );
}

/** A tool call, named by its tool and its arguments, as briefly as they read. */
function describe(call: ToolCall): string {
  try {
    const args: unknown = JSON.parse(call.function.arguments);
    if (typeof args === 'object' && args !== null) {
      const values = Object.entries(args)
        .filter(([name]) => name !== 'content')
        .map(([, value]) => String(value));
      return `${call.function.name}(${values.join(', ')})`;
    }
  } catch {
    // Shown as the model wrote it
  }
  return `${call.function.name}(${call.function.arguments})`;
}

function Messages({
  messages,
  partial,
  loading,
}: {
  readonly messages: readonly Message[];
  /** The answer being written, or null if none is. */
  readonly partial: string | null;
  readonly loading: boolean;
}) {
  const end = useRef<HTMLDivElement>(null);

  // Follows the answer as it's written
  useEffect(() => {
    end.current?.scrollIntoView({ block: 'end' });
  }, [messages, partial]);

  if (loading) {
    return <div className="messages empty" />;
  }

  if (messages.length === 0) {
    return (
      <div className="messages empty">
        <p>Ask anything to start a conversation.</p>
      </div>
    );
  }

  const results = new Map(
    messages
      .filter((message) => message.role === 'tool')
      .map((message) => [message.tool_call_id, message.content ?? '']),
  );

  return (
    <div className="messages">
      {messages.map((message, index) =>
        message.role === 'tool' ? null : (
          <div key={index} className="turn">
            {message.content !== undefined && (
              <div className={`message ${message.role}`}>
                {message.role === 'assistant' ? (
                  <MarkdownText text={message.content} />
                ) : (
                  message.content
                )}
              </div>
            )}
            {message.tool_calls?.map((call) => (
              <details key={call.id} className="tool-call">
                <summary>
                  {describe(call)}
                  {!results.has(call.id) && ' …'}
                </summary>
                <pre>{results.get(call.id) ?? 'Running…'}</pre>
              </details>
            ))}
          </div>
        ),
      )}
      {partial !== null &&
        (partial === '' ? (
          <div className="message assistant thinking">Thinking…</div>
        ) : (
          <div className="message assistant">
            <MarkdownText text={partial} />
          </div>
        ))}
      <div ref={end} />
    </div>
  );
}

/** The files the agent keeps for the conversation. */
function Files({ files }: { readonly files: readonly AgentFile[] }) {
  return (
    <aside className="files">
      <h2>Files</h2>
      {files.map((file) => (
        <details key={file.path} className="file">
          <summary>{file.path}</summary>
          <pre>{file.content}</pre>
        </details>
      ))}
    </aside>
  );
}

function Composer({
  busy,
  onSend,
  onStop,
  focusKey,
}: {
  readonly busy: boolean;
  readonly onSend: (text: string) => void;
  readonly onStop: () => void;
  readonly focusKey: string | null;
}) {
  const [text, setText] = useState('');
  const input = useRef<HTMLTextAreaElement>(null);

  useEffect(() => {
    input.current?.focus();
  }, [focusKey]);

  const submit = () => {
    if (busy || text.trim() === '') {
      return;
    }
    onSend(text.trim());
    setText('');
  };

  return (
    <form
      className="composer"
      onSubmit={(event) => {
        event.preventDefault();
        submit();
      }}
    >
      <textarea
        ref={input}
        value={text}
        onChange={(event) => setText(event.target.value)}
        onKeyDown={(event) => {
          // Enter sends, Shift+Enter starts a new line
          if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
            event.preventDefault();
            submit();
          }
        }}
        placeholder="Message Saphire (Shift+Enter for a new line)"
        rows={3}
      />
      {busy ? (
        <button type="button" onClick={onStop}>
          Stop
        </button>
      ) : (
        <button type="submit" disabled={text.trim() === ''}>
          Send
        </button>
      )}
    </form>
  );
}

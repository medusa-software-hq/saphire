import './App.css';
import { useCallback, useEffect, useState } from 'react';
import {
  type Conversation,
  type ConversationSummary,
  cancel,
  deleteConversation,
  getConversation,
  isBusy,
  listConversations,
  retry,
  sendMessage,
  startConversation,
} from './api.ts';
import { Composer, Messages } from './Conversation.tsx';
import { messageOf } from './http.ts';
import { ReposPage } from './Repos.tsx';
import { ServerList, ServersPage, useServers } from './Servers.tsx';
import { useAct, useToasts } from './Toasts.tsx';

/** What the main pane shows: a conversation, or one of the pages. */
type Page = 'chat' | 'servers' | 'repos';

/** How often a conversation being answered is read again, to follow the answer. */
const followInterval = 500;

/** How often the list is read again while any of its conversations is being answered. */
const listInterval = 3000;

/**
 * Chats with the agent, which Saphire's backend runs. The backend keeps the conversations; this page
 * reads them again while an answer is written.
 */
export function App() {
  const [summaries, setSummaries] = useState<readonly ConversationSummary[]>([]);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [active, setActive] = useState<Conversation | null>(null);
  const [page, setPage] = useState<Page>('chat');
  const servers = useServers();
  const act = useAct();
  const { notify } = useToasts();

  /** Shows why reading the conversations failed, once however often it's tried. */
  const readFailed = useCallback(
    (error: unknown) => notify({ kind: 'error', text: messageOf(error), key: 'read' }),
    [notify],
  );

  const refreshList = useCallback(async () => {
    try {
      setSummaries(await listConversations());
    } catch (error) {
      readFailed(error);
    }
  }, [readFailed]);

  const refreshActive = useCallback(
    async (id: string) => {
      try {
        const conversation = await getConversation(id);
        // Ignores an answer for a conversation that's no longer open
        setActive((current) => (current === null || current.id === id ? conversation : current));
        return conversation;
      } catch (error) {
        readFailed(error);
        return null;
      }
    },
    [readFailed],
  );

  useEffect(() => {
    void refreshList();
  }, [refreshList]);

  // Opens the conversation chosen
  useEffect(() => {
    setActive(null);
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
    <div className="app">
      <aside className="sidebar">
        <h1 className="brand">Saphire</h1>
        <button
          type="button"
          className="new-chat"
          onClick={() => {
            setPage('chat');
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
                  setPage('chat');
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
          onManage={() => setPage('servers')}
          onRepos={() => setPage('repos')}
        />
      </aside>
      {page === 'servers' ? (
        <main className="chat">
          <ServersPage servers={servers} />
        </main>
      ) : page === 'repos' ? (
        <main className="chat">
          <ReposPage servers={servers} />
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
          <Composer
            busy={isBusy(job)}
            onSend={(text) => void send(text)}
            onStop={() => void stop()}
            focusKey={activeId}
          />
        </main>
      )}
    </div>
  );
}

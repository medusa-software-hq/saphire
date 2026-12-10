import { useEffect, useRef, useState } from 'react';
import { type AgentFile, type Message, type ToolCall } from './api.ts';
import { MarkdownText } from './Markdown.tsx';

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

export function Messages({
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
export function Files({ files }: { readonly files: readonly AgentFile[] }) {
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

export function Composer({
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

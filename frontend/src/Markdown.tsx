import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';

/**
 * An assistant's answer, which models write in Markdown, as it reads: with emphasis, lists, code
 * blocks, tables and links. HTML in it is shown as text, never run; links open in a new tab.
 */
export function MarkdownText({ text }: { readonly text: string }) {
  return (
    <Markdown
      remarkPlugins={[remarkGfm]}
      components={{
        a: ({ node: _node, ...props }) => <a {...props} target="_blank" rel="noreferrer" />,
      }}
    >
      {text}
    </Markdown>
  );
}

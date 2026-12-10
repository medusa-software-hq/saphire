import {
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
} from 'react';
import { messageOf } from './http.ts';

export type ToastKind = 'error' | 'warning' | 'info';

export type ToastContent = {
  readonly kind: ToastKind;
  /** What it's about, like a server's name. */
  readonly title?: string;
  readonly text: string;
  /** Names the toast, so a newer one of the same key replaces it, and [Toasts.dismiss] finds it. */
  readonly key?: string;
  /** Stays until it's dismissed, rather than for a few seconds. */
  readonly sticky?: boolean;
};

type Toast = ToastContent & { readonly id: number };

export type Toasts = {
  readonly notify: (toast: ToastContent) => void;
  readonly dismiss: (key: string) => void;
};

/** How long a toast stays, by its kind, in milliseconds: long enough to read an error. */
const durations = { error: 10_000, warning: 8000, info: 5000 } as const;

const ToastContext = createContext<Toasts>({ notify: () => {}, dismiss: () => {} });

/** Shows the toasts, as notifications in the corner, which last a few seconds each. */
export const useToasts = () => useContext(ToastContext);

let nextId = 0;

export function ToastProvider({ children }: { readonly children: ReactNode }) {
  const [toasts, setToasts] = useState<readonly Toast[]>([]);

  const remove = useCallback((id: number) => {
    setToasts((current) => current.filter((toast) => toast.id !== id));
  }, []);

  const value = useMemo<Toasts>(
    () => ({
      notify: (toast) => {
        const id = nextId++;
        setToasts((current) => [
          ...current.filter((other) => toast.key === undefined || other.key !== toast.key),
          { ...toast, id },
        ]);
      },
      dismiss: (key) => setToasts((current) => current.filter((toast) => toast.key !== key)),
    }),
    [],
  );

  return (
    <ToastContext value={value}>
      {children}
      <div className="toasts" role="status" aria-live="polite">
        {toasts.map((toast) => (
          <ToastView key={toast.id} toast={toast} onClose={remove} />
        ))}
      </div>
    </ToastContext>
  );
}

function ToastView({
  toast,
  onClose,
}: {
  readonly toast: Toast;
  readonly onClose: (id: number) => void;
}) {
  const [hovered, setHovered] = useState(false);

  // Waits while the pointer is on it, so a long message can be read to its end
  useEffect(() => {
    if (toast.sticky === true || hovered) {
      return;
    }
    const timer = setTimeout(() => onClose(toast.id), durations[toast.kind]);
    return () => clearTimeout(timer);
  }, [toast, hovered, onClose]);

  return (
    <div
      className={`toast ${toast.kind}`}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
    >
      <div className="toast-body">
        {toast.title !== undefined && <strong>{toast.title}</strong>}
        <p>{toast.text}</p>
      </div>
      <button
        type="button"
        className="toast-close"
        aria-label="Dismiss"
        onClick={() => onClose(toast.id)}
      >
        ×
      </button>
    </div>
  );
}

/**
 * Gives a function that runs an action, showing why it failed in a toast if it did, and telling
 * whether it went well.
 */
export function useAct() {
  const { notify } = useToasts();
  return useCallback(
    async (action: () => Promise<unknown>) => {
      try {
        await action();
        return true;
      } catch (error) {
        notify({ kind: 'error', text: messageOf(error) });
        return false;
      }
    },
    [notify],
  );
}

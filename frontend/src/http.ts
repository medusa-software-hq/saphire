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

/** Calls the backend's API at [path], with [body] as JSON, and reads its JSON answer, if any. */
export async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  let response: Response;
  try {
    response = await fetch(`/api${path}`, {
      method,
      ...(body === undefined
        ? {}
        : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
    });
  } catch {
    throw new Error("Can't reach Saphire's backend. Is it running?");
  }
  if (!response.ok) {
    throw new Error(await errorOf(response));
  }
  // Some answers, like 202 Accepted for a queued job, have no body
  const text = await response.text();
  return (text === '' ? undefined : JSON.parse(text)) as T;
}

/** The message of a failure, whatever was thrown. */
export const messageOf = (error: unknown) =>
  error instanceof Error ? error.message : String(error);

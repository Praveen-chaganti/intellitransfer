export type Session = { subject: string | null; loginUrl: string; csrfToken: string | null; roles: string[] };

export class ApiError extends Error {
  constructor(public status: number, message: string) { super(message); }
}

let csrfToken: string | null = null;

async function request<T>(path: string, options?: RequestInit): Promise<T> {
  const response = await fetch('/api/' + path, options);
  if (!response.ok) {
    const problem = await response.json().catch(() => null);
    throw new ApiError(response.status, problem?.detail ?? `Request failed (${response.status}).`);
  }
  return response.json();
}

export async function session() {
  const value = await request<Session>('session');
  csrfToken = value.csrfToken;
  return value;
}

export function api<T>(path: string, body?: unknown): Promise<T> {
  return request(path, body === undefined ? undefined : {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrfToken ?? '' },
    body: JSON.stringify(body),
  });
}

export function upload<T>(path: string, file: File, filename?: string): Promise<T> {
  return request(path, {
    method: 'POST',
    body: file,
    headers: {
      'Content-Type': 'application/octet-stream',
      'X-CSRF-TOKEN': csrfToken ?? '',
      ...(filename ? { 'X-Filename': filename } : {}),
    },
  });
}

export async function signOut() {
  await fetch('/logout', { method: 'POST', headers: { 'X-CSRF-TOKEN': csrfToken ?? '' } });
  window.location.reload();
}

export function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : 'Request failed. Try again.';
}

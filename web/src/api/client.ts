import type {
  Conversation,
  Message,
  Problem,
  SendResponse,
} from './types'

/**
 * A failure the UI can show.
 *
 * Carries the problem+json fields rather than a bare string so the UI can react
 * to `code` (e.g. `confirmation_required` needs a different affordance from a
 * plain error) without parsing prose.
 */
export class ApiError extends Error {
  readonly status: number
  readonly code: string | null
  readonly detail: string | null
  readonly retryAfterSeconds: number | null

  constructor(status: number, problem: Problem | null, retryAfterSeconds: number | null = null) {
    super(problem?.title ?? `request failed with ${status}`)
    this.name = 'ApiError'
    this.status = status
    this.code = problem?.code ?? null
    this.detail = problem?.detail ?? null
    this.retryAfterSeconds = retryAfterSeconds
  }

  /** True when the phone has forgotten this client and re-pairing is needed. */
  get needsRepair(): boolean {
    return this.status === 401
  }
}

export interface SendInput {
  recipients: string[]
  body: string | null
  subject?: string | null
  attachmentIds?: string[]
  idempotencyKey?: string
  confirm?: boolean
}

/**
 * The phone's API.
 *
 * Tokens live in memory only. Persisting a bearer token in localStorage would
 * make it readable by any script on the origin and survivable across sessions;
 * the design calls for a key-bound credential, which is a later step. In-memory
 * means a refresh requires re-pairing, which is honest rather than convenient.
 */
export class RoostClient {
  private token: string | null = null

  constructor(private readonly baseUrl = '') {}

  setToken(token: string | null) {
    this.token = token
  }

  get hasToken(): boolean {
    return this.token !== null
  }

  private async request<T>(
    path: string,
    init: RequestInit = {},
  ): Promise<T> {
    const headers = new Headers(init.headers)
    if (this.token) headers.set('Authorization', `Bearer ${this.token}`)
    if (init.body && !headers.has('Content-Type')) {
      headers.set('Content-Type', 'application/json')
    }

    const response = await fetch(`${this.baseUrl}${path}`, { ...init, headers })

    if (!response.ok) {
      let problem: Problem | null = null
      try {
        problem = (await response.json()) as Problem
      } catch {
        // A non-JSON error (proxy, crash) still needs to surface as a failure.
      }
      const retryAfter = response.headers.get('Retry-After')
      throw new ApiError(
        response.status,
        problem,
        retryAfter ? Number(retryAfter) : null,
      )
    }

    if (response.status === 204) return undefined as T
    return (await response.json()) as T
  }

  async pairClaim(code: string, deviceName: string, publicKey: string) {
    return this.request<{ status: string; deviceId: string; message: string }>(
      '/v1/pair/claim',
      { method: 'POST', body: JSON.stringify({ code, deviceName, publicKey }) },
    )
  }

  async fetchToken(deviceId: string, publicKey: string) {
    const result = await this.request<{ token: string; expiresAt: number }>(
      '/v1/auth/token',
      { method: 'POST', body: JSON.stringify({ deviceId, publicKey }) },
    )
    this.setToken(result.token)
    return result
  }

  conversations(limit = 50, cursor?: string): Promise<Conversation[]> {
    const params = new URLSearchParams({ limit: String(limit) })
    if (cursor) params.set('cursor', cursor)
    return this.request<Conversation[]>(`/v1/conversations?${params}`)
  }

  messages(conversationId: string, limit = 50, before?: number): Promise<Message[]> {
    const params = new URLSearchParams({ limit: String(limit) })
    if (before !== undefined) params.set('before', String(before))
    return this.request<Message[]>(
      `/v1/conversations/${encodeURIComponent(conversationId)}/messages?${params}`,
    )
  }

  send(conversationId: string, input: SendInput): Promise<SendResponse> {
    return this.request<SendResponse>(
      `/v1/conversations/${encodeURIComponent(conversationId)}/messages`,
      { method: 'POST', body: JSON.stringify(input) },
    )
  }

  retry(messageId: string): Promise<void> {
    return this.request<void>(
      `/v1/messages/${encodeURIComponent(messageId)}/retry`,
      { method: 'POST' },
    )
  }

  async markRead(conversationId: string): Promise<void> {
    await this.request<void>(
      `/v1/conversations/${encodeURIComponent(conversationId)}`,
      {
        method: 'PATCH',
        body: JSON.stringify({ read: true }),
      },
    )
  }

  /** Uploads an attachment and returns its id, for a later send. */
  async upload(file: File): Promise<{ id: string; contentType: string; size: number }> {
    const body = new FormData()
    body.append('file', file)
    // No Content-Type header: the browser must set the multipart boundary.
    return this.request('/v1/attachments', { method: 'POST', body })
  }
}

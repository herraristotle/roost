/**
 * The wire types, mirroring the server's DTOs.
 *
 * These are hand-written rather than generated because the surface is small and
 * a generated client would be a build-time dependency on a running server. The
 * server's DtoTest asserts the shape; if it changes, these change with it.
 */

export interface Conversation {
  id: string
  addresses: string[]
  title: string | null
  lastSeq: number
  lastMessageAt: number
  unreadCount: number
  archived: boolean
  isGroup: boolean
  preview: string | null
}

export interface Attachment {
  id: string
  contentType: string
  name: string | null
  size: number
  url: string
}

export type Direction = 'IN' | 'OUT'
export type MessageKind = 'SMS' | 'MMS'
export type MessageStatus =
  | 'QUEUED'
  | 'SENDING'
  | 'SENT'
  | 'DELIVERED'
  | 'RECEIVED'
  | 'FAILED'
  | 'EXPIRED'

export interface Message {
  id: string
  conversationId: string
  seq: number
  direction: Direction
  kind: MessageKind
  body: string | null
  subject: string | null
  status: MessageStatus
  errorCode: string | null
  createdAt: number
  attachments: Attachment[]
}

export interface SendResponse {
  messageId: string
  conversationId: string
  seq: number
  status: string
  duplicate: boolean
}

export interface Problem {
  type: string
  title: string
  status: number
  detail: string | null
  code: string | null
}

/** The event payload the server streams. */
export interface RoostEvent {
  id: number
  conversationId?: string
  messageId?: string
  at: number
}

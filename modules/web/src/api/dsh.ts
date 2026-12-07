import { legado_http_entry_point, legado_webSocket_entry_point } from './api'
import { clearSourceApiToken, requestSourceApiToken } from './sourceToken'
import { dshGatewayUrl } from '@/utils/dshWeb'

export type DshStatus = { phase: string; error?: string; version?: string; port: number }
export const dshControl = async <T>(action: 'status' | 'start' | 'connect', signal: AbortSignal): Promise<T> => {
  let token = await requestSourceApiToken()
  for (let attempt = 0; attempt < 2; attempt++) {
    if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
    const controller = new AbortController()
    const cancel = () => controller.abort()
    signal.addEventListener('abort', cancel, { once: true })
    const timer = window.setTimeout(cancel, 15000)
    try {
      const response = await fetch(new URL('dsh/' + action, legado_http_entry_point || location.origin), {
        method: action === 'status' ? 'GET' : 'POST',
        headers: token ? { 'X-Legado-Token': token } : {},
        cache: 'no-store', signal: controller.signal,
      })
      if ((response.status === 401 || response.status === 403) && attempt === 0) {
        clearSourceApiToken()
        token = await requestSourceApiToken({ force: true })
        continue
      }
      const result = await response.json()
      if (!response.ok || !result.isSuccess) throw new Error(result.errorMsg || 'DSH 连接失败')
      return result.data as T
    } finally {
      window.clearTimeout(timer)
      signal.removeEventListener('abort', cancel)
    }
  }
  throw new Error('访问令牌验证失败')
}
export const connectDsh = async (signal: AbortSignal) => {
  const { path, port } = await dshControl<{path: string; port: number}>('connect', signal)
  return dshGatewayUrl(legado_http_entry_point || location.origin, legado_webSocket_entry_point, path, port)
}

export type DshWebReaderContext = { bookUrl: string; name: string; author: string; origin?: string; catalogCount?: number; chapterIndex: number; chapterTitle: string; selection: string; position?: number; content?: string }
export type DshWebReaderCommand = { id: string; type: string; action?: string; index?: number; position?: number; minute?: number; rate?: number; maxWidth?: number; payload?: string }
export type DshWebCommandResult = { id: string; success: boolean; message: string; value?: string }
export type DshWebReaderSync = { commands: DshWebReaderCommand[]; needsContent: boolean }

/** Heartbeat the browser reader state into the app MCP server and receive native-tool commands. */
export const syncDshReadingContext = async (
  sessionId: string, context: DshWebReaderContext | null, results: DshWebCommandResult[], signal?: AbortSignal,
): Promise<DshWebReaderSync> => {
  const token = await requestSourceApiToken()
  const response = await fetch(new URL('dsh/reading-context', legado_http_entry_point || location.origin), {
    method: 'POST', cache: 'no-store', signal,
    headers: { 'Content-Type': 'application/json', ...(token ? { 'X-Legado-Token': token } : {}) },
    body: JSON.stringify({ sessionId, context, results }),
  })
  const result = await response.json()
  if (!response.ok || result.isSuccess !== true) throw new Error(result.errorMsg || '网页阅读状态同步失败')
  return {
    commands: Array.isArray(result.data?.commands) ? result.data.commands as DshWebReaderCommand[] : [],
    needsContent: result.data?.needsContent === true,
  }
}

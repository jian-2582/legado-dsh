export const NOTEBOOK_QUOTE_LIMIT = 20000
export const NOTEBOOK_CONTENT_LIMIT = 50000

export function notebookValidation(quote, content) {
  if (typeof quote !== 'string' || typeof content !== 'string') return '笔记格式无效'
  if (!quote.trim() && !content.trim()) return '摘录和笔记不能同时为空'
  if (quote.length > NOTEBOOK_QUOTE_LIMIT) return '摘录最多 20000 字'
  if (content.length > NOTEBOOK_CONTENT_LIMIT) return '笔记最多 50000 字'
  return ''
}

/** Keep drafts isolated by phone endpoint, book, and note; source URLs are opaque. */
export function notebookDraftKey(endpoint, bookUrl, time) {
  return JSON.stringify(['legado-notebook-draft-v1', endpoint, bookUrl, time ?? 'new'])
}

/** Repeated quotes must resolve near the saved location, not always to the first match. */
export function notebookQuotePosition(text, quote, position = 0) {
  if (!quote) return null
  let nearest = null
  let cursor = 0
  const preferred = Number.isFinite(position) ? Math.max(0, position) : 0
  while (cursor <= text.length - quote.length) {
    const next = text.indexOf(quote, cursor)
    if (next < 0) break
    if (nearest === null || Math.abs(next - preferred) < Math.abs(nearest - preferred)) nearest = next
    if (next >= preferred) break
    cursor = next + 1
  }
  return nearest
}

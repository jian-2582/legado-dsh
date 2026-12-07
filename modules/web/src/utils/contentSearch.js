export const SEARCH_RESULT_LIMIT = 2000

export function textFingerprint(text) {
  let hash = 2166136261
  for (let i = 0; i < text.length; i++) {
    hash = Math.imul(hash ^ text.charCodeAt(i), 16777619)
  }
  return `${text.length}:${hash >>> 0}`
}

export function makeSearchAnchor(text, position) {
  const pos = Math.max(0, Math.min(text.length, position))
  return {
    position: pos,
    fingerprint: textFingerprint(text),
    before: text.slice(Math.max(0, pos - 32), pos),
    after: text.slice(pos, pos + 64),
  }
}

// Refuse ambiguous relocation after purification or an external edit.
export function resolveSearchAnchor(text, anchor) {
  if (textFingerprint(text) === anchor.fingerprint) return anchor.position
  const context = anchor.before + anchor.after
  if (!context) return null
  const position = text.indexOf(context)
  if (position < 0 || text.indexOf(context, position + 1) >= 0) return null
  return position + anchor.before.length
}

export function orderedSearchChapters(chapters, scope, currentIndex) {
  const index = chapters.findIndex(chapter => chapter.index === currentIndex)
  if (scope !== 'all' && index < 0)
    throw new Error('当前位置已失效，请重新打开章节')
  if (scope === 'down') return chapters.slice(index)
  if (scope === 'up') return chapters.slice(0, index + 1).reverse()
  return chapters.slice()
}

export function searchChapterText({
  text,
  query,
  regex,
  scope = 'all',
  anchor,
  limit = SEARCH_RESULT_LIMIT,
}) {
  if (!query) return { matches: [], truncated: false }
  if (query.length > 512) throw new Error('关键词最多 512 个字符')
  const pattern = regex ? new RegExp(query, 'gu') : null
  let boundary = scope === 'up' ? text.length : 0
  if (anchor && scope !== 'all') {
    boundary = resolveSearchAnchor(text, anchor)
    if (boundary === null)
      throw new Error(
        '当前位置的正文已变化，请开启替换净化后重试，或选择全书搜索',
      )
  }
  const fingerprint = textFingerprint(text)
  let matches = []
  let ringStart = 0
  let truncated = false
  let cursor = 0
  while (cursor <= text.length) {
    let position, length
    if (pattern) {
      const match = pattern.exec(text)
      if (!match) break
      position = match.index
      length = match[0].length
      // RegExp.exec does not advance over zero-width matches.
      if (!length) {
        const point = text.codePointAt(position)
        pattern.lastIndex =
          position + (point !== undefined && point > 0xffff ? 2 : 1)
      }
      cursor = pattern.lastIndex
    } else {
      position = text.indexOf(query, cursor)
      if (position < 0) break
      length = query.length
      cursor = position + length
    }
    if (scope === 'down' && position < boundary) continue
    if (scope === 'up' && position > boundary) break
    // Keep the nearest matches when searching upwards, not the start of a chapter.
    const hit = {
      position,
      length,
      fingerprint,
      before: text.slice(Math.max(0, position - 32), position),
      after: text.slice(position, position + 64),
      tail: text.slice(
        Math.max(position, position + length - 32),
        position + length,
      ),
      excerptBefore: text.slice(Math.max(0, position - 26), position),
      excerptMatch: text.slice(position, position + Math.min(length, 90)),
      excerptAfter: text.slice(position + length, position + length + 38),
    }
    if (matches.length === limit) {
      truncated = true
      if (scope !== 'up') break
      matches[ringStart] = hit
      ringStart = (ringStart + 1) % limit
    } else matches.push(hit)
  }
  if (scope === 'up')
    matches = [
      ...matches.slice(ringStart),
      ...matches.slice(0, ringStart),
    ].reverse()
  return { matches, truncated }
}

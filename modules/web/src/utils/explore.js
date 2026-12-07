/** Flatten nested native categories without interpreting rule URLs or evaluating source code. */
export function flattenExploreKinds(kinds) {
  const categories = []
  let unsupported = 0
  let visited = 0
  const walk = (items, parents = [], indexes = []) => {
    if (!Array.isArray(items) || indexes.length > 12) return
    items.slice(0, 1000).forEach((kind, index) => {
      if (++visited > 1000 || !kind || typeof kind.title !== 'string') return
      if (kind.title.startsWith('ERROR:')) return
      const path = [...parents, kind.title]
      const id = [...indexes, index]
      const type = kind.type || 'url'
      if (type === 'url' && typeof kind.url === 'string' && kind.url.trim()) {
        categories.push({
          id: id.join('.'),
          title: kind.title,
          label: path.join(' / '),
          url: kind.url,
        })
      } else if (!['url', 'group'].includes(type)) {
        unsupported++
      }
      walk(kind.children, path, id)
    })
  }
  walk(kinds)
  return { categories, unsupported }
}

/** Preserve order and never mutate the old page; duplicate pages must not grow the DOM. */
export function mergeExploreBooks(current, incoming, limit = 2000) {
  const result = [...current]
  const seen = new Set(current.map(book => book.bookUrl))
  for (const book of incoming) {
    if (
      !book ||
      typeof book.bookUrl !== 'string' ||
      !book.bookUrl ||
      seen.has(book.bookUrl)
    )
      continue
    if (result.length >= limit) break
    seen.add(book.bookUrl)
    result.push(book)
  }
  return result
}

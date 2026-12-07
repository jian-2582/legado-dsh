/** Keep opaque rule/source URLs intact, including their own query strings and fragments. */
export function sourceSearchPath(sourceUrl, sourceName, from = '/bookSource') {
  const query = new URLSearchParams({
    sourceUrl,
    sourceName,
    from: from === '/explore' ? '/explore' : '/bookSource',
  })
  return `/sourceSearch?${query}`
}

/** Only known local library views may be restored from a reading history entry. */
export function readerReturnPath(value) {
  if (value === '/explore' || value === '/notebook') return value
  if (typeof value !== 'string' || !value.startsWith('/sourceSearch?') || value.length > 100000) return '/'
  const path = new URL(value, 'https://reader.invalid')
  return path.pathname === '/sourceSearch' && path.searchParams.get('sourceUrl')?.trim() ? value : '/'
}

/** Native manga uses page indexes; native audio/video use integer milliseconds. */
export function mangaPage(position, count) {
  const value = Number(position)
  return Math.max(0, Math.min(Math.max(0, count - 1), Number.isFinite(value) ? Math.floor(value) : 0))
}
export function videoMilliseconds(seconds) {
  return Number.isFinite(seconds) ? Math.min(2147483647, Math.max(0, Math.round(seconds * 1000))) : 0
}
export function videoStartSeconds(position) {
  const value = Number(position)
  return (Number.isFinite(value) ? Math.max(0, Math.min(2147483647, value)) : 0) / 1000
}
export function mediaRequestUrl(endpoint, token, source) {
  const base = new URL(endpoint)
  const url = new URL(source, base)
  if (url.origin === base.origin && url.pathname === new URL('readerMedia', base).pathname && url.searchParams.get('token') === token) return url.toString()
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) throw new Error('不支持此媒体地址')
  const proxy = new URL('readerMedia', base)
  proxy.searchParams.set('token', token)
  proxy.searchParams.set('src', url.toString())
  return proxy.toString()
}

export function sniffMediaMime(sample, header = '') {
  const known = header.split(';')[0].trim().toLowerCase()
  if (['application/x-mpegurl', 'application/vnd.apple.mpegurl', 'application/dash+xml', 'video/mp4', 'video/webm', 'audio/mpeg', 'audio/mp4', 'audio/aac', 'audio/ogg', 'audio/opus', 'audio/wav', 'audio/x-wav', 'audio/wave', 'audio/vnd.wave', 'audio/flac', 'audio/x-flac', 'audio/webm', 'audio/mpegurl', 'audio/x-mpegurl'].includes(known)) return known
  const prefix = new TextDecoder().decode(sample).trimStart()
  if (prefix.startsWith('#EXTM3U')) return 'application/x-mpegurl'
  if (/<(?:[A-Za-z]+:)?MPD(?:\s|>)/.test(prefix)) return 'application/dash+xml'
  const ascii = (start, end) => String.fromCharCode(...sample.slice(start, end))
  if (sample.length >= 12 && ascii(0, 4) === 'RIFF' && ascii(8, 12) === 'WAVE') return 'audio/wav'
  if (sample.length >= 4 && ascii(0, 4) === 'OggS') return 'audio/ogg'
  if (sample.length >= 4 && ascii(0, 4) === 'fLaC') return 'audio/flac'
  if (sample.length >= 3 && ascii(0, 3) === 'ID3') return 'audio/mpeg'
  if (sample.length >= 4 && sample[0] === 255 && (sample[1] & 246) === 240) return 'audio/aac'
  if (sample.length >= 4 && sample[0] === 255 && (sample[1] & 224) === 224 &&
      (sample[1] & 24) !== 8 && (sample[1] & 6) !== 0 && ![0, 240].includes(sample[2] & 240)) return 'audio/mpeg'
  if (sample.length >= 12 && ascii(4, 8) === 'ftyp' && ['M4A', 'M4B'].includes(ascii(8, 11))) return 'audio/mp4'
  if (sample.length >= 8 && ascii(4, 8) === 'ftyp') return 'video/mp4'
  if (sample.length >= 4 && [0x1a, 0x45, 0xdf, 0xa3].every((value, index) => sample[index] === value)) return 'video/webm'
  return ''
}

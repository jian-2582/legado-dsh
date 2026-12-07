import test from 'node:test'
import assert from 'node:assert/strict'
import { mangaPage, videoMilliseconds, videoStartSeconds, mediaRequestUrl, sniffMediaMime } from '../src/utils/mediaProgress.js'

test('manga restores a bounded page index, rather than text offsets', () => {
  assert.equal(mangaPage(7, 12), 7)
  assert.equal(mangaPage(99, 12), 11)
  assert.equal(mangaPage(-3, 12), 0)
  assert.equal(mangaPage(NaN, 12), 0)
  assert.equal(mangaPage(3, 0), 0)
})
test('video progress round-trips native milliseconds and bounds invalid times', () => {
  assert.equal(videoMilliseconds(123.456), 123456)
  assert.equal(videoStartSeconds(123456), 123.456)
  assert.equal(videoMilliseconds(Infinity), 0)
  assert.equal(videoMilliseconds(-1), 0)
  assert.equal(videoStartSeconds(-1), 0)
  assert.equal(videoMilliseconds(9e12), 2147483647)
})
test('media proxy preserves signed query strings without sending source credentials', () => {
  const uri = mediaRequestUrl('http://phone:1122/', 'session', 'https://cdn.test/v.mp4?sign=a+b&key=x%2Fy')
  const parsed = new URL(uri)
  assert.equal(parsed.origin, 'http://phone:1122')
  assert.equal(parsed.searchParams.get('token'), 'session')
  assert.equal(parsed.searchParams.get('src'), 'https://cdn.test/v.mp4?sign=a+b&key=x%2Fy')
  assert.equal(mediaRequestUrl('http://phone:1122/', 'session', uri), uri)
})
test('proxy wraps other-session resources and rejects unsupported URLs', () => {
  const foreign = mediaRequestUrl('http://phone:1122/', 'old', 'https://cdn.test/v.mp4')
  assert.notEqual(mediaRequestUrl('http://phone:1122/', 'new', foreign), foreign)
  for (const value of ['file:///etc/passwd', 'javascript:alert(1)', 'https://user:pass@cdn.test/a']) {
    assert.throws(() => mediaRequestUrl('http://phone:1122/', 'session', value))
  }
})

test('extensionless HLS DASH MP4 and WebM are detected from a bounded prefix', () => {
  const bytes = text => new TextEncoder().encode(text)
  assert.equal(sniffMediaMime(bytes('\uFEFF#EXTM3U\n#EXT-X-STREAM-INF:')), 'application/x-mpegurl')
  assert.equal(sniffMediaMime(bytes('<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011">')), 'application/dash+xml')
  assert.equal(sniffMediaMime(bytes('0000ftypisom')), 'video/mp4')
  assert.equal(sniffMediaMime(new Uint8Array([0x1a, 0x45, 0xdf, 0xa3])), 'video/webm')
  assert.equal(sniffMediaMime(bytes('not a video')), '')
  assert.equal(sniffMediaMime(new Uint8Array(), 'video/mp4; charset=binary'), 'video/mp4')
})

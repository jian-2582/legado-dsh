import test from 'node:test'
import assert from 'node:assert/strict'
import { audioRate, audioSeekSeconds } from '../src/utils/audioPlayback.js'
import { videoMilliseconds, videoStartSeconds, sniffMediaMime } from '../src/utils/mediaProgress.js'

test('audio speed accepts supported rates and safely defaults corrupt persisted values', () => {
  for (const value of [null, undefined, '', 'bad', 0, -1, Infinity, 99]) assert.equal(audioRate(value), 1)
  for (const rate of [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3]) assert.equal(audioRate(String(rate)), rate)
})
test('audio seeking bounds both ends and tolerates unknown durations', () => {
  assert.equal(audioSeekSeconds(5, -15, 80), 0)
  assert.equal(audioSeekSeconds(70, 30, 80), 80)
  assert.equal(audioSeekSeconds(70, 30, Infinity), 100)
  assert.equal(audioSeekSeconds(70, 30, NaN), 100)
  assert.equal(audioSeekSeconds(NaN, NaN, 80), 0)
  assert.equal(audioSeekSeconds(30, 10, -1), 0)
})
test('audio progress preserves native millisecond units for resume on phone', () => {
  assert.equal(videoMilliseconds(234.567), 234567)
  assert.equal(videoStartSeconds(234567), 234.567)
})
test('audio signatures and headers support extensionless sources without full downloads', () => {
  const bytes = text => new TextEncoder().encode(text)
  for (const [prefix, mime] of [['ID3tag', 'audio/mpeg'], ['RIFF0000WAVE', 'audio/wav'], ['OggS0000', 'audio/ogg'], ['fLaC0000', 'audio/flac'], ['0000ftypM4A ', 'audio/mp4'], ['0000ftypM4B ', 'audio/mp4']]) assert.equal(sniffMediaMime(bytes(prefix)), mime)
  assert.equal(sniffMediaMime(new Uint8Array([255, 241, 0x50, 0x40])), 'audio/aac')
  assert.equal(sniffMediaMime(new Uint8Array([255, 251, 144, 0])), 'audio/mpeg')
  assert.equal(sniffMediaMime(new Uint8Array([255, 255, 255, 255])), '')
  assert.equal(sniffMediaMime(new Uint8Array([255])), '')
  for (const mime of ['audio/mpeg', 'audio/mp4', 'audio/aac', 'audio/ogg', 'audio/opus', 'audio/wav', 'audio/x-wav', 'audio/flac', 'audio/webm', 'audio/x-mpegurl']) assert.equal(sniffMediaMime(new Uint8Array(), mime + '; charset=binary'), mime)
})

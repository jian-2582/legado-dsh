import assert from 'node:assert/strict'
import test from 'node:test'
import {
  makeSearchAnchor,
  orderedSearchChapters,
  resolveSearchAnchor,
  searchChapterText,
} from '../src/utils/contentSearch.js'

const search = (text, query, options = {}) =>
  searchChapterText({ text, query, regex: false, ...options })

test('literal search treats metacharacters literally and keeps native case sensitivity', () => {
  const result = search('甲a.b乙aXb a.b AB ab', 'a.b')
  assert.deepEqual(
    result.matches.map(hit => [hit.position, hit.length]),
    [
      [1, 3],
      [9, 3],
    ],
  )
  assert.equal(search('AB ab', 'ab').matches[0].position, 3)
})
test('regex returns actual variable match lengths and rejects invalid expressions', () => {
  assert.deepEqual(
    search('第1章 第123章', '第\\d+章', { regex: true }).matches.map(
      hit => hit.length,
    ),
    [3, 5],
  )
  assert.throws(() => search('正文', '[', { regex: true }), SyntaxError)
})
test('zero-width regex advances over surrogate pairs and terminates at text end', () => {
  assert.deepEqual(
    search('😀甲', '(?=)', { regex: true }).matches.map(hit => hit.position),
    [0, 2, 3],
  )
})
test('supports multiline matches and safe bounded context snippets', () => {
  const result = search('原文\n译文<script>内容', '原文\n译文').matches[0]
  assert.equal(result.length, 5)
  assert.equal(result.excerptAfter, '<script>内容')
  assert.equal(result.tail, '原文\n译文')
})
test('directional search includes the caret boundary and reverses upward hits', () => {
  const text = '甲 x 甲 x 甲'
  const anchor = makeSearchAnchor(text, 4)
  assert.deepEqual(
    search(text, '甲', { scope: 'down', anchor }).matches.map(
      hit => hit.position,
    ),
    [4, 8],
  )
  assert.deepEqual(
    search(text, '甲', { scope: 'up', anchor }).matches.map(
      hit => hit.position,
    ),
    [4, 0],
  )
})
test('chapter traversal uses catalog order and source indexes without assuming contiguous indexes', () => {
  const chapters = [{ index: 3 }, { index: 17 }, { index: 22 }]
  assert.deepEqual(
    orderedSearchChapters(chapters, 'up', 17).map(chapter => chapter.index),
    [17, 3],
  )
  assert.deepEqual(
    orderedSearchChapters(chapters, 'down', 17).map(chapter => chapter.index),
    [17, 22],
  )
  assert.equal(orderedSearchChapters(chapters, 'all', -1).length, 3)
  assert.throws(() => orderedSearchChapters(chapters, 'down', 1), /当前位置/)
  assert.deepEqual(
    chapters.map(chapter => chapter.index),
    [3, 17, 22],
  )
})
test('relocates an anchor only when context in changed text is unique', () => {
  const anchor = makeSearchAnchor('段落中的原文', 3)
  assert.equal(resolveSearchAnchor('前缀段落中的原文后缀', anchor), 5)
  assert.equal(resolveSearchAnchor('段落中的原文段落中的原文', anchor), null)
  assert.equal(resolveSearchAnchor('已删除', anchor), null)
})
test('directional search refuses stale or ambiguous anchors', () => {
  const anchor = makeSearchAnchor('原文', 1)
  assert.throws(
    () => search('译文', '文', { scope: 'down', anchor }),
    /正文已变化/,
  )
})
test('result limits retain nearest upward hits instead of the beginning of a long chapter', () => {
  const text = '甲'.repeat(10000)
  const result = search(text, '甲', { scope: 'up', limit: 3 })
  assert.equal(result.truncated, true)
  assert.deepEqual(
    result.matches.map(hit => hit.position),
    [9999, 9998, 9997],
  )
  assert.deepEqual(
    search('甲'.repeat(7), '甲', { scope: 'up', limit: 3 }).matches.map(
      hit => hit.position,
    ),
    [6, 5, 4],
  )
  assert.deepEqual(
    search(text, '甲', { limit: 2 }).matches.map(hit => hit.position),
    [0, 1],
  )
})
test('empty query has no results and long input is rejected before matching', () => {
  assert.deepEqual(search('正文', '').matches, [])
  assert.throws(() => search('正文', 'a'.repeat(513)), /512/)
})

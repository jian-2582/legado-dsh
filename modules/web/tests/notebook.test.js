import test from 'node:test'
import assert from 'node:assert/strict'
import { notebookValidation, notebookDraftKey, notebookQuotePosition, NOTEBOOK_QUOTE_LIMIT, NOTEBOOK_CONTENT_LIMIT } from '../src/utils/notebook.js'

test('notes accept quotes alone, thoughts alone, whitespace and exact capacity boundaries', () => {
  assert.equal(notebookValidation('摘录', ''), '')
  assert.equal(notebookValidation('', '思考'), '')
  assert.equal(notebookValidation('字'.repeat(NOTEBOOK_QUOTE_LIMIT), '字'.repeat(NOTEBOOK_CONTENT_LIMIT)), '')
  for (const [quote, content] of [['', ''], [' \n', '\t'], [null, 'text'], ['text', {}]]) assert.ok(notebookValidation(quote, content))
  assert.ok(notebookValidation('字'.repeat(NOTEBOOK_QUOTE_LIMIT + 1), ''))
  assert.ok(notebookValidation('', '字'.repeat(NOTEBOOK_CONTENT_LIMIT + 1)))
})
test('draft keys isolate phone endpoints, opaque book URLs, and existing versus new notes', () => {
  const keys = [['http://phone1/', 'https://book/?a=1&b=2', undefined], ['http://phone2/', 'https://book/?a=1&b=2', undefined], ['http://phone1/', 'https://book/?a=1&b=3', undefined], ['http://phone1/', 'https://book/?a=1&b=2', 1730000000000]].map(args => notebookDraftKey(...args))
  assert.equal(new Set(keys).size, keys.length)
  assert.equal(JSON.parse(keys[0])[2], 'https://book/?a=1&b=2')
})
test('quote location chooses the closest occurrence including overlaps and UTF16 emoji positions', () => {
  assert.equal(notebookQuotePosition('原文\n重复文字，重复文字，重复文字', '重复文字', 13), 13)
  assert.equal(notebookQuotePosition('aaaaa', 'aaa', 2), 2)
  assert.equal(notebookQuotePosition('标题\n😀你好，😀你好', '😀你好', 9), 8)
  assert.equal(notebookQuotePosition('内容', ''), null)
  assert.equal(notebookQuotePosition('内容', '已删除的文字'), null)
  for (const pos of [-10, NaN, Infinity]) assert.equal(notebookQuotePosition('字与字', '字', pos), 0)
  assert.equal(notebookQuotePosition('字与字', '字', 999), 2)
})

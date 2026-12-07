import test from 'node:test'
import assert from 'node:assert/strict'
import { sourceSearchPath, readerReturnPath } from '../src/utils/sourceSearch.js'

test('single-source routes preserve opaque source identifiers and source names', () => {
  for (const source of ['https://site.example/?q=a&x=b#more', 'js-source:测试/+/=', 'https://例子.example/书源']) {
    const path = sourceSearchPath(source, '漫画 & 小说 #1', '/explore')
    const parsed = new URL(path, 'https://reader.invalid')
    assert.equal(parsed.pathname, '/sourceSearch')
    assert.equal(parsed.searchParams.get('sourceUrl'), source)
    assert.equal(parsed.searchParams.get('sourceName'), '漫画 & 小说 #1')
    assert.equal(parsed.searchParams.get('from'), '/explore')
    assert.equal(readerReturnPath(path), path)
  }
})
test('search returns to a local source page and reading rejects unknown destinations', () => {
  assert.equal(new URL(sourceSearchPath('source', 'name'), 'https://reader.invalid').searchParams.get('from'), '/bookSource')
  assert.equal(new URL(sourceSearchPath('source', 'name', 'https://other.example'), 'https://reader.invalid').searchParams.get('from'), '/bookSource')
  assert.equal(readerReturnPath('/explore'), '/explore')
  for (const value of [undefined, null, {}, '//other.example', '/sourceSearch', '/sourceSearch?sourceUrl=', '/sourceSearch?sourceUrl=%20', '/sourceSearch?sourceUrl=x' + 'a'.repeat(100000), 'https://other.example/sourceSearch?sourceUrl=x', '/other?sourceUrl=x']) assert.equal(readerReturnPath(value), '/')
})

test('reading returns to the notebook through a local exact route only', () => {
  assert.equal(readerReturnPath('/notebook'), '/notebook')
  for (const path of ['/notebook/evil', '//notebook', '/notebook?redirect=https://elsewhere.example', 'https://elsewhere.example/notebook']) assert.equal(readerReturnPath(path), '/')
})

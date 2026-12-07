import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
import { test } from 'node:test'
import ts from 'typescript'

function evaluate(code, values = {}) {
  const { outputText } = ts.transpileModule(code, {
    compilerOptions: { target: ts.ScriptTarget.ES2022 },
  })
  vm.runInNewContext(outputText, values)
  return values
}

const component = fs.readFileSync(
  new URL('../src/components/SourceTabForm.vue', import.meta.url),
  'utf8',
)
const start = component.indexOf('type FieldValue =')
const end = component.indexOf('/*', start)
assert.ok(start >= 0 && end > start)
const formCode =
  component.slice(start, end) +
  ';globalThis.get = getFieldValue; globalThis.set = setFieldValue;'

function form(source) {
  return evaluate(formCode, { currentSource: { value: source } })
}

test('source forms preserve root and nested values including zero and false', () => {
  const source = {
    bookSourceType: 0,
    enabled: false,
    ruleSearch: { name: 'name rule' },
  }
  const f = form(source)
  assert.equal(f.get('bookSourceType'), 0)
  assert.equal(f.get('enabled'), false)
  assert.equal(f.get('name', 'ruleSearch'), 'name rule')
  f.set('enabled', undefined, true)
  f.set('name', 'ruleSearch', 'updated rule')
  assert.equal(source.enabled, true)
  assert.equal(source.ruleSearch.name, 'updated rule')
})

test('source forms recover missing or malformed rule groups while preserving other fields', () => {
  for (const invalid of [undefined, null, '', 'invalid rule group', 7]) {
    const source = { bookSourceName: 'Book source', ruleSearch: invalid }
    const f = form(source)
    assert.equal(f.get('name', 'ruleSearch'), undefined)
    f.set('name', 'ruleSearch', 'name rule')
    assert.equal(source.ruleSearch.name, 'name rule')
    assert.equal(source.bookSourceName, 'Book source')
  }
})

test('source normalization removes empty own fields recursively without changing inherited data', () => {
  const sourceFile = fs.readFileSync(
    new URL('../src/utils/souce.ts', import.meta.url),
    'utf8',
  )
  const start = sourceFile.indexOf('export const normalizeSource =')
  const end = sourceFile.indexOf('export const emptyBookSource =', start)
  assert.ok(start >= 0 && end > start)
  const { normalize } = evaluate(
    sourceFile.slice(start, end).replace('export const', 'const') +
      ';globalThis.normalize = normalizeSource;',
  )
  const inherited = { value: '' }
  const source = Object.assign(Object.create({ inherited }), {
    empty: '',
    blank: '  ',
    missing: null,
    zero: 0,
    disabled: false,
    ruleSearch: { name: 'name rule', empty: '' },
  })
  normalize(source)
  assert.deepEqual(Object.keys(source).sort(), [
    'disabled',
    'ruleSearch',
    'zero',
  ])
  assert.deepEqual(source.ruleSearch, { name: 'name rule' })
  assert.equal(source.zero, 0)
  assert.equal(source.disabled, false)
  assert.deepEqual(inherited, { value: '' })
})

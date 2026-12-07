import test from 'node:test'
import assert from 'node:assert/strict'
import { flattenExploreKinds, mergeExploreBooks } from '../src/utils/explore.js'

test('native URL categories preserve opaque rules, grouping and stable identities', () => {
  const result = flattenExploreKinds([
    { title: '推荐', url: '/list?page={{page}}' },
    {
      title: '男频',
      type: 'group',
      children: [
        {
          title: '玄幻',
          children: [{ title: '热门', url: '/hot,{"method":"POST"}' }],
        },
        { title: '都市', url: 'js-source:city' },
      ],
    },
    {
      title: '双重入口',
      url: 'root',
      children: [{ title: '子类', url: 'child' }],
    },
  ])
  assert.deepEqual(
    result.categories.map(x => [x.id, x.label, x.url]),
    [
      ['0', '推荐', '/list?page={{page}}'],
      ['1.0.0', '男频 / 玄幻 / 热门', '/hot,{"method":"POST"}'],
      ['1.1', '男频 / 都市', 'js-source:city'],
      ['2', '双重入口', 'root'],
      ['2.0', '双重入口 / 子类', 'child'],
    ],
  )
})
test('phone-only UI controls and parser errors are never treated as browse URLs', () => {
  const { categories, unsupported } = flattenExploreKinds([
    null,
    { title: 'ERROR:bad', url: 'stack trace' },
    { title: '关键词', type: 'text', url: '/not-a-category' },
    { title: '排序', type: 'select' },
    { title: '切换', type: 'toggle' },
    { title: '执行', type: 'button', action: 'evil()' },
    { title: '无地址' },
    { title: '空地址', url: '  ' },
    { title: '合法', url: 'ok' },
  ])
  assert.equal(unsupported, 4)
  assert.deepEqual(
    categories.map(x => x.url),
    ['ok'],
  )
})
test('large or recursive category trees are bounded', () => {
  assert.equal(
    flattenExploreKinds(
      Array.from({ length: 2000 }, (_, i) => ({
        title: String(i),
        url: String(i),
      })),
    ).categories.length,
    1000,
  )
  const cyclic = { title: 'loop', children: [] }
  cyclic.children.push(cyclic)
  assert.deepEqual(flattenExploreKinds([cyclic]).categories, [])
  assert.deepEqual(flattenExploreKinds(undefined).categories, [])
})
test('merging pages preserves order and original data while eliminating duplicates', () => {
  const first = [{ bookUrl: 'a', name: 'first' }]
  const next = [
    { bookUrl: 'a', name: 'updated' },
    { bookUrl: 'b' },
    { bookUrl: 'b' },
    null,
    {},
    { bookUrl: '' },
  ]
  const merged = mergeExploreBooks(first, next)
  assert.deepEqual(merged, [{ bookUrl: 'a', name: 'first' }, { bookUrl: 'b' }])
  assert.equal(first.length, 1)
  assert.equal(mergeExploreBooks(merged, next).length, 2)
  assert.equal(
    mergeExploreBooks(first, [{ bookUrl: 'b' }, { bookUrl: 'c' }], 2).length,
    2,
  )
})

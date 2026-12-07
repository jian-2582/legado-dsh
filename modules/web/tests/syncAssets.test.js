import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { test } from 'node:test'
import { syncWebAssets } from '../scripts/sync-assets.js'

async function fixture(t) {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'legado-web-sync-'))
  t.after(() => fs.rm(root, { recursive: true, force: true }))
  const source = path.join(root, 'dist')
  const destination = path.join(root, 'assets', 'vue')
  await fs.mkdir(source)
  await fs.writeFile(path.join(source, 'index.html'), 'new build')
  await fs.mkdir(path.join(source, 'assets'))
  await fs.writeFile(path.join(source, 'assets', 'app.js'), 'new script')
  return { root, source, destination }
}

async function oldAssets(destination) {
  await fs.mkdir(destination, { recursive: true })
  await fs.writeFile(path.join(destination, 'index.html'), 'previous build')
  await fs.writeFile(path.join(destination, 'obsolete.js'), 'old script')
}

test('web sync installs URL paths and removes stale assets without a CI environment', async t => {
  const { source, destination } = await fixture(t)
  await oldAssets(destination)
  await syncWebAssets(pathToFileURL(source), pathToFileURL(destination))
  assert.equal(
    await fs.readFile(path.join(destination, 'index.html'), 'utf8'),
    'new build',
  )
  assert.equal(
    await fs.readFile(path.join(destination, 'assets', 'app.js'), 'utf8'),
    'new script',
  )
  assert.deepEqual((await fs.readdir(destination)).sort(), [
    'assets',
    'index.html',
  ])
  assert.deepEqual(await fs.readdir(path.dirname(destination)), ['vue'])
})

test('web sync creates the destination on the first build', async t => {
  const { source, destination } = await fixture(t)
  await syncWebAssets(source, destination)
  assert.equal(
    await fs.readFile(path.join(destination, 'index.html'), 'utf8'),
    'new build',
  )
})

for (const invalid of ['missing', 'directory']) {
  test(`web sync preserves installed assets when index.html is ${invalid}`, async t => {
    const { source, destination } = await fixture(t)
    await oldAssets(destination)
    await fs.rm(path.join(source, 'index.html'))
    if (invalid === 'directory') await fs.mkdir(path.join(source, 'index.html'))
    await assert.rejects(syncWebAssets(source, destination))
    assert.equal(
      await fs.readFile(path.join(destination, 'index.html'), 'utf8'),
      'previous build',
    )
    assert.deepEqual(await fs.readdir(path.dirname(destination)), ['vue'])
  })
}

test('web sync preserves installed assets when staging fails', async t => {
  const { source, destination } = await fixture(t)
  await oldAssets(destination)
  t.mock.method(fs, 'cp', async () => {
    throw new Error('copy failed')
  })
  await assert.rejects(syncWebAssets(source, destination), /copy failed/)
  assert.equal(
    await fs.readFile(path.join(destination, 'index.html'), 'utf8'),
    'previous build',
  )
  assert.deepEqual(await fs.readdir(path.dirname(destination)), ['vue'])
})

test('web sync restores installed assets when publication fails', async t => {
  const { source, destination } = await fixture(t)
  await oldAssets(destination)
  const rename = fs.rename.bind(fs)
  t.mock.method(fs, 'rename', async (from, to) => {
    if (path.basename(from) === 'next') throw new Error('publish failed')
    return rename(from, to)
  })
  await assert.rejects(syncWebAssets(source, destination), /publish failed/)
  assert.equal(
    await fs.readFile(path.join(destination, 'index.html'), 'utf8'),
    'previous build',
  )
  assert.deepEqual(await fs.readdir(path.dirname(destination)), ['vue'])
})

test('web sync retains the recoverable backup if restoration fails', async t => {
  const { source, destination } = await fixture(t)
  await oldAssets(destination)
  const rename = fs.rename.bind(fs)
  t.mock.method(fs, 'rename', async (from, to) => {
    if (['next', 'previous'].includes(path.basename(from)))
      throw new Error('destination locked')
    return rename(from, to)
  })
  await assert.rejects(syncWebAssets(source, destination), error => {
    assert.ok(error instanceof AggregateError)
    assert.equal(error.errors.length, 2)
    return /previous assets remain at/.test(error.message)
  })
  const [backup] = await fs.readdir(path.dirname(destination))
  assert.match(backup, /^\.vue-sync-/)
  assert.equal(
    await fs.readFile(
      path.join(path.dirname(destination), backup, 'previous', 'index.html'),
      'utf8',
    ),
    'previous build',
  )
})

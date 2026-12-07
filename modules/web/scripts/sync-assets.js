import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// Stage the complete build before replacing the assets used by Android builds.
export async function syncWebAssets(source, destination) {
  source = source instanceof URL ? fileURLToPath(source) : path.resolve(source)
  destination =
    destination instanceof URL
      ? fileURLToPath(destination)
      : path.resolve(destination)
  if (!(await fs.stat(path.join(source, 'index.html'))).isFile()) {
    throw new Error('Web build is missing a regular index.html file')
  }

  const parent = path.dirname(destination)
  await fs.mkdir(parent, { recursive: true })
  const staging = await fs.mkdtemp(path.join(parent, '.vue-sync-'))
  const next = path.join(staging, 'next')
  const previous = path.join(staging, 'previous')
  let hadPrevious = false
  let preserveBackup = false
  try {
    await fs.cp(source, next, { recursive: true })
    try {
      await fs.rename(destination, previous)
      hadPrevious = true
    } catch (error) {
      if (error.code !== 'ENOENT') throw error
    }
    try {
      await fs.rename(next, destination)
    } catch (error) {
      if (hadPrevious) {
        try {
          await fs.rename(previous, destination)
        } catch (restoreError) {
          preserveBackup = true
          throw new AggregateError(
            [error, restoreError],
            `Web assets could not be restored; previous assets remain at ${previous}`,
          )
        }
      }
      throw error
    }
  } finally {
    if (!preserveBackup) await fs.rm(staging, { recursive: true, force: true })
  }
}

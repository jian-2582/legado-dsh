import { syncWebAssets } from './sync-assets.js'

const source = new URL('../dist/', import.meta.url)
const destination = new URL(
  '../../../app/src/main/assets/web/vue/',
  import.meta.url,
)

await syncWebAssets(source, destination)
console.log('> Web assets synchronized')

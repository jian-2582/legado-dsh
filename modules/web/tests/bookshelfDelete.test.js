import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const readSource = path =>
  readFileSync(new URL(`../src/${path}`, import.meta.url), 'utf8')

test('shows shelf removal only for shelf books and keeps card navigation separate', () => {
  const items = readSource('components/BookItems.vue')

  assert.match(items, /v-if="!isSearch"[\s\S]*class="remove-book-button"/)
  assert.match(items, /@click\.stop="handleDelete\(book as Book\)"/)
  assert.match(items, /bookDelete: \[book: Book\]/)
})

test('confirms removal, updates the shelf only after API success, and reports failures', () => {
  const shelf = readSource('views/BookShelf.vue')
  const handler = shelf.slice(
    shelf.indexOf('const deleteShelfBook = async'),
    shelf.indexOf('const handleBookClick = async'),
  )

  assert.match(shelf, /@bookDelete="deleteShelfBook"/)
  assert.match(handler, /ElMessageBox\.confirm/)
  assert.match(handler, /API\.deleteBook\(book\)/)
  assert.match(handler, /if \(!data\.isSuccess\) throw new Error/)
  assert.match(handler, /store\.shelf = store\.shelf\.filter\(item => item\.bookUrl !== book\.bookUrl\)/)
  assert.match(handler, /ElMessage\.error/)
  assert.ok(handler.indexOf('await ElMessageBox.confirm') < handler.indexOf('API.deleteBook(book)'))
})

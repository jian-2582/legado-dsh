<template>
  <main class="explore-page" :class="{ night: store.isNight }">
    <header class="explore-header">
      <div class="explore-brand">
        <span class="brand-mark" aria-hidden="true">阅</span>
        <h1>发现</h1>
      </div>
      <nav aria-label="阅读导航">
        <router-link to="/">书架</router-link>
        <router-link to="/explore" aria-current="page">发现</router-link>
        <router-link to="/bookSource">书源</router-link>
        <router-link to="/notebook">笔记本</router-link>
      </nav>
    </header>

    <div class="explore-layout">
      <aside ref="sidebar" class="explore-sidebar" aria-label="书源和分类">
        <div class="source-heading">
          <h2>发现书源</h2>
          <button
            type="button"
            class="text-button"
            :disabled="sourcesLoading"
            @click="loadSources"
          >
            刷新
          </button>
        </div>
        <el-select
          v-model="sourceUrl"
          filterable
          placeholder="选择书源"
          aria-label="选择发现书源"
          :loading="sourcesLoading"
          @change="changeSource"
        >
          <el-option
            v-for="source in sources"
            :key="source.bookSourceUrl"
            :value="source.bookSourceUrl"
            :label="source.bookSourceName"
          >
            <span>{{ source.bookSourceName }}</span
            ><small class="source-group">{{ source.bookSourceGroup }}</small>
          </el-option>
        </el-select>
        <div v-if="sourcesError" class="inline-error" role="alert">
          {{ sourcesError
          }}<button class="text-button" @click="loadSources">重试</button>
        </div>
        <div
          v-else-if="!sourcesLoading && !sources.length"
          class="sidebar-empty"
        >
          暂无发现书源，请在手机或书源编辑器中启用发现并配置发现分类。
        </div>
        <p v-if="selectedSource?.bookSourceGroup" class="group-label">
          {{ selectedSource.bookSourceGroup }}
        </p>
        <router-link
          v-if="selectedSource"
          class="source-search-link"
          :to="sourceSearchPath(selectedSource.bookSourceUrl, selectedSource.bookSourceName, '/explore')"
        >在此书源中搜索</router-link>
        <div v-if="sourceUrl" class="category-heading">
          <h2>分类</h2>
          <span>{{ categories.length }}</span>
        </div>
        <div v-if="categoriesLoading" class="sidebar-empty" role="status">
          正在解析分类…
        </div>
        <div v-else-if="categoriesError" class="inline-error" role="alert">
          {{ categoriesError
          }}<button class="text-button" @click="loadCategories">重试</button>
        </div>
        <div v-else ref="categoryList" class="category-list" aria-label="发现分类">
          <button
            v-for="category in categories"
            :key="category.id"
            type="button"
            class="category-button"
            :class="{ selected: categoryId === category.id }"
            :aria-pressed="categoryId === category.id"
            @click="selectCategory(category)"
          >
            {{ category.label }}
          </button>
          <p
            v-if="sourceUrl && !sourcesLoading && !categories.length"
            class="sidebar-empty"
          >
            此书源没有可浏览的分类。
          </p>
        </div>
        <p v-if="unsupported" class="control-hint">
          此书源还包含交互控件，请在手机端操作这些控件。
        </p>
      </aside>

      <section ref="results" class="explore-results" :aria-busy="booksLoading">
        <header class="results-heading">
          <div>
            <h2>{{ selectedCategory?.label || '找一本想读的书' }}</h2>
            <p>
              {{ selectedSource?.bookSourceName || '选择书源，浏览分类与榜单'
              }}<span v-if="books.length"> · {{ books.length }} 本</span>
            </p>
          </div>
          <button
            v-if="selectedCategory"
            type="button"
            class="outline-button"
            :disabled="booksLoading"
            @click="loadBooks(true)"
          >
            重新加载
          </button>
        </header>
        <div v-if="booksError" class="results-error" role="alert">
          <span>{{ booksError }}</span
          ><button class="text-button" @click="loadBooks(page === 0)">
            重试
          </button>
        </div>
        <div
          v-if="booksLoading && !books.length"
          class="book-grid skeleton-grid"
          aria-label="正在加载书籍"
          role="status"
        >
          <div v-for="n in 6" :key="n" class="skeleton-card">
            <i />
            <div><b /><b /><b /></div>
          </div>
        </div>
        <div v-else-if="books.length" class="book-grid">
          <button
            v-for="book in books"
            :key="book.bookUrl"
            type="button"
            class="discovery-book"
            :disabled="!!openingUrl"
            @click="openBook(book)"
            :aria-label="`阅读《${book.name}》`"
          >
            <img
              :src="coverUrl(book)"
              :alt="`${book.name}封面`"
              loading="lazy"
              @error.once="coverError($event, book)"
            />
            <span class="book-info"
              ><strong>{{ book.name }}</strong
              ><span class="book-author">{{ book.author || '佚名' }}</span
              ><span v-if="book.kind" class="book-kind">{{ book.kind }}</span
              ><span class="book-intro">{{
                book.intro || book.latestChapterTitle || '暂无简介'
              }}</span
              ><span class="book-action">{{
                openingUrl === book.bookUrl ? '正在打开…' : '开始阅读 ↗'
              }}</span></span
            >
          </button>
        </div>
        <div
          v-else-if="!booksError && !categoriesLoading && !sourcesLoading"
          class="empty-state"
          role="status"
        >
          <svg viewBox="0 0 64 64" aria-hidden="true">
            <circle cx="32" cy="32" r="25" />
            <path d="m41 23-6 12-12 6 6-12Z" />
            <path d="M32 3v8M32 53v8M3 32h8M53 32h8" />
          </svg>
          <h3>
            {{
              selectedCategory ? '这个分类暂时没有书籍' : '从一个分类开始探索'
            }}
          </h3>
          <p>
            {{
              selectedCategory
                ? '可以重新加载，或换一个分类看看。'
                : '这里会展示手机书源的分类、榜单和推荐。'
            }}
          </p>
        </div>
        <footer v-if="books.length" class="load-more">
          <button
            v-if="hasMore"
            type="button"
            class="load-button"
            :disabled="booksLoading || !!openingUrl"
            @click="loadBooks(false)"
          >
            {{ booksLoading ? '正在加载…' : '加载更多' }}
          </button>
          <span v-else>{{
            books.length >= 2000
              ? '已展示 2000 本，请切换分类继续浏览'
              : '没有更多书籍了'
          }}</span>
          <small>已加载 {{ page }} 页</small>
        </footer>
      </section>
    </div>
  </main>
</template>

<script setup lang="ts">
import { sourceSearchPath } from '@/utils/sourceSearch'
import '@/assets/bookshelf.css'
import API, { legado_http_entry_point } from '@api'
import type { LeagdoApiResponse } from '@/api/api'
import type { Book, SeachBook } from '@/book'
import type { ExploreCategory, ExploreSource } from '@/explore'
import { flattenExploreKinds, mergeExploreBooks } from '@/utils/explore'
import { isLegadoUrl } from '@/utils/utils'

defineOptions({ name: 'BookExplore' })

const sidebar = ref<HTMLElement>()
const categoryList = ref<HTMLElement>()
const results = ref<HTMLElement>()
let scrollPosition = { left: 0, top: 0, sidebar: 0, categories: 0, results: 0 }
let active = true
let openingGeneration = 0
const store = useBookStore()
const router = useRouter()
const sources = shallowRef<ExploreSource[]>([])
const categories = shallowRef<ExploreCategory[]>([])
const books = shallowRef<SeachBook[]>([])
const sourceUrl = ref('')
const categoryId = ref('')
const page = ref(0)
const hasMore = ref(true)
const unsupported = ref(0)
const sourcesLoading = ref(false)
const categoriesLoading = ref(false)
const booksLoading = ref(false)
const sourcesError = ref('')
const categoriesError = ref('')
const booksError = ref('')
const openingUrl = ref('')
const selectedSource = computed(() =>
  sources.value.find(source => source.bookSourceUrl === sourceUrl.value),
)
const selectedCategory = computed(() =>
  categories.value.find(category => category.id === categoryId.value),
)
const memoryKey = `legado:explore:${legado_http_entry_point}`
let savedSource = '',
  savedCategory = ''
try {
  const memory = JSON.parse(sessionStorage.getItem(memoryKey) || '{}')
  savedSource = memory.sourceUrl || ''
  savedCategory = memory.categoryUrl || ''
} catch {
  /* Ignore stale browser state. */
}
let disposed = false
let sourceRequest: AbortController | undefined
let categoryRequest: AbortController | undefined
let bookRequest: AbortController | undefined

const unwrap = <T,>(response: LeagdoApiResponse<T>): T => {
  if (!response.isSuccess)
    throw new Error(response.errorMsg || '加载失败，请重试')
  return response.data
}
const message = (error: unknown) =>
  error === 'cancel' || error === 'close'
    ? '未授权访问，请点击重试'
    : error instanceof Error
      ? error.message
      : '加载失败，请检查手机 Web 服务'
const remember = () => {
  savedSource = sourceUrl.value
  savedCategory = selectedCategory.value?.url || ''
  try {
    sessionStorage.setItem(
      memoryKey,
      JSON.stringify({ sourceUrl: savedSource, categoryUrl: savedCategory }),
    )
  } catch {
    /* Storage can be disabled. */
  }
}
const cancelBooks = () => {
  bookRequest?.abort()
  booksLoading.value = false
}
const resetBooks = () => {
  cancelBooks()
  books.value = []
  page.value = 0
  hasMore.value = true
  booksError.value = ''
}

async function loadSources() {
  sourceRequest?.abort()
  categoryRequest?.abort()
  resetBooks()
  categories.value = []
  categoriesLoading.value = false
  categoriesError.value = ''
  unsupported.value = 0
  const request = (sourceRequest = new AbortController())
  sourcesLoading.value = true
  sourcesError.value = ''
  try {
    const response = await API.getExploreSources(request.signal)
    if (disposed || request.signal.aborted) return
    sources.value = unwrap(response.data)
    sourceUrl.value = sources.value.some(
      source => source.bookSourceUrl === savedSource,
    )
      ? savedSource
      : sources.value[0]?.bookSourceUrl || ''
    await loadCategories()
  } catch (error) {
    if (!disposed && !request.signal.aborted)
      sourcesError.value = message(error)
  } finally {
    if (!disposed && !request.signal.aborted) sourcesLoading.value = false
  }
}
function changeSource() {
  savedCategory = ''
  void loadCategories()
}
async function loadCategories() {
  categoryRequest?.abort()
  resetBooks()
  categories.value = []
  categoryId.value = ''
  categoriesError.value = ''
  unsupported.value = 0
  if (!sourceUrl.value || disposed) return
  const request = (categoryRequest = new AbortController())
  categoriesLoading.value = true
  try {
    const response = await API.getExploreKinds(sourceUrl.value, request.signal)
    if (disposed || request.signal.aborted) return
    const parsed = flattenExploreKinds(unwrap(response.data))
    categories.value = parsed.categories
    unsupported.value = parsed.unsupported
    const category =
      categories.value.find(category => category.url === savedCategory) ||
      categories.value[0]
    if (category) selectCategory(category)
    else remember()
  } catch (error) {
    if (!disposed && !request.signal.aborted)
      categoriesError.value = message(error)
  } finally {
    if (!disposed && !request.signal.aborted) categoriesLoading.value = false
  }
}
function selectCategory(category: ExploreCategory) {
  categoryId.value = category.id
  remember()
  void loadBooks(true)
}
async function loadBooks(reset = false) {
  const category = selectedCategory.value
  if (
    !category ||
    disposed ||
    (!reset && (booksLoading.value || !hasMore.value))
  )
    return
  if (reset) resetBooks()
  const request = (bookRequest = new AbortController())
  const nextPage = page.value + 1
  booksLoading.value = true
  booksError.value = ''
  try {
    const response = await API.exploreBooks(
      sourceUrl.value,
      category.url,
      nextPage,
      request.signal,
    )
    if (disposed || request.signal.aborted) return
    const result = unwrap(response.data)
    const merged = mergeExploreBooks(books.value, result.books)
    hasMore.value =
      result.hasMore &&
      merged.length > books.value.length &&
      merged.length < 2000 &&
      nextPage < 100000
    books.value = merged
    page.value = nextPage
    if (active && result.truncated) ElMessage.warning('本页书籍较多，仅展示前 500 本')
  } catch (error) {
    if (!disposed && !request.signal.aborted) booksError.value = message(error)
  } finally {
    if (!disposed && !request.signal.aborted) booksLoading.value = false
  }
}
const coverUrl = (book: SeachBook) =>
  !book.coverUrl || isLegadoUrl(book.coverUrl)
    ? API.getProxyCoverUrl(book.coverUrl || book.bookUrl)
    : book.coverUrl
const coverError = (event: Event, book: SeachBook) => {
  ;(event.target as HTMLImageElement).src = API.getProxyCoverUrl(
    book.coverUrl || book.bookUrl,
  )
}
async function openBook(book: SeachBook) {
  if (openingUrl.value) return
  openingUrl.value = book.bookUrl
  const selected = categoryId.value,
    source = sourceUrl.value,
    generation = ++openingGeneration
  const isCurrent = () =>
    !disposed && active && generation === openingGeneration &&
    selected === categoryId.value && source === sourceUrl.value
  try {
    const response = await API.getBookShelf()
    if (!isCurrent()) return
    // The existing empty-shelf response is isSuccess:false. Other errors must not overwrite a book.
    if (
      !response.data.isSuccess &&
      !response.data.errorMsg.includes('还没有添加小说')
    )
      throw new Error(response.data.errorMsg)
    const existing: Book | undefined = response.data.isSuccess
      ? response.data.data.find(item => item.bookUrl === book.bookUrl)
      : undefined
    if (!existing) unwrap((await API.saveBook(book)).data)
    if (!isCurrent()) return
    const reading = {
      bookUrl: book.bookUrl,
      name: existing?.name || book.name,
      author: existing?.author || book.author || '',
      chapterIndex: existing?.durChapterIndex || 0,
      chapterPos: existing?.durChapterPos || 0,
      isSeachBook: !existing,
    }
    sessionStorage.setItem('bookUrl', reading.bookUrl)
    sessionStorage.setItem('bookName', reading.name)
    sessionStorage.setItem('bookAuthor', reading.author)
    sessionStorage.setItem('chapterIndex', String(reading.chapterIndex))
    sessionStorage.setItem('chapterPos', String(reading.chapterPos))
    sessionStorage.setItem('isSeachBook', String(reading.isSeachBook))
    localStorage.setItem('readingRecent', JSON.stringify(reading))
    await router.push({ path: '/chapter', state: { readingReturnTo: '/explore' } })
  } catch (error) {
    if (isCurrent()) ElMessage.error(message(error))
  } finally {
    if (!disposed && generation === openingGeneration) openingUrl.value = ''
  }
}
onMounted(() => {
  void store.loadWebConfig().catch(() => {})
  void loadSources()
})
// Keep the bounded discovery list in memory; restore both desktop panes and mobile scrolling.
onBeforeRouteLeave(() => {
  scrollPosition = {
    left: window.scrollX,
    top: window.scrollY,
    sidebar: sidebar.value?.scrollTop || 0,
    categories: categoryList.value?.scrollTop || 0,
    results: results.value?.scrollTop || 0,
  }
})
onActivated(async () => {
  active = true
  await nextTick()
  if (!active || disposed) return
  if (sidebar.value) sidebar.value.scrollTop = scrollPosition.sidebar
  if (categoryList.value) categoryList.value.scrollTop = scrollPosition.categories
  if (results.value) results.value.scrollTop = scrollPosition.results
  window.scrollTo(scrollPosition.left, scrollPosition.top)
})
onDeactivated(() => {
  active = false
  // A late book-open response must not navigate away from the page the user chose.
  openingGeneration++
  openingUrl.value = ''
})
onBeforeUnmount(() => {
  disposed = true
  sourceRequest?.abort()
  categoryRequest?.abort()
  bookRequest?.abort()
})
</script>

<style scoped>
.source-search-link {
  display: block;
  margin-top: 16px;
  padding: 10px 14px;
  border: 1px solid var(--line);
  border-radius: 8px;
  color: var(--accent);
  background: var(--surface);
  text-align: center;
  text-decoration: none;
  font-size: 13px;
}
.source-search-link:hover { background: var(--soft); }
.explore-page {
  --surface: #fff;
  --canvas: #f6f7f5;
  --ink: #263932;
  --muted: #7d8781;
  --line: #e6ebe6;
  --accent: #337361;
  --soft: #e8f0eb;
  height: 100vh;
  height: 100dvh;
  display: flex;
  flex-direction: column;
  background: var(--canvas);
  color: var(--ink);
}
.explore-page.night {
  --surface: #232826;
  --canvas: #191e1c;
  --ink: #d6dfd9;
  --muted: #9daaa2;
  --line: #354039;
  --accent: #a2ceba;
  --soft: #30483b;
}
.explore-page * {
  box-sizing: border-box;
}
.explore-page button,
.explore-page a {
  -webkit-tap-highlight-color: transparent;
}
.explore-page button {
  font: inherit;
  cursor: pointer;
}
.explore-page button:disabled {
  cursor: wait;
  opacity: 0.6;
}
.explore-page :focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 3px;
}
.explore-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 18px 36px;
  border-bottom: 1px solid var(--line);
  background: var(--surface);
}
.explore-brand {
  display: flex;
  align-items: center;
  gap: 12px;
}
.brand-mark {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  color: var(--surface);
  background: var(--accent);
  border-radius: 10px;
  font-family: serif;
  font-size: 21px;
}
h1 {
  font-size: 21px;
  font-weight: 600;
  margin: 0;
}
h2 {
  font-size: 15px;
  margin: 0;
  font-weight: 600;
}
.explore-header nav {
  display: flex;
  gap: 8px;
}
.explore-header a {
  padding: 8px 18px;
  color: var(--muted);
  text-decoration: none;
  border-radius: 20px;
  font-size: 14px;
}
.explore-header a.router-link-exact-active {
  color: var(--accent);
  background: var(--soft);
  font-weight: 600;
}
.explore-layout {
  display: grid;
  grid-template-columns: 260px minmax(0, 1fr);
  flex: 1;
  min-height: 0;
}
.explore-sidebar {
  padding: 26px 22px;
  background: var(--surface);
  border-right: 1px solid var(--line);
  overflow-y: auto;
}
.source-heading,
.category-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 16px;
}
.category-heading {
  margin-top: 30px;
  color: var(--muted);
}
.category-heading span {
  font-size: 12px;
}
.source-group {
  margin-left: 12px;
  color: #929b94;
}
.group-label {
  color: var(--muted);
  font-size: 12px;
  margin-bottom: 0;
}
.category-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.category-button {
  border: 0;
  border-radius: 9px;
  padding: 11px 13px;
  text-align: left;
  background: transparent;
  color: var(--muted);
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.category-button:hover {
  background: var(--canvas);
  color: var(--ink);
}
.category-button.selected {
  color: var(--accent);
  background: var(--soft);
  font-weight: 600;
}
.text-button {
  padding: 4px 0;
  border: 0;
  color: var(--accent);
  background: transparent;
  font-size: 13px;
}
.sidebar-empty,
.control-hint {
  color: var(--muted);
  font-size: 13px;
  line-height: 1.8;
  margin-top: 15px;
}
.control-hint {
  font-size: 12px;
}
.explore-results {
  padding: 30px 36px 100px;
  overflow-y: auto;
  min-width: 0;
}
.results-heading {
  display: flex;
  gap: 12px;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 24px;
}
.results-heading h2 {
  font-size: 22px;
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.results-heading p {
  color: var(--muted);
  font-size: 13px;
  margin: 8px 0 0;
}
.outline-button,
.load-button {
  background: var(--surface);
  color: var(--accent);
  border: 1px solid var(--line);
  border-radius: 9px;
  padding: 9px 16px;
  white-space: nowrap;
  font-size: 13px !important;
}
.book-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
  gap: 16px;
}
.discovery-book {
  display: flex;
  gap: 18px;
  min-width: 0;
  text-align: left;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--surface);
  padding: 20px;
  color: var(--ink);
  transition:
    border-color 0.15s,
    box-shadow 0.15s;
}
.discovery-book:hover {
  border-color: var(--accent);
  box-shadow: 0 4px 18px #1c38290d;
}
.discovery-book img {
  width: 78px;
  height: 110px;
  object-fit: cover;
  background: var(--soft);
  border-radius: 5px;
  flex-shrink: 0;
}
.book-info {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 6px;
  flex: 1;
}
.book-info strong {
  font-size: 16px;
  line-height: 1.5;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.book-author,
.book-intro {
  font-size: 12px;
  color: var(--muted);
}
.book-kind {
  font-size: 11px;
  color: var(--accent);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.book-intro {
  line-height: 1.7;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.book-action {
  font-size: 12px;
  color: var(--accent);
  margin-top: auto;
  padding-top: 4px;
}
.load-more {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
  margin-top: 32px;
  color: var(--muted);
  font-size: 13px;
}
.load-button {
  min-width: 170px;
}
.load-more small {
  font-size: 12px;
}
.inline-error,
.results-error {
  font-size: 13px;
  color: #bc574a;
  line-height: 1.8;
}
.inline-error .text-button {
  margin-left: 10px;
}
.results-error {
  display: flex;
  align-items: center;
  gap: 16px;
  margin-bottom: 20px;
  padding: 12px 16px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--surface);
}
.empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  color: var(--muted);
  padding: 80px 16px;
}
.empty-state svg {
  width: 62px;
  stroke: var(--accent);
  fill: none;
  stroke-width: 1.4;
  margin-bottom: 20px;
  opacity: 0.6;
}
.empty-state h3 {
  font-size: 17px;
  font-weight: 500;
  color: var(--ink);
  margin: 0;
}
.empty-state p {
  font-size: 13px;
  line-height: 1.8;
}
.skeleton-card {
  display: flex;
  gap: 18px;
  padding: 20px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--surface);
}
.skeleton-card i {
  width: 78px;
  height: 110px;
  border-radius: 5px;
  background: var(--soft);
}
.skeleton-card div {
  flex: 1;
  padding-top: 8px;
}
.skeleton-card b {
  display: block;
  height: 12px;
  margin-bottom: 20px;
  background: var(--soft);
  border-radius: 3px;
}
.skeleton-card b:last-child {
  width: 65%;
}
@media (max-width: 750px) {
  .explore-page {
    height: auto;
    min-height: 100dvh;
  }
  .explore-header {
    padding: 14px 18px;
  }
  .explore-header a {
    padding: 7px 13px;
  }
  .explore-layout {
    display: flex;
    flex-direction: column;
  }
  .explore-sidebar {
    padding: 18px 20px 14px;
    overflow: visible;
    border-right: 0;
    border-bottom: 1px solid var(--line);
  }
  .source-heading {
    margin-bottom: 10px;
  }
  .category-heading {
    margin: 18px 0 10px;
  }
  .category-list {
    flex-direction: row;
    flex-wrap: wrap;
    max-height: 156px;
    overflow-y: auto;
    gap: 6px;
  }
  .category-button {
    padding: 7px 12px;
    font-size: 13px !important;
  }
  .explore-results {
    padding: 22px 18px 100px;
    overflow: visible;
  }
  .results-heading h2 {
    font-size: 19px;
  }
  .book-grid {
    grid-template-columns: minmax(0, 1fr);
    gap: 10px;
  }
  .discovery-book {
    padding: 16px;
  }
  .empty-state {
    padding: 44px 10px;
  }
}
@media (prefers-reduced-motion: reduce) {
  .discovery-book {
    transition: none;
  }
}
</style>

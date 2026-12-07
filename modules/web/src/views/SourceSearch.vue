<template>
  <main class="source-search-page" :class="{ night: store.isNight }">
    <header class="search-header">
      <button type="button" class="text-button" @click="returnToSource">← {{ from === '/explore' ? '发现' : '书源' }}</button>
      <h1>源内搜索</h1>
      <router-link to="/">书架</router-link>
    </header>
    <section class="search-content">
      <header class="source-heading">
        <span class="source-badge">当前书源</span>
        <h2>{{ sourceName || '未选择书源' }}</h2>
      </header>
      <form class="search-form" role="search" @submit.prevent="startSearch">
        <el-input v-model="keyword" placeholder="输入书名或作者，仅搜索当前书源" aria-label="书名或作者" :maxlength="512" clearable />
        <button type="submit" class="primary-button" :disabled="!sourceUrl || !keyword.trim()">搜索</button>
        <button v-if="loading" type="button" class="outline-button" @click="cancelSearch">取消</button>
      </form>
      <p v-if="!sourceUrl" class="search-error" role="alert">请先从书源列表或发现页选择一个书源。</p>
      <div v-if="error" class="search-error" role="alert">
        <span>{{ error }}</span><button type="button" class="text-button" @click="loadPage">重试</button>
      </div>
      <p class="search-status" role="status" aria-live="polite">
        <template v-if="loading">正在搜索「{{ submittedKeyword }}」…</template>
        <template v-else-if="cancelled">已取消等待，可以重新搜索。</template>
        <template v-else-if="searched && books.length">「{{ submittedKeyword }}」 · {{ books.length }} 本</template>
        <template v-else-if="searched && !error">没有找到「{{ submittedKeyword }}」，试试其他书名或作者。</template>
        <template v-else-if="!error">输入关键词开始搜索</template>
      </p>
      <div class="search-books" :aria-busy="loading">
        <button v-for="book in books" :key="book.bookUrl" type="button" class="search-book" :disabled="!!openingUrl" @click="openBook(book)">
          <img :src="coverUrl(book)" alt="" loading="lazy" @error.once="coverError($event, book)" />
          <span class="book-info">
            <strong>{{ book.name }}</strong>
            <span class="book-author">{{ book.author || '作者未知' }}</span>
            <span v-if="book.kind" class="book-kind">{{ book.kind }}</span>
            <span v-if="book.intro" class="book-intro">{{ plainIntro(book.intro) }}</span>
            <span class="book-action">{{ openingUrl === book.bookUrl ? '正在打开…' : '打开阅读' }}</span>
          </span>
        </button>
      </div>
      <div v-if="books.length" class="pagination">
        <button v-if="hasMore" type="button" class="outline-button" :disabled="loading" @click="loadPage">{{ loading ? '加载中…' : '加载更多' }}</button>
        <span v-else>{{ books.length >= 2000 ? '已展示 2000 本，请缩小搜索范围' : '没有更多结果了' }}</span>
      </div>
    </section>
  </main>
</template>

<script setup lang="ts">
import '@/assets/bookshelf.css'
import API from '@api'
import type { LeagdoApiResponse } from '@/api/api'
import type { Book, SeachBook } from '@/book'
import { useBookStore } from '@/store'
import { mergeExploreBooks } from '@/utils/explore'
import { isLegadoUrl } from '@/utils/utils'

defineOptions({ name: 'SourceSearch' })

const route = useRoute()
const router = useRouter()
const store = useBookStore()
const queryText = (value: unknown) => typeof value === 'string' ? value : ''
const sourceUrl = ref('')
const sourceName = ref('')
const from = ref('/bookSource')
const searchPath = ref('')
const keyword = ref('')
const submittedKeyword = ref('')
const books = shallowRef<SeachBook[]>([])
const page = ref(0)
const hasMore = ref(false)
const loading = ref(false)
const searched = ref(false)
const cancelled = ref(false)
const error = ref('')
const openingUrl = ref('')
let active = true
let disposed = false
let generation = 0
let request: AbortController | undefined
let scrollPosition = { x: 0, y: 0 }

const message = (cause: unknown) => cause === 'cancel' || cause === 'close'
  ? '未授权访问，请点击重试'
  : cause instanceof Error ? cause.message : '搜索失败，请检查手机 Web 服务'
const unwrap = <T,>(response: LeagdoApiResponse<T>): T => {
  if (!response.isSuccess) throw new Error(response.errorMsg || '请求失败')
  return response.data
}
const cancelSearch = () => {
  request?.abort()
  if (loading.value) cancelled.value = true
  loading.value = false
}
watch(() => route.name === 'sourceSearch' ? route.fullPath : undefined, path => {
  if (!path) return
  const nextSource = queryText(route.query.sourceUrl)
  if (sourceUrl.value !== nextSource) {
    cancelSearch()
    generation++
    openingUrl.value = ''
    books.value = []
    keyword.value = ''
    submittedKeyword.value = ''
    page.value = 0
    hasMore.value = false
    searched.value = false
    cancelled.value = false
    error.value = ''
    scrollPosition = { x: 0, y: 0 }
  }
  sourceUrl.value = nextSource
  sourceName.value = queryText(route.query.sourceName) || nextSource
  from.value = route.query.from === '/explore' ? '/explore' : '/bookSource'
  searchPath.value = path
}, { immediate: true })

async function startSearch() {
  const key = keyword.value.trim()
  if (!key || !sourceUrl.value) return
  cancelSearch()
  generation++
  openingUrl.value = ''
  submittedKeyword.value = key
  books.value = []
  page.value = 0
  hasMore.value = true
  searched.value = true
  await loadPage()
}
async function loadPage() {
  if (!sourceUrl.value || !submittedKeyword.value || loading.value || disposed || !active) return
  const current = new AbortController()
  request?.abort()
  request = current
  loading.value = true
  cancelled.value = false
  error.value = ''
  const nextPage = page.value + 1
  try {
    const response = await API.searchSourceBooks(sourceUrl.value, submittedKeyword.value, nextPage, current.signal)
    if (disposed || current.signal.aborted || !active) return
    const result = unwrap(response.data)
    const merged = mergeExploreBooks(books.value, result.books)
    hasMore.value = result.hasMore && merged.length > books.value.length && merged.length < 2000 && nextPage < 100000
    books.value = merged
    page.value = nextPage
    sourceName.value = result.sourceName || sourceName.value
    if (result.truncated) ElMessage.warning('本页结果较多，仅展示前 500 本，请使用更具体的关键词')
  } catch (cause) {
    if (!disposed && !current.signal.aborted && active) error.value = message(cause)
  } finally {
    if (!disposed && !current.signal.aborted) loading.value = false
  }
}
const plainIntro = (text: string) => text.replace(/<[^>]*>/g, ' ').replace(/&nbsp;/g, ' ').trim()
const coverUrl = (book: SeachBook) => !book.coverUrl || isLegadoUrl(book.coverUrl)
  ? API.getProxyCoverUrl(book.coverUrl || book.bookUrl) : book.coverUrl
const coverError = (event: Event, book: SeachBook) => {
  ;(event.target as HTMLImageElement).src = API.getProxyCoverUrl(book.coverUrl || book.bookUrl)
}
async function openBook(book: SeachBook) {
  if (openingUrl.value) return
  openingUrl.value = book.bookUrl
  const currentGeneration = ++generation
  const isCurrent = () => !disposed && active && currentGeneration === generation
  try {
    const response = await API.getBookShelf()
    if (!isCurrent()) return
    if (!response.data.isSuccess && !response.data.errorMsg.includes('还没有添加小说')) throw new Error(response.data.errorMsg)
    const existing: Book | undefined = response.data.isSuccess
      ? response.data.data.find(item => item.bookUrl === book.bookUrl) : undefined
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
    await router.push({ path: '/chapter', state: { readingReturnTo: searchPath.value } })
  } catch (cause) {
    if (isCurrent()) ElMessage.error(message(cause))
  } finally {
    if (!disposed && currentGeneration === generation) openingUrl.value = ''
  }
}
function returnToSource() {
  if (router.options.history.state.back === from.value) router.back()
  else void router.push(from.value)
}
onMounted(() => { void store.loadWebConfig().catch(() => {}) })
onBeforeRouteLeave(() => { scrollPosition = { x: window.scrollX, y: window.scrollY } })
onActivated(async () => {
  active = true
  await nextTick()
  if (active && !disposed) window.scrollTo(scrollPosition.x, scrollPosition.y)
})
onDeactivated(() => {
  active = false
  cancelSearch()
  generation++
  openingUrl.value = ''
})
onBeforeUnmount(() => {
  disposed = true
  request?.abort()
})
</script>

<style scoped>
.source-search-page {
  --surface: #fff;
  --canvas: #f6f7f5;
  --ink: #263932;
  --muted: #7d8781;
  --line: #e6ebe6;
  --accent: #337361;
  --soft: #e8f0eb;
  min-height: 100dvh;
  color: var(--ink);
  background: var(--canvas);
}
.source-search-page.night {
  --surface: #232826;
  --canvas: #191e1c;
  --ink: #d6dfd9;
  --muted: #9daaa2;
  --line: #354039;
  --accent: #a2ceba;
  --soft: #30483b;
}
.source-search-page * { box-sizing: border-box; }
.source-search-page button { font: inherit; cursor: pointer; }
.source-search-page button:disabled { cursor: default; opacity: .65; }
.source-search-page a { color: var(--accent); text-decoration: none; }
.search-header { display: flex; align-items: center; justify-content: space-between; padding: 20px 32px; border-bottom: 1px solid var(--line); background: var(--surface); }
.search-header h1 { margin: 0; font-size: 19px; font-weight: 600; }
.search-header a { font-size: 14px; }
.search-content { max-width: 1180px; margin: auto; padding: 32px 32px 100px; }
.source-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; margin-bottom: 22px; }
.source-heading h2 { margin: 0; font-size: 22px; overflow-wrap: anywhere; }
.source-badge { padding: 5px 10px; border-radius: 6px; background: var(--soft); color: var(--accent); font-size: 12px; }
.search-form { display: flex; align-items: center; gap: 10px; }
.search-form .el-input { min-width: 0; flex: 1; --el-input-bg-color: var(--surface); --el-input-text-color: var(--ink); --el-input-border-color: var(--line); }
.primary-button, .outline-button { flex: none; border-radius: 8px; padding: 8px 18px; border: 1px solid var(--line); background: var(--surface); color: var(--accent); font-size: 14px !important; }
.primary-button { background: var(--accent); color: var(--surface); border-color: var(--accent); }
.text-button { background: transparent; border: 0; color: var(--accent); font-size: 14px !important; padding: 4px 0; }
.search-status { min-height: 22px; color: var(--muted); font-size: 13px; line-height: 1.8; margin: 20px 0; }
.search-error { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; color: #bc574a; line-height: 1.8; font-size: 14px; margin-top: 20px; }
.search-books { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(290px, 100%), 1fr)); gap: 16px; }
.search-book { display: flex; text-align: left; gap: 18px; padding: 20px; background: var(--surface); color: var(--ink); border: 1px solid var(--line); border-radius: 12px; min-width: 0; }
.search-book:hover { border-color: var(--accent); }
.search-book img { flex: none; width: 78px; height: 110px; object-fit: cover; border-radius: 5px; background: var(--soft); }
.book-info { display: flex; flex-direction: column; min-width: 0; gap: 6px; }
.book-info strong { font-size: 16px; line-height: 1.5; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.book-author, .book-intro { font-size: 12px; line-height: 1.7; color: var(--muted); }
.book-kind { color: var(--accent); font-size: 11px; }
.book-intro, .book-kind { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.book-action { color: var(--accent); font-size: 12px; margin-top: auto; padding-top: 3px; }
.pagination { display: flex; justify-content: center; margin-top: 30px; color: var(--muted); font-size: 13px; }
@media (max-width: 750px) {
  .search-header { padding: 16px 18px; }
  .search-content { padding: 24px 18px 100px; }
  .source-heading h2 { font-size: 19px; }
  .search-form { gap: 8px; flex-wrap: wrap; }
  .search-form .el-input { min-width: 140px; }
  .primary-button, .outline-button { padding: 8px 12px; }
  .search-book { padding: 16px; }
}
</style>

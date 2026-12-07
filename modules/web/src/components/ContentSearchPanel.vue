<template>
  <el-drawer
    v-model="visible"
    title="正文搜索"
    class="content-search-panel"
    :class="{ 'search-night': isNight }"
    :style="panelStyle"
    size="min(440px, 100vw)"
    append-to-body
    @click.stop
    @keydown.stop
    @keyup.stop
  >
    <form class="search-form" @submit.prevent="startSearch">
      <el-input
        ref="input"
        v-model="query"
        placeholder="输入正文关键词"
        aria-label="正文搜索关键词"
        maxlength="512"
        clearable
        @keydown.esc.prevent="visible = false"
      />
      <el-button native-type="submit" type="primary" :disabled="!query.trim()"
        >搜索</el-button
      >
    </form>
    <div class="search-options">
      <el-radio-group
        v-model="scope"
        size="small"
        aria-label="搜索范围"
        @change="restartSearch"
      >
        <el-radio-button value="all">全书</el-radio-button>
        <el-radio-button value="down">向下</el-radio-button>
        <el-radio-button value="up">向上</el-radio-button>
      </el-radio-group>
      <div class="search-switches">
        <el-checkbox v-model="regex" @change="restartSearch">正则</el-checkbox>
        <el-checkbox v-model="replace" @change="restartSearch"
          >替换净化</el-checkbox
        >
      </div>
    </div>
    <div class="search-status" aria-live="polite">
      <span>{{ statusText }}</span>
      <el-button v-if="running" size="small" @click="stopSearch"
        >停止</el-button
      >
    </div>
    <p class="search-hint">
      网络书籍仅搜索已缓存正文；本地书籍搜索全文。正则使用 JavaScript 语法。
    </p>
    <el-alert
      v-if="error"
      :title="error"
      type="error"
      :closable="false"
      show-icon
    />
    <p v-if="failed" class="search-warning">
      {{ failed }} 章读取失败或超过大小限制，结果可能不完整。
    </p>
    <p v-if="limited" class="search-warning">
      已达到 {{ SEARCH_RESULT_LIMIT }} 条上限，请缩小范围或调整关键词。
    </p>
    <div ref="resultList" class="search-results">
      <p
        v-if="hasSearched && !running && !results.length && !error"
        class="search-empty"
      >
        {{ stopped ? '搜索已停止，暂无结果' : '未找到匹配内容' }}
      </p>
      <button
        v-for="(hit, index) in pageResults"
        :key="`${hit.chapterIndex}:${hit.position}`"
        type="button"
        class="search-result"
        :class="{ selected: activeIndex === pageStart + index }"
        :disabled="jumping"
        @click="selectResult(pageStart + index)"
      >
        <span class="search-result-title">{{ hit.chapterTitle }}</span>
        <span class="search-excerpt"
          >{{ hit.excerptBefore
          }}<mark>{{ hit.excerptMatch || '（零宽匹配）' }}</mark
          >{{ hit.excerptAfter }}</span
        >
      </button>
    </div>
    <el-pagination
      v-if="results.length > pageSize"
      v-model:current-page="page"
      :total="results.length"
      :page-size="pageSize"
      layout="prev, pager, next"
      :pager-count="5"
      small
      @current-change="resultList?.scrollTo(0, 0)"
    />
  </el-drawer>
  <div
    v-if="activeIndex >= 0 && results.length && !visible"
    class="search-navigation"
    :class="{ 'search-night': isNight }"
    :style="panelStyle"
    role="region"
    aria-label="搜索结果导航"
    @click.stop
    @keydown.stop
    @keyup.stop
  >
    <el-button
      text
      aria-label="上一个搜索结果"
      :disabled="jumping"
      @click="selectResult(activeIndex - 1)"
      ><ArrowUp
    /></el-button>
    <el-button text @click="visible = true"
      >{{ activeIndex + 1 }} / {{ results.length }}</el-button
    >
    <el-button
      text
      aria-label="下一个搜索结果"
      :disabled="jumping"
      @click="selectResult(activeIndex + 1)"
      ><ArrowDown
    /></el-button>
    <el-button text aria-label="退出搜索导航" @click="closeNavigation"
      ><Close
    /></el-button>
  </div>
</template>

<script setup lang="ts">
import { ArrowUp, ArrowDown, Close } from '@element-plus/icons-vue'
import API from '@api'
import type { BookChapter } from '@/book'
import settings from '@/config/themeConfig'
import {
  SEARCH_RESULT_LIMIT,
  orderedSearchChapters,
} from '@/utils/contentSearch'
import type {
  ContentSearchHit,
  ReadingSearchAnchor,
  SearchScope,
} from '@/utils/contentSearch'
import { searchDocumentText } from '@/utils/contentSearchDom'
import { createContentSearchWorker } from '@/utils/contentSearchWorker'

const visible = defineModel<boolean>({ default: false })
const props = defineProps<{
  bookUrl: string
  chapters: BookChapter[]
  anchor: ReadingSearchAnchor | null
  jumping: boolean
}>()
const emit = defineEmits<{ jump: [hit: ContentSearchHit]; clear: [] }>()
const store = useBookStore()
const isNight = computed(() => store.isNight)
const panelStyle = computed(() => ({
  background: settings.themes[store.theme].popup,
  color: isNight.value ? '#d6d6d6' : '#303133',
}))
const query = ref('')
const scope = ref<SearchScope>('all')
const regex = ref(false)
// Web reading already applies purification; search the visible text by default.
const replace = ref(true)
try {
  const saved = JSON.parse(localStorage.getItem('contentSearchOptions') || '{}')
  if (['all', 'down', 'up'].includes(saved.scope)) scope.value = saved.scope
  regex.value = saved.regex === true
  replace.value = saved.replace !== false
} catch {
  /* Optional preferences must not prevent reading. */
}
const input = ref<{ focus: () => void }>()
const resultList = ref<HTMLElement>()
const results = shallowRef<ContentSearchHit[]>([])
const activeIndex = ref(-1)
const running = ref(false)
const hasSearched = ref(false)
const stopped = ref(false)
const limited = ref(false)
const scanned = ref(0)
const total = ref(0)
const uncached = ref(0)
const failed = ref(0)
const error = ref('')
const pageSize = 40
const page = ref(1)
const pageStart = computed(() => (page.value - 1) * pageSize)
const pageResults = computed(() =>
  results.value.slice(pageStart.value, pageStart.value + pageSize),
)
const statusText = computed(() => {
  if (!hasSearched.value) return '输入关键词开始搜索'
  const state = running.value
    ? '搜索中'
    : stopped.value
      ? '已停止'
      : error.value
        ? '搜索中断'
        : limited.value
          ? '已达上限'
          : '搜索完成'
  return `${state} · ${results.value.length} 处 · ${scanned.value}/${total.value} 章${uncached.value ? ` · ${uncached.value} 章未缓存` : ''}`
})
let generation = 0
let abort: AbortController | undefined
let worker: ReturnType<typeof createContentSearchWorker> | undefined

function stopSearch() {
  generation++
  abort?.abort()
  abort = undefined
  worker?.stop()
  worker = undefined
  if (running.value) stopped.value = true
  running.value = false
}
function restartSearch() {
  if (hasSearched.value && query.value.trim()) void startSearch()
}
async function startSearch() {
  const keyword = query.value.trim()
  if (!keyword) return
  stopSearch()
  emit('clear')
  activeIndex.value = -1
  const run = generation
  const options = {
    scope: scope.value,
    regex: regex.value,
    replace: replace.value,
  }
  try {
    localStorage.setItem('contentSearchOptions', JSON.stringify(options))
  } catch {
    /* Storage may be disabled. */
  }
  const anchor = props.anchor
  const bookUrl = props.bookUrl
  const controller = new AbortController()
  abort = controller
  results.value = []
  page.value = 1
  resultList.value?.scrollTo(0, 0)
  error.value = ''
  limited.value = stopped.value = false
  scanned.value = uncached.value = failed.value = total.value = 0
  running.value = hasSearched.value = true
  let searchWorker: ReturnType<typeof createContentSearchWorker> | undefined
  try {
    if (options.scope !== 'all' && !anchor)
      throw new Error('无法取得阅读位置，请重新打开章节或选择全书搜索')
    const chapters = orderedSearchChapters(
      props.chapters,
      options.scope,
      anchor?.chapterIndex ?? -1,
    )
    total.value = chapters.length
    searchWorker = createContentSearchWorker()
    worker = searchWorker
    // Validate syntax before asking the phone for any chapter.
    await searchWorker.search({
      text: '',
      query: keyword,
      regex: options.regex,
    })
    for (let start = 0; start < chapters.length; start += 4) {
      if (run !== generation) return
      const batch = chapters.slice(start, start + 4)
      const response = await API.getBookContentForSearch(
        bookUrl,
        batch.map(chapter => chapter.index),
        options.replace,
        controller.signal,
      )
      if (run !== generation) return
      if (!response.data.isSuccess)
        throw new Error(response.data.errorMsg || '搜索正文读取失败')
      for (const chapter of batch) {
        if (run !== generation) return
        const item = response.data.data.find(
          item => item.index === chapter.index,
        )
        scanned.value++
        if (!item || item.error) failed.value++
        else if (typeof item.content !== 'string') uncached.value++
        if (!item || item.error || typeof item.content !== 'string') {
          if (options.scope !== 'all' && chapter.index === anchor?.chapterIndex)
            throw new Error('当前章节未缓存或读取失败，无法从当前位置搜索')
          continue
        }
        const text = await searchDocumentText(
          chapter.title,
          item.content,
          controller.signal,
        )
        if (run !== generation || controller.signal.aborted) return
        const found = await searchWorker.search({
          text,
          query: keyword,
          regex: options.regex,
          scope: options.scope,
          anchor: chapter.index === anchor?.chapterIndex ? anchor : undefined,
          limit: SEARCH_RESULT_LIMIT - results.value.length,
        })
        if (run !== generation) return
        results.value = [
          ...results.value,
          ...found.matches.map(hit => ({
            ...hit,
            chapterIndex: chapter.index,
            chapterTitle: chapter.title,
          })),
        ]
        if (found.truncated || results.value.length >= SEARCH_RESULT_LIMIT) {
          limited.value = true
          return
        }
      }
    }
  } catch (reason) {
    if (run === generation && !controller.signal.aborted)
      error.value =
        reason instanceof Error ? reason.message : '搜索失败，请检查连接后重试'
  } finally {
    searchWorker?.stop()
    if (run === generation) {
      running.value = false
      worker = undefined
      abort = undefined
    }
  }
}
function selectResult(index: number) {
  if (props.jumping || !results.value.length) return
  stopSearch()
  activeIndex.value = (index + results.value.length) % results.value.length
  page.value = Math.floor(activeIndex.value / pageSize) + 1
  visible.value = false
  emit('jump', results.value[activeIndex.value])
}
function closeNavigation() {
  activeIndex.value = -1
  emit('clear')
}
watch(visible, async value => {
  if (!value) stopSearch()
  else {
    await nextTick()
    input.value?.focus()
  }
})
watch(
  () => props.bookUrl,
  () => {
    stopSearch()
    results.value = []
    activeIndex.value = -1
    hasSearched.value = false
    emit('clear')
  },
)
onBeforeUnmount(stopSearch)
</script>

<style lang="scss" scoped>
.search-form,
.search-status,
.search-switches,
.search-options {
  display: flex;
  align-items: center;
  gap: 10px;
}
.search-form {
  margin-bottom: 14px;
}
.search-options {
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 4px 10px;
}
.search-switches {
  gap: 14px;
  :deep(.el-checkbox) {
    margin-right: 0;
  }
}
.search-status {
  min-height: 34px;
  margin-top: 8px;
  justify-content: space-between;
  font-size: 13px;
}
.search-hint {
  margin: 3px 0 12px;
  opacity: 0.65;
  font-size: 12px;
  line-height: 1.6;
}
.search-warning {
  color: #b36b00;
  font-size: 13px;
  line-height: 1.6;
}
.search-results {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  margin: 8px -8px;
  padding: 0 8px;
}
.search-empty {
  text-align: center;
  padding: 40px 0;
  opacity: 0.6;
}
.search-result {
  display: block;
  width: 100%;
  text-align: left;
  color: inherit;
  font: inherit;
  background: transparent;
  border: 0;
  border-bottom: 1px solid #8883;
  padding: 14px 8px;
  cursor: pointer;
  border-radius: 6px;
}
.search-result:hover,
.search-result.selected {
  background: #8882;
}
.search-result:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: -2px;
}
.search-result-title {
  display: block;
  font-size: 14px;
  font-weight: 600;
  margin-bottom: 7px;
}
.search-excerpt {
  font-size: 14px;
  line-height: 1.8;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}
mark {
  color: #523500;
  background: #ffdc7a;
  border-radius: 3px;
  padding: 1px 2px;
}
.search-navigation {
  position: fixed;
  bottom: max(18px, env(safe-area-inset-bottom));
  left: calc((100% - var(--dsh-sidebar-width, 0px)) / 2);
  transform: translateX(-50%);
  display: flex;
  gap: 2px;
  padding: 5px;
  border: 1px solid #8884;
  border-radius: 24px;
  box-shadow: 0 4px 20px #0002;
  z-index: 120;
  white-space: nowrap;
  max-width: calc(100vw - var(--dsh-sidebar-width, 0px) - 20px);
}
.search-navigation :deep(.el-button) {
  margin: 0;
  padding: 8px;
  min-width: 32px;
  color: inherit;
}
.search-navigation svg {
  width: 17px;
  height: 17px;
}
:global(.content-search-panel .el-drawer__body) {
  display: flex;
  flex-direction: column;
  padding: 0 18px 18px;
  min-height: 0;
  overflow: hidden;
}
:global(.content-search-panel .el-drawer__header) {
  margin-bottom: 16px;
  color: inherit;
}
:global(.content-search-panel.search-night),
.search-navigation.search-night {
  background: #202020 !important;
  --el-text-color-primary: #d6d6d6;
  --el-text-color-regular: #c7c7c7;
  --el-fill-color-blank: #282828;
  --el-border-color: #505050;
  --el-color-primary-light-9: #303d4c;
  --el-fill-color-light: #353535;
}
</style>

<template>
  <div
    class="chapter-wrapper"
    :style="bodyTheme"
    :class="{ night: isNight, day: !isNight, 'chapter-compact': miniInterface }"
    @click="showToolBar = !showToolBar"
  >
    <div class="tool-bar" :style="leftBarTheme">
      <div class="tools">
        <el-popover
          placement="right"
          :width="popupWidth"
          trigger="click"
          :show-arrow="false"
          v-model:visible="popCataVisible"
          popper-class="pop-cata"
        >
          <PopCatalog @getContent="getContent" class="popup" />
          <template #reference>
            <div class="tool-icon" :class="{ 'no-point': false }">
              <div class="iconfont">&#58905;</div>
              <div class="icon-text">目录</div>
            </div>
          </template>
        </el-popover>
        <el-popover
          placement="right"
          :width="popupWidth"
          trigger="click"
          :show-arrow="false"
          v-model:visible="readSettingsVisible"
          popper-class="pop-setting"
        >
          <read-settings class="popup" />
          <template #reference>
            <div class="tool-icon" :class="{ 'no-point': noPoint }">
              <div class="iconfont">&#58971;</div>
              <div class="icon-text">设置</div>
            </div>
          </template>
        </el-popover>
        <button
          type="button"
          v-if="readerKind === 'text'"
          class="tool-icon search-tool"
          :class="{ 'no-point': noPoint }"
          aria-label="搜索正文"
          title="搜索正文 (Ctrl+F)"
          @click.stop="openContentSearch"
        >
          <Search aria-hidden="true" />
          <span class="icon-text">搜索</span>
        </button>
        <button v-if="readerKind === 'text'" type="button" class="tool-icon search-tool" aria-label="本书笔记" :disabled="noPoint" @click.stop="openNotebook">
          <Notebook aria-hidden="true" /><span class="icon-text">笔记</span>
        </button>
        <button v-if="readerKind === 'text'" type="button" class="tool-icon search-tool edit-tool" :aria-label="editMode ? '完成编辑' : '编辑正文'" :title="editMode ? '完成编辑（Ctrl+Z 可撤销）' : '编辑正文'" :disabled="noPoint || editStatus === 'loading'" @click.stop="toggleChapterEdit">
          <span class="edit-glyph" aria-hidden="true">{{ editMode ? '✓' : '✎' }}</span><span class="icon-text">{{ editMode ? '完成' : '编辑' }}</span>
        </button>
        <button
          type="button"
          class="tool-icon search-tool"
          :aria-label="`返回${returnLabel}`"
          :title="`返回${returnLabel}`"
          @click.stop="returnToLibrary"
        >
          <div class="iconfont">&#58892;</div>
          <span class="icon-text">{{ returnLabel }}</span>
        </button>
        <div class="tool-icon" :class="{ 'no-point': noPoint }" @click="toTop">
          <div class="iconfont">&#58914;</div>
          <div class="icon-text">顶部</div>
        </div>
        <div
          class="tool-icon"
          :class="{ 'no-point': noPoint }"
          @click="toBottom"
        >
          <div class="iconfont">&#58915;</div>
          <div class="icon-text">底部</div>
        </div>
      </div>
    </div>
    <div class="read-bar" :style="rightBarTheme">
      <div class="tools">
        <div
          class="tool-icon"
          :class="{ 'no-point': noPoint }"
          @click="toPreChapter"
        >
          <div class="iconfont">&#58920;</div>
          <span v-if="miniInterface">上一章</span>
        </div>
        <div
          class="tool-icon"
          :class="{ 'no-point': noPoint }"
          @click="toNextChapter"
        >
          <span v-if="miniInterface">下一章</span>
          <div class="iconfont">&#58913;</div>
        </div>
      </div>
    </div>
    <div class="chapter-bar"></div>
    <div v-if="editMode" class="chapter-edit-status" :class="`edit-status-${editStatus}`" role="status" aria-live="polite" @click.stop>
      <span class="edit-status-dot" aria-hidden="true"></span>
      <span>{{ editStatus === 'loading' ? '正在载入原文…' : editStatus === 'reconnecting' ? '正在检查同步状态…' : editStatus === 'saving' ? '正在同步到手机…' : editStatus === 'error' ? editError : editStatus === 'saved' ? '已同步到手机' : '编辑中 · 自动保存已开启' }}</span>
      <button v-if="editStatus === 'error' && editConflict" type="button" @click="confirmEditConflict">覆盖手机正文</button>
      <button v-else-if="editStatus === 'error' && editText.trim() && editText.length <= 2_000_000" type="button" @click="retryChapterEdit">重新同步</button>
    </div>
    <div class="chapter" ref="content" data-dsh-reader :style="chapterTheme">
      <div class="content">
        <div class="top-bar" ref="top"></div>
        <div
          v-for="data in chapterData"
          :key="data.index"
          :data-chapter-index="data.index"
        >
          <h1 v-if="data.isVolume && data.kind !== 'text'" class="media-volume-title">{{ data.title }}</h1>
          <manga-chapter v-else-if="showContent && data.kind === 'manga'"
            ref="chapterRef" :title="data.title" :images="data.images || []"
            :book-url="store.readingBook.bookUrl" :start-position="data.startPosition || 0"
            :active="chapterIndex === data.index" @progress="position => onMangaProgress(data.index, position)" />
          <video-chapter v-else-if="showContent && data.kind === 'video' && data.video"
            ref="chapterRef" :title="data.title" :media="data.video" :start-position="data.startPosition || 0"
            @progress="(position, immediate) => onMediaProgress(data.index, position, immediate)"
            @retry="getContent(data.index, true, chapterPos)" @next="toNextChapter"
            @catalog="popCataVisible = true" />
          <audio-chapter v-else-if="showContent && data.kind === 'audio' && data.audio"
            ref="chapterRef" :title="data.title" :media="data.audio" :start-position="data.startPosition || 0"
            :autoplay="data.autoplay || false" @progress="(position, immediate) => onMediaProgress(data.index, position, immediate)"
            @retry="getContent(data.index, true, chapterPos)" @next="continueAudio" @previous="toPreChapter"
            @catalog="popCataVisible = true" />
          <div v-else-if="showContent && editMode && editChapterIndex === data.index" class="chapter-inline-editor" @click.stop>
            <div class="chapter-edit-title">{{ data.title }}</div>
            <textarea
              :ref="setEditTextarea"
              class="chapter-edit-textarea"
              :value="editText"
              :style="{ fontFamily, fontSize }"
              aria-label="编辑章节正文，内容会自动保存并同步到手机"
              spellcheck="false"
              @input="onChapterEditInput"
            />
          </div>
          <chapter-content
            v-else-if="showContent"
            ref="chapterRef"
            :contents="data.content"
            :title="data.title"
            :spacing="store.config.spacing"
            :fontSize="fontSize"
            :fontFamily="fontFamily"
            :chapterIndex="data.sourceIndex"
            :reviews="data.reviews"
            @open-review="openReview"
            @open-legacy-review="openLegacyReview"
          />
        </div>
        <div class="loading" ref="loading"></div>
        <div class="bottom-bar" ref="bottom"></div>
      </div>
    </div>
    <ContentSearchPanel
      v-model="searchVisible"
      :book-url="store.readingBook.bookUrl"
      :chapters="catalog"
      :anchor="searchAnchor"
      :jumping="searchJumping"
      @jump="jumpToSearchResult"
      @clear="clearContentSearchHighlight"
    />
    <el-drawer v-model="notebookVisible" title="本书笔记" size="min(480px, 100vw)" append-to-body destroy-on-close class="notebook-drawer" :class="{ 'notebook-drawer-night': isNight, 'notebook-drawer-editing': notebookMode !== 'list' }" :style="notebookViewport" :before-close="closeNotebook" @closed="notebookClosed" @click.stop @keydown.stop @keyup.stop>
      <template #header="{ titleId, titleClass }">
        <div class="notebook-drawer-heading"><button v-if="notebookMode !== 'list'" type="button" aria-label="返回笔记列表" title="返回笔记列表" @click="notebookPanel?.backToList()">←</button><h2 :id="titleId" :class="titleClass">{{ notebookMode === 'list' ? '本书笔记' : notebookMode === 'edit' ? '编辑笔记' : '记笔记' }}</h2></div>
      </template>
      <div v-if="notebookMode === 'list'" class="notebook-drawer-tools"><el-button @click="newPositionNote">当前位置记笔记</el-button><router-link to="/notebook">全部笔记 →</router-link></div>
      <NotebookPanel ref="notebookPanel" embedded :book-url="store.readingBook.bookUrl" :seed="notebookSeed" @mode-change="notebookMode = $event" @jump="jumpNotebookNote" />
    </el-drawer>
    <ReviewDialog v-model="reviewVisible" :target="selectedReview" />
    <LegacyReviewDialog
      v-model="legacyReviewVisible"
      :page-url="legacyReviewPageUrl"
      :session-id="legacyReviewSessionId"
      :session-nonce="legacyReviewSessionNonce"
      :kind="legacyReviewKind"
    />
  </div>
</template>

<script setup lang="ts">
import { readerReturnPath } from '@/utils/sourceSearch'
import MangaChapter from '@/components/MangaChapter.vue'
import VideoChapter from '@/components/VideoChapter.vue'
import AudioChapter from '@/components/AudioChapter.vue'
import type { ReaderChapter } from '@/utils/readerMedia'
import jump from '@/plugins/jump'
import settings from '@/config/themeConfig'
import API from '@api'
import { useLoading } from '@/hooks/loading'
import { useThrottleFn } from '@vueuse/shared'
import { isNullOrBlank } from '@/utils/utils'
import { trimChapterWindowBeforeAppend } from '@/utils/chapterWindow'
import ReviewDialog from '@/components/ReviewDialog.vue'
import LegacyReviewDialog from '@/components/LegacyReviewDialog.vue'
import type { LegacyReviewClick } from '@/utils/reviewClick'
import type { ParagraphReview, ReviewTarget } from '@/book'
import { ElLoading } from 'element-plus'
import { Search, Notebook } from '@element-plus/icons-vue'
import ContentSearchPanel from '@/components/ContentSearchPanel.vue'
import { captureReadingSearchAnchor, clearContentSearchHighlight, revealContentSearchHit } from '@/utils/contentSearchDom'
import type { ContentSearchHit, ReadingSearchAnchor } from '@/utils/contentSearch'
import { createDshContentRefresh } from '@/utils/dshWeb'
import NotebookPanel from '@/components/NotebookPanel.vue'
import { useNotebookViewport } from '@/utils/useNotebookViewport'
import type { NotebookSeed, NotebookNote } from '@/notebook'
import { revealNotebookNote } from '@/utils/notebookDom'
import { captureDshReaderSnapshot } from '@/utils/dshSnapshot'

const content = ref<HTMLElement>()
// loading spinner
const { loadingWrapper } = useLoading(content, '正在获取信息')
const store = useBookStore()

const {
  catalog,
  popCataVisible,
  readSettingsVisible,
  miniInterface,
  showContent,
  bookProgress,
  theme,
  isNight,
} = storeToRefs(store)

const chapterPos = computed({
  get: () => store.readingBook.chapterPos,
  set: value => (store.readingBook.chapterPos = value),
})
const chapterIndex = computed({
  get: () => store.readingBook.chapterIndex,
  set: value => (store.readingBook.chapterIndex = value),
})
const isSeachBook = computed({
  get: () => store.readingBook.isSeachBook,
  set: value => (store.readingBook.isSeachBook = value),
})

// 当前阅读书籍readingBook持久化
watch(
  () => store.readingBook,
  book => {
    // 保存localStorage
    // localStorage.setItem(book.bookUrl, JSON.stringify(book));
    // 最近阅读
    localStorage.setItem('readingRecent', JSON.stringify(book))
    //保存 sessionStorage
    sessionStorage.setItem('chapterIndex', book.chapterIndex.toString())
    sessionStorage.setItem('chapterPos', book.chapterPos.toString())
  },
  { deep: 1 },
)

// 无限滚动
const readerKind = ref<ReaderChapter['kind']>('text')
const audioAutoplay = ref(false)
const infiniteLoading = computed(() => store.config.infiniteLoading && !['video', 'audio'].includes(readerKind.value))
const chapterLoading = ref(false)
let contentGeneration = 0
let scrollObserver: IntersectionObserver | null
const loading = ref()
watchEffect(() => {
  if (!infiniteLoading.value) {
    scrollObserver?.disconnect()
  } else if (loading.value) {
    scrollObserver?.observe(loading.value)
  }
})
const loadMore = () => {
  if (editMode.value) return
  if (['video', 'audio'].includes(readerKind.value)) return
  const lastChapter = chapterData.value[chapterData.value.length - 1]
  if (lastChapter === undefined) return
  const index = lastChapter.index
  if (catalog.value.length - 1 > index) {
    getContent(index + 1, false)
    store.saveBookProgress() // 保存的是上一章的进度，不是预载的本章进度
  }
}
// IntersectionObserver回调 底部加载
const onReachBottom = (entries: IntersectionObserverEntry[]) => {
  if (chapterLoading.value) return
  for (const { isIntersecting } of entries) {
    if (!isIntersecting) return
    loadMore()
  }
}

// 字体
const fontFamily = computed(() => {
  if (store.config.font >= 0) {
    return settings.fonts[store.config.font]
  }
  return store.config.customFontName
})
const fontSize = computed(() => {
  return store.config.fontSize + 'px'
})

// 主题部分
const bodyColor = computed(() => settings.themes[theme.value].body)
const chapterColor = computed(() => settings.themes[theme.value].content)
const popupColor = computed(() => settings.themes[theme.value].popup)

const availableWidth = ref(window.innerWidth)
const effectiveReadWidth = computed(() => Math.min(store.config.readWidth, availableWidth.value - 136))
const readWidth = computed(() => miniInterface.value
  ? availableWidth.value + 'px'
  : effectiveReadWidth.value - 130 + 'px')
const popupWidth = computed(() => {
  if (!miniInterface.value) {
    return effectiveReadWidth.value - 33
  } else {
    return availableWidth.value - 33
  }
})
const bodyTheme = computed(() => {
  return {
    background: bodyColor.value,
  }
})
const chapterTheme = computed(() => {
  return {
    background: chapterColor.value,
    width: readWidth.value,
  }
})
const showToolBar = ref(false)
const leftBarTheme = computed(() => {
  return {
    background: popupColor.value,
    marginLeft: miniInterface.value
      ? 0
      : -(effectiveReadWidth.value / 2 + 68) + 'px',
    display: miniInterface.value && !showToolBar.value ? 'none' : 'block',
  }
})
const rightBarTheme = computed(() => {
  return {
    background: popupColor.value,
    marginRight: miniInterface.value
      ? 0
      : -(effectiveReadWidth.value / 2 + 52) + 'px',
    display: miniInterface.value && !showToolBar.value ? 'none' : 'block',
  }
})

/**
 * pc移动端判断 最大阅读宽度修正
 * 阅读宽度最小为640px 加上工具栏 68px 52px 取较大值 为 776px
 */
let layoutObserver: ResizeObserver | undefined
const onResize = () => {
  availableWidth.value = content.value?.closest('.web-main')?.getBoundingClientRect().width || window.innerWidth
  store.setMiniInterface(availableWidth.value < 776)
  checkPageWidth(store.config.readWidth)
  if (editMode.value) void nextTick(resizeEditTextarea)
}
/** 仅纠正无效配置；侧栏改变可用宽度时保留用户的阅读宽度偏好。 */
const checkPageWidth = (readWidth: number) => {
  if (store.miniInterface) return
  if (readWidth < 640) store.config.readWidth = 640
}
watch(
  () => store.config.readWidth,
  width => checkPageWidth(width),
)
// 顶部底部跳转
const top = ref()
const bottom = ref()
const toTop = () => {
  jump(top.value)
}
const toBottom = () => {
  jump(bottom.value)
}

// Store the origin on this history entry so refreshes retain it without stale global state.
const router = useRouter()
const returnPath = readerReturnPath(router.options.history.state.readingReturnTo)
const returnLabel = returnPath.startsWith('/sourceSearch?') ? '搜索结果' : returnPath === '/explore' ? '发现' : returnPath === '/notebook' ? '笔记本' : '书架'
const returnToLibrary = () => {
  if (router.options.history.state.back === returnPath) router.back()
  else void router.replace(returnPath)
}

// 获取章节内容
type ChapterData = {
  index: number
  sourceIndex: number
  content: string[]
  title: string
  reviews: Record<number, ParagraphReview>
  kind?: ReaderChapter['kind']
  images?: string[]
  video?: ReaderChapter['video']
  audio?: ReaderChapter['audio']
  isVolume?: boolean
  startPosition?: number
  autoplay?: boolean
}
const chapterData = ref<ChapterData[]>([])

type DshReaderCommand = { id: string; type: string; action?: string; index?: number; position?: number; minute?: number; rate?: number; maxWidth?: number; payload?: string }
let webSpeechSegments: string[] = []
let webSpeechIndex = 0
let webSpeechRate = 1
let webSpeechTimer: number | undefined
const speakWebSegment = () => {
  if (webSpeechIndex < 0 || webSpeechIndex >= webSpeechSegments.length || !('speechSynthesis' in window)) return
  const utterance = new SpeechSynthesisUtterance(webSpeechSegments[webSpeechIndex])
  utterance.rate = webSpeechRate
  utterance.onend = () => { webSpeechIndex++; speakWebSegment() }
  window.speechSynthesis.speak(utterance)
}
const onDshReaderCommand = (event: Event) => {
  const command = (event as CustomEvent<DshReaderCommand>).detail
  if (!command?.id) return
  const finish = (success: boolean, message: string, value?: string) => window.dispatchEvent(new CustomEvent('legado:dsh-command-result', { detail: { id: command.id, success, message, value } }))
  void (async () => {
    try {
      if (command.type === 'navigate') {
        const action = command.action || 'status'
        if (action === 'status') {
          const current = catalog.value.find(item => item.index === store.readingBook.chapterIndex)
          return finish(true, '已读取网页阅读状态', JSON.stringify({ bookUrl: store.readingBook.bookUrl, name: store.readingBook.name, chapterIndex: current?.index, chapterTitle: current?.title, position: store.readingBook.chapterPos }))
        }
        const currentIndex = catalog.value.findIndex(item => item.index === store.readingBook.chapterIndex)
        const targetSourceIndex = action === 'next' ? catalog.value[currentIndex + 1]?.index : action === 'prev' ? catalog.value[Math.max(0, currentIndex - 1)]?.index : command.index
        const target = catalog.value.findIndex(item => item.index === targetSourceIndex)
        if (target < 0) return finish(false, '目标章节不在网页目录中')
        await getContent(target, true, Math.max(0, command.position || 0))
        return finish(true, `网页阅读页已跳到 [${targetSourceIndex}]`)
      }
      if (command.type === 'readAloud') {
        const action = command.action || 'status'
        if (action === 'status') return finish(true, '已读取网页朗读状态', JSON.stringify({ supported: 'speechSynthesis' in window, speaking: window.speechSynthesis?.speaking, paused: window.speechSynthesis?.paused, segment: webSpeechIndex + 1, totalSegments: webSpeechSegments.length }))
        if (action === 'start') {
          if (!('speechSynthesis' in window)) return finish(false, '当前浏览器不支持语音合成')
          if (readerKind.value !== 'text') return finish(false, '网页朗读目前仅支持文字章节')
          const current = chapterData.value.find(item => item.sourceIndex === store.readingBook.chapterIndex)
          if (!current) return finish(false, '当前章节正文尚未载入')
          webSpeechSegments = current.content.join('\n').split(/\n+/).map(text => text.trim()).filter(Boolean)
          if (!webSpeechSegments.length) return finish(false, '当前章节没有可朗读的文字')
          webSpeechIndex = 0
          window.speechSynthesis.cancel()
          speakWebSegment()
          return finish(true, `网页朗读已开始，共 ${webSpeechSegments.length} 段`)
        }
        if (action === 'pause') { window.speechSynthesis?.pause(); return finish(true, '网页朗读已暂停') }
        if (action === 'resume') { window.speechSynthesis?.resume(); return finish(true, '网页朗读已继续') }
        if (action === 'stop') { window.speechSynthesis?.cancel(); window.clearTimeout(webSpeechTimer); webSpeechSegments = []; webSpeechIndex = 0; return finish(true, '网页朗读已停止') }
        if (action === 'next_paragraph' || action === 'prev_paragraph') {
          if (!webSpeechSegments.length) return finish(false, '网页朗读尚未开始')
          webSpeechIndex = Math.max(0, Math.min(webSpeechSegments.length - 1, webSpeechIndex + (action === 'next_paragraph' ? 1 : -1)))
          window.speechSynthesis.cancel(); speakWebSegment()
          return finish(true, action === 'next_paragraph' ? '已跳到下一段' : '已跳到上一段')
        }
        if (action === 'next_chapter' || action === 'prev_chapter') {
          window.speechSynthesis?.cancel()
          const currentIndex = catalog.value.findIndex(item => item.index === store.readingBook.chapterIndex)
          const target = action === 'next_chapter' ? currentIndex + 1 : currentIndex - 1
          if (target < 0 || target >= catalog.value.length) return finish(false, '已到目录边界')
          await getContent(target, true, 0)
          const current = chapterData.value.find(item => item.sourceIndex === store.readingBook.chapterIndex)
          webSpeechSegments = current?.content.join('\n').split(/\n+/).map(text => text.trim()).filter(Boolean) || []
          webSpeechIndex = 0; speakWebSegment()
          return finish(true, '已翻章并继续网页朗读')
        }
        if (action === 'speed') { webSpeechRate = Math.max(0.3, Math.min(4, (command.rate || 5) / 5)); return finish(true, `网页朗读语速已设为 ${webSpeechRate}`) }
        if (action === 'timer') {
          window.clearTimeout(webSpeechTimer)
          if ((command.minute || 0) > 0) webSpeechTimer = window.setTimeout(() => window.speechSynthesis?.cancel(), command.minute! * 60_000)
          return finish(true, command.minute ? `已设置 ${command.minute} 分钟后停止网页朗读` : '已取消定时停止')
        }
        return finish(false, `网页朗读不支持操作：${action}`)
      }
      if (command.type === 'readConfig') {
        if ((command.action || 'get') === 'get') return finish(true, '已读取网页阅读配置', JSON.stringify({ platform: 'web', ...store.config, note: '此处显示的是网页阅读设置；手机原生专属项不适用于 Web。' }))
        if (command.action !== 'set') return finish(false, 'action 只能是 get / set')
        const input = JSON.parse(command.payload || '{}') as Record<string, unknown>
        const next = { ...store.config, spacing: { ...store.config.spacing } }
        const unsupported: string[] = []
        const number = (key: string, value: unknown, min: number, max: number) => {
          if (typeof value !== 'number' || !Number.isFinite(value) || value < min || value > max) throw new Error(`${key} 范围无效（${min}~${max}）`)
          return value
        }
        for (const [key, value] of Object.entries(input)) {
          if (key === 'theme') next.theme = number(key, value, 0, 6)
          else if (key === 'font') next.font = number(key, value, 0, 100)
          else if (key === 'fontSize' || key === 'textSize') next.fontSize = number(key, value, 10, 48)
          else if (key === 'readWidth') next.readWidth = number(key, value, 240, 2000)
          else if (key === 'infiniteLoading') {
            if (typeof value !== 'boolean') throw new Error('infiniteLoading 必须是布尔值')
            next.infiniteLoading = value
          } else if (key === 'customFontName' || key === 'textFont') {
            if (typeof value !== 'string' || value.length > 128) throw new Error(`${key} 必须是 128 字以内的字体名`)
            next.customFontName = value
          } else if (key === 'jumpDuration') next.jumpDuration = number(key, value, 0, 5000)
          else if (key === 'nightMode') {
            if (typeof value !== 'boolean') throw new Error('nightMode 必须是布尔值')
            next.theme = value ? 6 : 0
          } else if (key === 'paragraphSpacing' || key === 'letterSpacing') {
            const target = key === 'paragraphSpacing' ? 'paragraph' : 'letter'
            next.spacing[target] = number(key, value, target === 'paragraph' ? 0 : -0.1, target === 'paragraph' ? 4 : 0.5)
          } else if (key === 'spacing' && value && typeof value === 'object' && !Array.isArray(value)) {
            const spacing = value as Record<string, unknown>
            for (const [name, bounds] of Object.entries({ paragraph: [0, 4], line: [-0.9, 3], letter: [-0.1, 0.5] })) {
              if (name in spacing) next.spacing[name as keyof typeof next.spacing] = number(`spacing.${name}`, spacing[name], bounds[0], bounds[1])
            }
            const unknownSpacing = Object.keys(spacing).filter(name => !['paragraph', 'line', 'letter'].includes(name))
            unsupported.push(...unknownSpacing.map(name => `spacing.${name}`))
          } else unsupported.push(key)
        }
        if (unsupported.length) return finish(false, `网页阅读配置不支持这些原生专属字段：${unsupported.join(', ')}`)
        store.setConfig(next)
        await API.saveReadConfig(next)
        return finish(true, `网页阅读配置已保存：${Object.keys(input).join(', ')}`, JSON.stringify(next))
      }
      if (command.type === 'view') {
        const root = content.value
        if (!root) return finish(false, '网页阅读区域尚未挂载')
        const rect = root.getBoundingClientRect()
        const style = getComputedStyle(root)
        if (command.action === 'render') {
          const image = await captureDshReaderSnapshot(root, command.maxWidth ?? 480)
          const metrics = { width: Math.round(rect.width), height: Math.round(rect.height), scrollTop: Math.round(root.scrollTop), scrollHeight: root.scrollHeight, fontSize: style.fontSize, lineHeight: style.lineHeight }
          return finish(true, '已截取网页阅读区域当前可见画面（' + image.width + '×' + image.height + ' PNG）', JSON.stringify({ ...image, metrics }))
        }
        const result = { width: Math.round(rect.width), height: Math.round(rect.height), scrollTop: Math.round(root.scrollTop), scrollHeight: root.scrollHeight, fontSize: style.fontSize, lineHeight: style.lineHeight, text: root.innerText.slice(0, 12000) }
        return finish(true, '已读取网页阅读区度量', JSON.stringify(result))
      }
      finish(false, `网页阅读器不支持命令：${command.type}`)
    } catch (error) {
      finish(false, error instanceof Error ? error.message : String(error))
    }
  })()
}
window.addEventListener('legado:dsh-command', onDshReaderCommand)

type ChapterEditStatus = 'idle' | 'loading' | 'reconnecting' | 'pending' | 'saving' | 'saved' | 'error'
const editMode = ref(false)
let previousScrollAnchorStyle: { value: string; priority: string } | null = null
const restoreReaderScrollAnchor = () => {
  if (!previousScrollAnchorStyle) return
  const { value, priority } = previousScrollAnchorStyle
  if (value) document.documentElement.style.setProperty('overflow-anchor', value, priority)
  else document.documentElement.style.removeProperty('overflow-anchor')
  previousScrollAnchorStyle = null
}
watch(editMode, editing => {
  const rootStyle = document.documentElement.style
  if (editing) {
    previousScrollAnchorStyle ??= {
      value: rootStyle.getPropertyValue('overflow-anchor'),
      priority: rootStyle.getPropertyPriority('overflow-anchor'),
    }
    rootStyle.setProperty('overflow-anchor', 'none')
  } else {
    restoreReaderScrollAnchor()
  }
}, { flush: 'sync' })
const editStatus = ref<ChapterEditStatus>('idle')
const editError = ref('')
const editText = ref('')
const editTextarea = ref<HTMLTextAreaElement>()
const resizeEditTextarea = (textarea = editTextarea.value) => {
  if (!textarea) return
  const minHeight = Math.max(420, Math.floor(window.innerHeight * 0.6))
  const currentHeight = textarea.getBoundingClientRect().height
  // Only grow while editing: shrinking on every delete causes browser scroll
  // anchoring to pull the page around under the user's caret.
  const nextHeight = Math.max(textarea.scrollHeight, minHeight, currentHeight)
  if (nextHeight > currentHeight + 1) {
    textarea.style.height = `${nextHeight}px`
  }
}
// This editor is rendered inside a v-for. A string ref there becomes an array;
// a callback ref keeps the focused element as a single textarea instead.
const setEditTextarea = (element: unknown) => {
  editTextarea.value = element instanceof HTMLTextAreaElement ? element : undefined
  if (editTextarea.value) resizeEditTextarea(editTextarea.value)
}
watch([fontFamily, fontSize], () => {
  if (editMode.value) void nextTick(resizeEditTextarea)
})
const editSessionId = ref('')
const editChapterIndex = ref<number | null>(null)
const editSourceIndex = ref<number | null>(null)
const editBaseline = ref('')
const editSessionStartContent = ref('')
let editBaselineHash = ''
const editConflict = ref(false)
type CompletedChapterEditUndo = { sourceIndex: number; chapterIndex: number; before: string; afterHash: string }
let completedEditUndoMemory: CompletedChapterEditUndo[] | null = null
let completedEditUndoInFlight = false
let editRevision = 0
let savedEditRevision = 0
let editSavePromise: Promise<boolean> | null = null
let editSaveTimer: number | undefined
let editDraftTimer: number | undefined

const editDraftKey = (sourceIndex = editSourceIndex.value) => sourceIndex === null
  ? ''
  : 'legado:reader-edit:' + encodeURIComponent(store.readingBook.bookUrl) + ':' + sourceIndex
const editFingerprint = (text: string) => {
  let first = 0x811c9dc5
  let second = 0x9e3779b9
  for (let index = 0; index < text.length; index++) {
    const code = text.charCodeAt(index)
    first = Math.imul(first ^ code, 0x01000193)
    second = Math.imul(second ^ code, 0x85ebca6b)
  }
  return (first >>> 0).toString(16) + ':' + (second >>> 0).toString(16) + ':' + text.length
}
const completedEditUndoKey = () =>
  'legado:reader-edit-undo:' + encodeURIComponent(store.readingBook.bookUrl)
const isCompletedEditUndo = (value: Partial<CompletedChapterEditUndo>): value is CompletedChapterEditUndo =>
  Number.isInteger(value.sourceIndex) && Number(value.sourceIndex) >= 0
  && Number.isInteger(value.chapterIndex) && Number(value.chapterIndex) >= 0
  && typeof value.before === 'string' && value.before.length <= 2_000_000
  && typeof value.afterHash === 'string'
const readCompletedEditUndoEntries = (): CompletedChapterEditUndo[] => {
  if (completedEditUndoMemory !== null) return completedEditUndoMemory
  try {
    const raw = localStorage.getItem(completedEditUndoKey())
    if (raw && raw.length <= 8_000_500) {
      const parsed: unknown = JSON.parse(raw)
      const entries = Array.isArray(parsed) ? parsed : [parsed]
      completedEditUndoMemory = entries
        .filter((value): value is CompletedChapterEditUndo => !!value && typeof value === 'object' && isCompletedEditUndo(value))
        .slice(-10)
      return completedEditUndoMemory
    }
  } catch { /* Keep an empty in-memory history if browser storage is unavailable. */ }
  completedEditUndoMemory = []
  return completedEditUndoMemory
}
const persistCompletedEditUndoEntries = (entries: CompletedChapterEditUndo[]) => {
  let bounded = entries.slice(-10)
  let serialized = JSON.stringify(bounded)
  while (bounded.length > 1 && serialized.length > 4_000_000) {
    bounded = bounded.slice(1)
    serialized = JSON.stringify(bounded)
  }
  completedEditUndoMemory = bounded
  try {
    localStorage.setItem(completedEditUndoKey(), serialized)
  } catch {
    try { localStorage.setItem(completedEditUndoKey(), JSON.stringify(bounded.slice(-1))) } catch { /* Keep undo available in memory for this reader session. */ }
  }
}
const readCompletedEditUndo = (): CompletedChapterEditUndo | null => {
  const entries = readCompletedEditUndoEntries()
  return entries[entries.length - 1] || null
}
const saveCompletedEditUndo = (history: CompletedChapterEditUndo) => {
  persistCompletedEditUndoEntries([...readCompletedEditUndoEntries(), history])
}
const popCompletedEditUndo = () => {
  const entries = readCompletedEditUndoEntries()
  entries.pop()
  persistCompletedEditUndoEntries(entries)
}
const persistEditDraft = (text = editText.value, baselineHash = editBaselineHash) => {
  try {
    const key = editDraftKey()
    if (key) localStorage.setItem(key, JSON.stringify({ content: text, baselineHash }))
  } catch { /* Autosave remains available even when browser storage is full. */ }
}
const queuePersistEditDraft = () => {
  if (editDraftTimer !== undefined) window.clearTimeout(editDraftTimer)
  editDraftTimer = window.setTimeout(() => {
    editDraftTimer = undefined
    persistEditDraft()
  }, 300)
}
const clearEditDraft = () => {
  if (editDraftTimer !== undefined) window.clearTimeout(editDraftTimer)
  editDraftTimer = undefined
  try {
    const key = editDraftKey()
    if (key) localStorage.removeItem(key)
  } catch {}
}
const readEditDraft = (sourceIndex: number) => {
  try {
    const raw = localStorage.getItem(editDraftKey(sourceIndex))
    if (!raw || raw.length > 4_000_100) return null
    const value = JSON.parse(raw)
    return typeof value.content === 'string' && typeof value.baselineHash === 'string' && value.content.length <= 2_000_000
      ? value as { content: string; baselineHash: string }
      : null
  } catch { return null }
}
const onChapterEditInput = (event: Event) => {
  const textarea = event.target as HTMLTextAreaElement
  editText.value = textarea.value
  resizeEditTextarea(textarea)
  editRevision++
  editStatus.value = 'pending'
  editError.value = ''
  queuePersistEditDraft()
  if (editSaveTimer !== undefined) window.clearTimeout(editSaveTimer)
  editSaveTimer = window.setTimeout(() => { void saveChapterDraft() }, 850)
}
const saveChapterDraft = async (): Promise<boolean> => {
  if (editSaveTimer !== undefined) window.clearTimeout(editSaveTimer)
  editSaveTimer = undefined
  if (!editSessionId.value || editConflict.value) return false
  if (editSavePromise) {
    const pending = await editSavePromise
    if (!pending) return false
    if (savedEditRevision >= editRevision) return true
  }
  if (savedEditRevision >= editRevision) return true

  const task = (async () => {
    while (savedEditRevision < editRevision) {
      const revision = editRevision
      const body = editText.value
      if (!body.trim()) {
        editStatus.value = 'error'
        editError.value = '正文不能为空；保留在编辑状态即可继续修改'
        return false
      }
      if (body.length > 2_000_000) {
        editStatus.value = 'error'
        editError.value = '正文超过网页编辑上限'
        return false
      }
      editStatus.value = 'saving'
      try {
        const response = await API.saveChapterEdit(editSessionId.value, body)
        if (!response.data.isSuccess) {
          editStatus.value = 'error'
          editError.value = response.data.errorMsg || '保存失败，草稿仍保存在此浏览器'
          if (/冲突|修改|重新打开/.test(editError.value)) editConflict.value = true
          persistEditDraft()
          return false
        }
        savedEditRevision = revision
        editBaseline.value = body
        editBaselineHash = editFingerprint(body)
        if (savedEditRevision === editRevision) clearEditDraft()
        else persistEditDraft(editText.value, editBaselineHash)
      } catch (error) {
        editStatus.value = 'error'
        editError.value = error instanceof Error ? error.message : '连接中断，草稿仍保存在此浏览器'
        persistEditDraft()
        return false
      }
    }
    editStatus.value = 'saved'
    editError.value = ''
    return true
  })()
  editSavePromise = task
  const result = await task
  if (editSavePromise === task) editSavePromise = null
  if (result && savedEditRevision < editRevision) return saveChapterDraft()
  return result
}
const openChapterEditor = async () => {
  const current = chapterData.value.find(data => data.index === chapterIndex.value)
  if (!current || current.isVolume || current.kind === 'manga' || current.kind === 'video' || current.kind === 'audio') {
    ElMessage.info('当前章节暂不支持正文编辑')
    return
  }
  editStatus.value = 'loading'
  editError.value = ''
  try {
    const response = await API.openChapterEdit(store.readingBook.bookUrl, current.sourceIndex)
    if (!response.data.isSuccess) throw new Error(response.data.errorMsg || '载入正文失败')
    const snapshot = response.data.data
    const recovery = readEditDraft(current.sourceIndex)
    editChapterIndex.value = current.index
    editSourceIndex.value = current.sourceIndex
    editSessionId.value = snapshot.editId
    editBaseline.value = snapshot.content
    editSessionStartContent.value = snapshot.content
    editBaselineHash = editFingerprint(snapshot.content)
    editText.value = snapshot.content
    editRevision = savedEditRevision = 0
    editConflict.value = false
    if (recovery && recovery.content !== snapshot.content) {
      editText.value = recovery.content
      editRevision = 1
      if (recovery.baselineHash === editFingerprint(snapshot.content)) {
        editStatus.value = 'pending'
        persistEditDraft(recovery.content, editBaselineHash)
        editMode.value = true
        if (editSaveTimer !== undefined) window.clearTimeout(editSaveTimer)
        editSaveTimer = window.setTimeout(() => { void saveChapterDraft() }, 250)
        return
      }
      editConflict.value = true
      editError.value = '发现未同步草稿，手机正文已有变化；确认后可用此草稿覆盖'
      editStatus.value = 'error'
      editMode.value = true
      await nextTick()
      resizeEditTextarea()
      editTextarea.value?.focus({ preventScroll: true })
      return
    }
    clearEditDraft()
    editStatus.value = 'saved'
    editMode.value = true
    await nextTick()
    resizeEditTextarea()
    editTextarea.value?.focus({ preventScroll: true })
  } catch (error) {
    editStatus.value = 'idle'
    ElMessage.error(error instanceof Error ? error.message : '无法载入章节正文')
  }
}
const retryChapterEdit = async () => {
  if (editSourceIndex.value === null || editConflict.value) return
  editStatus.value = 'reconnecting'
  editError.value = ''
  try {
    const response = await API.openChapterEdit(store.readingBook.bookUrl, editSourceIndex.value)
    if (!response.data.isSuccess) throw new Error(response.data.errorMsg || '无法重新连接正文')
    const snapshot = response.data.data
    if (snapshot.content === editText.value) {
      // The previous save may have reached the phone even if its response was lost.
      editSessionId.value = snapshot.editId
      editBaseline.value = snapshot.content
      editBaselineHash = editFingerprint(snapshot.content)
      savedEditRevision = editRevision
      clearEditDraft()
      editConflict.value = false
      editStatus.value = 'saved'
      return
    }
    if (snapshot.content !== editBaseline.value) {
      editConflict.value = true
      editError.value = '手机正文已有不同修改；确认后可用此草稿覆盖'
      editStatus.value = 'error'
      return
    }
    editSessionId.value = snapshot.editId
    editBaseline.value = snapshot.content
    editBaselineHash = editFingerprint(snapshot.content)
    editConflict.value = false
    editError.value = ''
    editStatus.value = 'pending'
    void saveChapterDraft()
  } catch (error) {
    editStatus.value = 'error'
    editError.value = error instanceof Error ? error.message : '重新连接失败；草稿仍保存在此浏览器'
    persistEditDraft()
  }
}
const confirmEditConflict = async () => {
  if (editSourceIndex.value === null) return
  try {
    const response = await API.openChapterEdit(store.readingBook.bookUrl, editSourceIndex.value)
    if (!response.data.isSuccess) throw new Error(response.data.errorMsg || '无法读取手机正文')
    // Explicit user action rebases the server session before replacing the newer phone copy.
    editSessionId.value = response.data.data.editId
    editBaseline.value = response.data.data.content
    editSessionStartContent.value = response.data.data.content
    editBaselineHash = editFingerprint(response.data.data.content)
    editConflict.value = false
    editError.value = ''
    editRevision++
    editStatus.value = 'pending'
    persistEditDraft(editText.value, editBaselineHash)
    void saveChapterDraft()
  } catch (error) {
    editStatus.value = 'error'
    editError.value = error instanceof Error ? error.message : '重新连接失败'
  }
}
const finishChapterEdit = async (reloadAfter = false): Promise<boolean> => {
  if (!editMode.value) return true
  const synced = await saveChapterDraft()
  if (!synced) {
    try {
      await ElMessageBox.confirm(
        '仍有正文未同步。草稿已保存在此浏览器；退出后手机暂时不会收到这些修改。仍要退出吗？',
        '自动保存未完成',
        { confirmButtonText: '保留草稿并退出', cancelButtonText: '继续编辑', type: 'warning', closeOnHashChange: false },
      )
    } catch { return false }
  }
  const targetIndex = editChapterIndex.value
  const sourceIndex = editSourceIndex.value
  const completedText = editText.value
  if (synced && sourceIndex !== null && completedText !== editSessionStartContent.value) {
    saveCompletedEditUndo({
      sourceIndex,
      chapterIndex: targetIndex ?? chapterIndex.value,
      before: editSessionStartContent.value,
      afterHash: editFingerprint(completedText),
    })
  }
  editMode.value = false
  editStatus.value = 'idle'
  editSessionId.value = ''
  editChapterIndex.value = null
  editSourceIndex.value = null
  editConflict.value = false
  if (reloadAfter && targetIndex !== null) {
    const data = chapterData.value.find(item => item.index === targetIndex)
    if (data) await getContent(data.index, true, chapterPos.value)
  }
  return true
}
const undoCompletedChapterEdit = async () => {
  if (editMode.value || completedEditUndoInFlight) return
  const history = readCompletedEditUndo()
  if (!history) return
  completedEditUndoInFlight = true
  try {
    const response = await API.openChapterEdit(store.readingBook.bookUrl, history.sourceIndex)
    if (!response.data.isSuccess) throw new Error(response.data.errorMsg || '无法读取手机正文，撤销未执行')
    const snapshot = response.data.data
    if (editFingerprint(snapshot.content) !== history.afterHash) {
      ElMessage.warning('手机正文已有后续修改，为避免覆盖，本次撤销未执行')
      return
    }
    if (snapshot.content === history.before) {
      popCompletedEditUndo()
      ElMessage.info('正文已经是撤销前的内容')
      return
    }
    const saved = await API.saveChapterEdit(snapshot.editId, history.before)
    if (!saved.data.isSuccess) throw new Error(saved.data.errorMsg || '撤销保存失败，手机正文未更改')
    popCompletedEditUndo()
    if (chapterIndex.value === history.chapterIndex) {
      try {
        await getContent(history.chapterIndex, true, chapterPos.value)
      } catch {
        ElMessage.warning('撤销已同步到手机，但当前页面刷新失败；重新进入章节即可查看')
        return
      }
    }
    ElMessage.success('已撤销上次完成的正文编辑，并同步到手机')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '正文撤销失败')
  } finally {
    completedEditUndoInFlight = false
  }
}
const handleCompletedEditUndo = (event: KeyboardEvent) => {
  if (!(event.ctrlKey || event.metaKey) || event.key.toLowerCase() !== 'z' || event.shiftKey
    || event.defaultPrevented || editMode.value || reviewVisible.value || notebookVisible.value
    || searchVisible.value || searchJumping.value) return
  const target = event.target
  if (target instanceof Element && target.closest('input, textarea, select, [contenteditable="true"], [role="dialog"], .dsh-workspace, .dsh-launch')) return
  if (!readCompletedEditUndo()) return
  event.preventDefault()
  event.stopPropagation()
  void undoCompletedChapterEdit()
}
const toggleChapterEdit = () => {
  if (editMode.value) void finishChapterEdit(true)
  else void openChapterEditor()
}
const warnBeforeEditDraftExit = (event: BeforeUnloadEvent) => {
  if (!editMode.value || savedEditRevision >= editRevision) return
  if (editDraftTimer !== undefined) window.clearTimeout(editDraftTimer)
  editDraftTimer = undefined
  persistEditDraft()
  event.preventDefault()
  event.returnValue = ''
}
window.addEventListener('beforeunload', warnBeforeEditDraftExit)
const notebookVisible = ref(false)
const notebookMode = ref<'list' | 'new' | 'edit'>('list')
const notebookViewport = useNotebookViewport(notebookVisible)
const notebookSeed = ref<NotebookSeed | null>(null)
const notebookPanel = ref<InstanceType<typeof NotebookPanel>>()
let notebookJump: NotebookNote | null = null
const openNotebook = () => {
  if (readerKind.value !== 'text' || noPoint.value) return
  notebookSeed.value = null
  searchVisible.value = popCataVisible.value = readSettingsVisible.value = false
  notebookVisible.value = true
}
const newPositionNote = () => {
  if (readerKind.value !== 'text' || !content.value) return
  const anchor = captureReadingSearchAnchor(content.value, catalog.value)
  const chapter = catalog.value.find(chapter => chapter.index === anchor?.chapterIndex) || catalog.value[chapterIndex.value]
  if (chapter) notebookSeed.value = { bookUrl: store.readingBook.bookUrl, chapterIndex: chapter.index,
    chapterName: chapter.title, chapterPos: anchor?.position ?? chapterPos.value, bookText: '' }
}
const noteSelection = (event: Event) => {
  const seed = (event as CustomEvent<NotebookSeed>).detail
  if (!seed || seed.bookUrl !== store.readingBook.bookUrl || readerKind.value !== 'text' ||
    typeof seed.bookText !== 'string' || !Number.isInteger(seed.chapterPos) || seed.chapterPos < 0 ||
    !catalog.value.some(chapter => chapter.index === seed.chapterIndex)) return
  searchVisible.value = popCataVisible.value = readSettingsVisible.value = false
  notebookSeed.value = { ...seed }
  notebookVisible.value = true
}
const closeNotebook = async (done: () => void) => { if ((await notebookPanel.value?.confirmLeave()) !== false) done() }
const navigateToNote = async (note: NotebookNote) => {
  if (disposed || note.bookUrl !== store.readingBook.bookUrl) return
  const index = catalog.value.findIndex(chapter => chapter.index === note.chapterIndex)
  if (index < 0) { ElMessage.warning('笔记所在章节已不在目录中'); return }
  try {
    await getContent(index, true, note.chapterPos)
    await nextTick()
    if (disposed) return
    const root = content.value?.querySelector<HTMLElement>(`[data-chapter-index="${index}"]`)
    if (note.bookText && (!root || !revealNotebookNote(root, note))) ElMessage.info('已打开原章节；正文可能已变化，未找到原摘录')
  } catch { ElMessage.error('无法打开笔记原文，请检查手机连接') }
}
const jumpNotebookNote = (note: NotebookNote) => { notebookJump = note; notebookVisible.value = false }
const notebookClosed = () => { notebookMode.value = 'list'; if (notebookJump) { const note = notebookJump; notebookJump = null; void navigateToNote(note) } }
const readingNotebookTarget = (): NotebookNote | null => {
  try {
    const note = JSON.parse(sessionStorage.getItem('notebookReadingTarget') || 'null')
    return note?.bookUrl === store.readingBook.bookUrl && Number.isInteger(note.chapterIndex) &&
      Number.isInteger(note.chapterPos) && note.chapterPos >= 0 && typeof note.bookText === 'string' ? note : null
  } catch { return null }
}
const searchVisible = ref(false)
const searchJumping = ref(false)
const searchAnchor = shallowRef<ReadingSearchAnchor | null>(null)
const openContentSearch = () => {
  if (readerKind.value !== 'text' || noPoint.value || !content.value) return
  searchAnchor.value = captureReadingSearchAnchor(content.value, catalog.value)
  popCataVisible.value = readSettingsVisible.value = false
  searchVisible.value = true
}
watch(searchVisible, visible => {
  if (visible && content.value) searchAnchor.value = captureReadingSearchAnchor(content.value, catalog.value)
})
const jumpToSearchResult = async (hit: ContentSearchHit) => {
  if (searchJumping.value || chapterLoading.value) return
  const index = catalog.value.findIndex(chapter => chapter.index === hit.chapterIndex)
  if (index < 0) { ElMessage.warning('目录已变化，请重新搜索'); return }
  searchJumping.value = true
  try {
    if (!chapterData.value.some(chapter => chapter.index === index)) await getContent(index)
    const generation = contentGeneration
    await nextTick()
    if (disposed || generation !== contentGeneration) return
    const root = content.value?.querySelector<HTMLElement>(`[data-chapter-index="${index}"]`)
    if (!root || !revealContentSearchHit(root, hit)) {
      root?.scrollIntoView({ block: 'start' })
      ElMessage.warning('已打开章节；匹配文字可能已被净化或正文已变化，请开启替换净化后重新搜索')
    }
    updateReadingProgress()
    store.saveBookProgress()
  } catch {
    ElMessage.error('搜索结果跳转失败，请检查连接后重试')
  } finally { searchJumping.value = false }
}
const reviewVisible = ref(false)
const selectedReview = ref<ReviewTarget | null>(null)
const legacyReviewVisible = ref(false)
const legacyReviewPageUrl = ref('')
const legacyReviewSessionId = ref('')
const legacyReviewSessionNonce = ref('')
const legacyReviewKind = ref<LegacyReviewClick['kind']>('paragraph')

const openReview = (target: ReviewTarget) => {
  selectedReview.value = target
  reviewVisible.value = true
}

const openLegacyReview = async (
  target: LegacyReviewClick & { chapterIndex: number },
) => {
  const loading = ElLoading.service({ lock: true, text: '正在加载评论' })
  try {
    const response = await API.openLegacyReview(
      store.readingBook.bookUrl,
      target.chapterIndex,
      target.src,
    )
    if (!response.data.isSuccess) {
      ElMessage.error(response.data.errorMsg)
      return
    }
    const session = response.data.data
    legacyReviewKind.value = target.kind
    legacyReviewSessionId.value = session.id
    legacyReviewSessionNonce.value = session.nonce
    legacyReviewPageUrl.value = API.getLegacyReviewPageUrl(session)
    legacyReviewVisible.value = true
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      console.error(error)
      ElMessage.error(error instanceof Error ? error.message : '评论加载失败')
    }
  } finally {
    loading.close()
  }
}

const loadReviewSummary = async (
  chapter: ChapterData,
  bookUrl: string,
  generation: number,
) => {
  try {
    const response = await API.getReviewSummary(bookUrl, chapter.sourceIndex)
    const currentChapter = chapterData.value.find(
      item => item.sourceIndex === chapter.sourceIndex,
    )
    if (
      generation !== contentGeneration ||
      !currentChapter ||
      !response.data.isSuccess
    ) return
    const reviews: Record<number, ParagraphReview> = {}
    for (const [key, count] of Object.entries(response.data.data.counts || {})) {
      const paraIndex = Number(key)
      if (!Number.isInteger(paraIndex) || paraIndex === 0 || count <= 0) continue
      reviews[paraIndex] = {
        count,
        paraData: response.data.data.keys?.[key] || key,
      }
    }
    currentChapter.reviews = reviews
  } catch {}
}

const noPoint = ref(true)
let chapterRequest: AbortController | undefined
const getContent = (index: number, reloadChapter = true, chapterPos = 0): Promise<void> => {
  if (editMode.value && reloadChapter) {
    return finishChapterEdit(false).then(async ok => {
      if (ok) await getContent(index, reloadChapter, chapterPos)
    })
  }
  if (!catalog.value[index] || disposed) return Promise.resolve()
  if (reloadChapter) {
    chapterRef.value?.forEach((component: { saveProgress?: () => void }) => component.saveProgress?.())
    chapterRequest?.abort()
  }
  const controller = new AbortController()
  chapterRequest = controller
  const generation = reloadChapter ? ++contentGeneration : contentGeneration
  chapterLoading.value = true
  if (reloadChapter) {
    clearContentSearchHighlight()
    //展示进度条
    store.setShowContent(false)
    //强制滚回顶层
    window.scrollTo(0, 0)
    //从目录，按钮切换章节时保存进度 预加载时不保存
    saveReadingBookProgressToBrowser(index, chapterPos)
    void store.saveBookProgress()
    chapterData.value = []
  } else {
    // 提前清理旧章节，避免与下一章渲染挤在同一帧
    chapterData.value = readerKind.value === 'manga'
      ? chapterData.value.slice(-1)
      : trimChapterWindowBeforeAppend(chapterData.value)
  }
  const autoplay = audioAutoplay.value
  audioAutoplay.value = false
  const bookUrl = store.readingBook.bookUrl
  const { title, index: chapterIndex } = catalog.value[index]

  const request = API.getReaderChapter(bookUrl, chapterIndex, controller.signal).then(
    res => {
      if (generation !== contentGeneration || disposed) {
        const media = res.data.isSuccess && (res.data.data.video || res.data.data.audio)
        if (media) API.closeReaderMedia(media.token)
        return
      }
      if (res.data.isSuccess) {
        const data = res.data.data
        readerKind.value = data.kind
        const content = (data.content || '').split(/\n+/)
        const chapter: ChapterData = {
          index,
          sourceIndex: chapterIndex,
          content,
          title,
          reviews: {},
          kind: data.kind,
          isVolume: data.isVolume,
          images: data.images,
          video: data.video,
          audio: data.audio,
          startPosition: chapterPos,
          autoplay,
        }
        chapterData.value.push(chapter)
        if (data.kind === 'text' && !data.isVolume) void loadReviewSummary(chapter, bookUrl, generation)
        if (reloadChapter) toChapterPos(chapterPos)
      } else {
        ElMessage({ message: res.data.errorMsg, type: 'error' })
        const content = [res.data.errorMsg]
        chapterData.value.push({
          index,
          sourceIndex: chapterIndex,
          content,
          title,
          reviews: {},
        })
      }
      store.setContentLoading(true)
      noPoint.value = false
      store.setShowContent(true)
      if (!res.data.isSuccess) {
        throw res.data
      }
    },
    err => {
      if (generation !== contentGeneration || disposed || controller.signal.aborted) return
      const content = ['获取章节内容失败！']
      chapterData.value.push({
        index,
        sourceIndex: chapterIndex,
        content,
        title,
        reviews: {},
      })
      store.setShowContent(true)
      throw err
    },
  )
  return (reloadChapter ? loadingWrapper(request) : request).then(() => undefined).finally(() => {
    if (generation === contentGeneration) chapterLoading.value = false
  })
}

// 章节进度跳转和计算
const chapterRef = ref()
const toChapterPos = (pos: number) => {
  nextTick(() => {
    if (chapterRef.value?.length === 1)
      chapterRef.value[0].scrollToReadedLength?.(pos)
  })
}

// 60秒保存一次进度
const saveBookProgressThrottle = useThrottleFn(
  () => store.saveBookProgress(),
  60000,
)

const onReadedLengthChange = (index: number, pos: number) => {
  saveReadingBookProgressToBrowser(index, pos)
  saveBookProgressThrottle()
}

const onMangaProgress = (index: number, position: number) => {
  if (disposed || readerKind.value !== 'manga') return
  onReadedLengthChange(index, position)
}

const onMediaProgress = (index: number, position: number, immediate: boolean) => {
  if (disposed || index !== chapterIndex.value || !['video', 'audio'].includes(readerKind.value)) return
  onReadedLengthChange(index, position)
  if (immediate) void store.saveBookProgress()
}

let progressFrame: number | null = null
const updateReadingProgress = () => {
  progressFrame = null
  if (editMode.value || readerKind.value !== 'text') return
  let paragraph: HTMLElement | null = null
  for (const element of document.elementsFromPoint(
    availableWidth.value / 2,
    24,
  )) {
    paragraph = element.closest<HTMLElement>('[data-chapterpos]')
    if (paragraph !== null) break
  }
  const chapter = paragraph?.closest<HTMLElement>('[data-chapter-index]')
  if (!paragraph || !chapter) return
  const index = Number(chapter.dataset.chapterIndex)
  const pos = Number(paragraph?.dataset.chapterpos)
  if (!Number.isInteger(index) || !Number.isInteger(pos)) return
  if (index === chapterIndex.value && pos === chapterPos.value) return
  onReadedLengthChange(index, pos)
}
const onScroll = () => {
  if (progressFrame === null) {
    progressFrame = window.requestAnimationFrame(updateReadingProgress)
  }
}

// 文档标题
watchEffect(() => {
  document.title = catalog.value[chapterIndex.value]?.title || document.title
})

// 阅读记录保存浏览器
const saveReadingBookProgressToBrowser = (index: number, pos: number) => {
  // 保存pinia
  chapterIndex.value = index
  chapterPos.value = pos
}

// 进度同步
// 返回导航变化 同步请求会在获取书架前完成

/**
 * VisibilityChange https://developer.mozilla.org/zh-CN/docs/Web/API/Document/visibilitychange_event
 * 监听关闭页面 切换tab 返回桌面 等操作
 * 注意不用监听点击链接导航变化 不对Safari<14.5兼容处理
 **/
const onVisibilityChange = () => {
  const _bookProgress = bookProgress.value
  if (document.visibilityState === 'hidden') {
    if (_bookProgress) store.saveBookProgress()
    if (editMode.value && savedEditRevision < editRevision) {
      if (editSaveTimer !== undefined) window.clearTimeout(editSaveTimer)
      editSaveTimer = undefined
      if (editDraftTimer !== undefined) window.clearTimeout(editDraftTimer)
      editDraftTimer = undefined
      persistEditDraft()
      void saveChapterDraft()
    }
  } else if (document.visibilityState === 'visible') {
    dshContentRefresh.request()
  }
}
// 定时同步

// Audio continues only after the listener starts playback; a normal chapter jump stays paused.
const continueAudio = () => {
  let index = chapterIndex.value + 1
  while (catalog.value[index]?.isVolume) index++
  if (!catalog.value[index]) {
    ElMessage.info('已播放到最后一集')
    return
  }
  audioAutoplay.value = true
  toNextChapter()
}

// 章节切换
const toNextChapter = () => {
  store.setContentLoading(true)
  let index = chapterIndex.value + 1
  while (readerKind.value !== 'text' && catalog.value[index]?.isVolume) index++
  if (typeof catalog.value[index] !== 'undefined') {
    ElMessage({
      message: '下一章',
      type: 'info',
    })
    getContent(index)
    store.saveBookProgress()
  } else {
    ElMessage({
      message: '本章是最后一章',
      type: 'error',
    })
  }
}
const toPreChapter = () => {
  store.setContentLoading(true)
  let index = chapterIndex.value - 1
  while (readerKind.value !== 'text' && catalog.value[index]?.isVolume) index--
  if (typeof catalog.value[index] !== 'undefined') {
    ElMessage({
      message: '上一章',
      type: 'info',
    })
    getContent(index)
    store.saveBookProgress()
  } else {
    ElMessage({
      message: '本章是第一章',
      type: 'error',
    })
  }
}

let canJump = true
const isReadingInput = (event: KeyboardEvent) => event.target instanceof Element &&
  !!event.target.closest('input, textarea, select, button, video, audio, [data-video-player], [data-audio-player], [contenteditable="true"], [role="dialog"]')
// 监听方向键
const handleKeyPress = (event: KeyboardEvent) => {
  if (!canJump || editMode.value || reviewVisible.value || notebookVisible.value || searchVisible.value || searchJumping.value || isReadingInput(event)) return
  switch (event.key) {
    case 'ArrowLeft':
      event.stopPropagation()
      event.preventDefault()
      toPreChapter()
      break
    case 'ArrowRight':
      event.stopPropagation()
      event.preventDefault()
      toNextChapter()
      break
    case 'ArrowUp':
      event.stopPropagation()
      event.preventDefault()
      if (document.documentElement.scrollTop === 0) {
        ElMessage.warning('已到达页面顶部')
      } else {
        canJump = false
        jump(0 - document.documentElement.clientHeight + 100, {
          duration: store.config.jumpDuration,
          callback: () => (canJump = true),
        })
      }
      break
    case 'ArrowDown':
      event.stopPropagation()
      event.preventDefault()
      if (
        document.documentElement.clientHeight +
          document.documentElement.scrollTop ===
        document.documentElement.scrollHeight
      ) {
        ElMessage.warning('已到达页面底部')
      } else {
        canJump = false
        jump(document.documentElement.clientHeight - 100, {
          duration: store.config.jumpDuration,
          callback: () => (canJump = true),
        })
      }
      break
  }
}

// 阻止默认滚动事件
const ignoreKeyPress = (event: KeyboardEvent) => {
  if (reviewVisible.value || isReadingInput(event)) return
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'f') {
    event.preventDefault()
    openContentSearch()
    return
  }
  if (notebookVisible.value || searchVisible.value || searchJumping.value) return
  if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
    event.preventDefault()
    event.stopPropagation()
  }
}

const dshContentRefresh = createDshContentRefresh({
  canRefresh: () => !editMode.value && readerKind.value === 'text' && !chapterLoading.value && chapterData.value.length > 0,
  refresh: async (signal, isCurrent) => {
    const target = store.readingBook.bookUrl
    const generation = contentGeneration
    const snapshots = [...chapterData.value]
    const results = await Promise.all(snapshots.map(chapter => API.getBookContent(target, chapter.sourceIndex, signal)))
    if (!isCurrent() || generation !== contentGeneration || target !== store.readingBook.bookUrl) return
    const failed = results.find(response => !response.data.isSuccess)
    if (failed) throw new Error(failed.data.errorMsg || '正文读取失败')
    // Preserve where the reader is now, rather than where an earlier request started.
    const position = store.readingBook.chapterPos
    const visibleIndex = store.readingBook.chapterIndex
    let changed = false
    results.forEach((response, index) => {
      const chapter = snapshots[index]
      if (!response.data.isSuccess || !chapterData.value.includes(chapter)) return
      const content = response.data.data.split(/\n+/)
      if (content.join('\n') === chapter.content.join('\n')) return
      chapter.content = content
      changed = true
      void loadReviewSummary(chapter, target, generation)
    })
    if (changed && visibleIndex === store.readingBook.chapterIndex) {
      await nextTick()
      if (isCurrent() && generation === contentGeneration) toChapterPos(position)
    }
  },
  onError: () => ElMessage.warning('正文刷新失败，请检查手机连接后重试'),
})
const refreshAfterDsh = (event: Event) => {
  const target = (event as CustomEvent<{bookUrl: string}>).detail?.bookUrl
  if (target === store.readingBook.bookUrl) dshContentRefresh.request()
}
watch(chapterLoading, loading => {
  if (!loading) dshContentRefresh.resume()
})

let disposed = false
onMounted(async () => {
  window.addEventListener('legado:dsh-refresh', refreshAfterDsh)
  window.addEventListener('legado:note-selection', noteSelection)
  await store.loadWebConfig()
  if (disposed) return
  //获取书籍数据
  const bookUrl = sessionStorage.getItem('bookUrl')
  const name = sessionStorage.getItem('bookName')
  const author = sessionStorage.getItem('bookAuthor')
  const chapterIndex = Number(sessionStorage.getItem('chapterIndex') || 0)
  const chapterPos = Number(sessionStorage.getItem('chapterPos') || 0)
  const isSeachBook = sessionStorage.getItem('isSeachBook') === 'true'
  if (isNullOrBlank(bookUrl) || isNullOrBlank(name) || author === null) {
    ElMessage.warning(`书籍信息为空，即将自动返回${returnLabel}页面...`)
    return setTimeout(() => { if (!disposed) returnToLibrary() }, 500)
  }
  const book: typeof store.readingBook = {
    // @ts-expect-error: bookUrl name author is NON_Blank string here
    bookUrl,
    // @ts-expect-error: bookUrl name author is NON_Blank string here
    name,
    author,
    chapterIndex,
    chapterPos,
    isSeachBook,
  }
  onResize()
  window.addEventListener('resize', onResize)
  const main = content.value?.closest('.web-main')
  if (main) {
    layoutObserver = new ResizeObserver(onResize)
    layoutObserver.observe(main)
  }
  loadingWrapper(
    store.loadWebCatalog(book).then(chapters => {
      if (disposed) return
      store.setReadingBook(book)
      const target = readingNotebookTarget()
      const targetIndex = target ? chapters.findIndex(chapter => chapter.index === target.chapterIndex) : -1
      return getContent(targetIndex >= 0 ? targetIndex : chapterIndex, true, chapterPos).then(async () => {
        if (!target || disposed) return
        sessionStorage.removeItem('notebookReadingTarget')
        await nextTick()
        const root = content.value?.querySelector<HTMLElement>(`[data-chapter-index="${targetIndex}"]`)
        if (target.bookText && (!root || !revealNotebookNote(root, target))) ElMessage.info('已打开原章节；正文可能已变化，未找到原摘录')
      }).finally(() => {
        if (disposed) return
        window.addEventListener('keyup', handleKeyPress)
        window.addEventListener('keydown', ignoreKeyPress)
        window.addEventListener('keydown', handleCompletedEditUndo, true)
        window.addEventListener('scroll', onScroll, { passive: true })
        onScroll()
        // 兼容Safari < 14
        document.addEventListener('visibilitychange', onVisibilityChange)
        //监听底部加载
        scrollObserver = new IntersectionObserver(onReachBottom, {
          rootMargin: '-100% 0% 20% 0%',
        })
        if (infiniteLoading.value === true)
          scrollObserver.observe(loading.value)
        //第二次点击同一本书 页面标题不会变化
        const currentTitle = chapters[store.readingBook.chapterIndex]?.title
        if (currentTitle) {
          document.title = '...'
          document.title = (name as string) + ' | ' + currentTitle
        }
      })
    }),
  )
})

onUnmounted(() => {
  window.removeEventListener('legado:dsh-command', onDshReaderCommand)
  window.clearTimeout(webSpeechTimer)
  window.speechSynthesis?.cancel()
  restoreReaderScrollAnchor()
  window.removeEventListener('beforeunload', warnBeforeEditDraftExit)
  if (editSaveTimer !== undefined) window.clearTimeout(editSaveTimer)
  if (editMode.value && savedEditRevision < editRevision) {
    if (editDraftTimer !== undefined) window.clearTimeout(editDraftTimer)
    editDraftTimer = undefined
    persistEditDraft()
    void saveChapterDraft()
  } else if (editDraftTimer !== undefined) {
    window.clearTimeout(editDraftTimer)
    editDraftTimer = undefined
  }
  disposed = true
  chapterRequest?.abort()
  dshContentRefresh.dispose()
  clearContentSearchHighlight()
  window.removeEventListener('legado:dsh-refresh', refreshAfterDsh)
  window.removeEventListener('legado:note-selection', noteSelection)
  window.removeEventListener('keyup', handleKeyPress)
  window.removeEventListener('keydown', ignoreKeyPress)
  window.removeEventListener('keydown', handleCompletedEditUndo, true)
  window.removeEventListener('resize', onResize)
  layoutObserver?.disconnect()
  window.removeEventListener('scroll', onScroll)
  if (progressFrame !== null) window.cancelAnimationFrame(progressFrame)
  // 兼容Safari < 14
  document.removeEventListener('visibilitychange', onVisibilityChange)
  readSettingsVisible.value = false
  popCataVisible.value = false
  scrollObserver?.disconnect()
  scrollObserver = null
})

const addToBookShelfConfirm = async () => {
  const book = store.readingBook
  // 阅读的是搜索的书籍 并未在书架
  if (book.isSeachBook === true) {
    await ElMessageBox.confirm(`是否将《${book.name}》放入书架？`, '放入书架', {
      confirmButtonText: '确认',
      cancelButtonText: '否',
      type: 'info',
      /*
        ElMessageBox.confirm默认在触发hashChange事件时自动关闭
        按下物理返回键时触发hashChange事件
        使用router.push("/")则不会触发hashChange事件
        */
      closeOnHashChange: false,
    })
      .then(() => {
        //选择是，无动作
        isSeachBook.value = false
      })
      .catch(async () => {
        //选择否，删除书籍
        await API.deleteBook(book)
      })
      .finally(() => sessionStorage.removeItem('isSeachBook'))
  }
}
onBeforeRouteLeave(async (to, from, next) => {
  if (!(await finishChapterEdit(false))) { next(false); return }

  if ((await notebookPanel.value?.confirmLeave()) === false) { next(false); return }
  console.log('onBeforeRouteLeave')
  // 弹窗时停止响应按键翻页
  window.removeEventListener('keyup', handleKeyPress)
  chapterRef.value?.forEach((component: { saveProgress?: () => void }) => component.saveProgress?.())
  await addToBookShelfConfirm()
  next()
})
</script>

<style>
.notebook-drawer.el-drawer { max-height: none; transition-property: transform; }
.notebook-drawer .el-drawer__header { flex-shrink: 0; padding: 12px 16px; margin-bottom: 0; border-bottom: 1px solid #899bb533; }
.notebook-drawer-heading { display: flex; align-items: center; gap: 10px; min-width: 0; }
.notebook-drawer-heading h2 { margin: 0; font: 600 17px/32px system-ui, sans-serif; }
.notebook-drawer-heading button { width: 32px; height: 32px; border: 1px solid #899bb533; border-radius: 7px; color: inherit; background: transparent; font-size: 20px; cursor: pointer; }
.notebook-drawer-heading button:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.notebook-drawer .el-drawer__body { display: flex; flex-direction: column; min-height: 0; padding: 12px 16px 0; }
.notebook-drawer-editing .el-drawer__body { overflow: hidden; }
.notebook-drawer .notebook-panel { flex: 1; min-height: 0; }
.notebook-drawer-tools { flex-shrink: 0; display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 16px; font-size: 13px; }
.notebook-drawer-tools a { color: var(--el-color-primary); text-decoration: none; }
.notebook-drawer-night.el-drawer { background: #20252e; color: #e0e6ef; }

.media-volume-title { font-size: 1.4rem; padding: 32px 0; }
::highlight(legado-search-match) { background-color: #ffd166; color: #322000; }
</style>

<style lang="scss" scoped>
.search-tool {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  border: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  box-sizing: content-box;
  padding: 12px 0 0;
}
.search-tool svg { width: 17px; height: 17px; }
.search-tool:focus-visible { outline: 2px solid var(--el-color-primary) !important; outline-offset: -2px !important; }

:deep(.pop-setting) {
  margin-left: 68px;
  top: 0;
}

:deep(.pop-cata) {
  margin-left: 10px;
}

.chapter-wrapper {
  padding: 0 4%;

  overflow-x: hidden;

  :deep(.no-point) {
    pointer-events: none;
  }

  .tool-bar {
    position: fixed;
    top: 0;
    left: calc((100% - var(--dsh-sidebar-width, 0px)) / 2);
    z-index: 100;

    .tools {
      display: flex;
      flex-direction: column;

      .tool-icon {
        font-size: 18px;
        width: 58px;
        height: 48px;
        text-align: center;
        padding-top: 12px;
        cursor: pointer;
        outline: none;

        .iconfont {
          font-family: iconfont;
          width: 16px;
          height: 16px;
          font-size: 16px;
          margin: 0 auto 6px;
        }

        .icon-text {
          font-size: 12px;
        }
      }
    }
  }

  .read-bar {
    position: fixed;
    bottom: 0;
    right: calc((100% + var(--dsh-sidebar-width, 0px)) / 2);
    z-index: 100;

    .tools {
      display: flex;
      flex-direction: column;

      .tool-icon {
        font-size: 18px;
        width: 42px;
        height: 31px;
        padding-top: 12px;
        text-align: center;
        align-items: center;
        cursor: pointer;
        outline: none;
        margin-top: -1px;

        .iconfont {
          font-family: iconfont;
          width: 16px;
          height: 16px;
          font-size: 16px;
          margin: 0 auto 6px;
        }
      }
    }
  }

  .chapter {
    font-family: 'Microsoft YaHei', PingFangSC-Regular, HelveticaNeue-Light,
      'Helvetica Neue Light', sans-serif;
    text-align: left;
    padding: 0 65px;
    min-height: 100vh;
    width: 670px;
    margin: 0 auto;

    .content {
      font-size: 18px;
      line-height: 1.8;
      font-family: 'Microsoft YaHei', PingFangSC-Regular, HelveticaNeue-Light,
        'Helvetica Neue Light', sans-serif;

      .bottom-bar,
      .top-bar {
        height: 64px;
      }
    }
  }
}


.chapter-edit-status {
  position: fixed;
  top: 10px;
  left: calc((100% - var(--dsh-sidebar-width, 0px)) / 2);
  transform: translateX(-50%);
  z-index: 110;
  display: flex;
  align-items: center;
  gap: 8px;
  max-width: min(560px, calc(100vw - 24px));
  padding: 7px 12px;
  border: 1px solid currentColor;
  border-radius: 999px;
  background: color-mix(in srgb, var(--edit-surface) 92%, transparent);
  color: var(--edit-ink);
  box-shadow: 0 3px 16px #0002;
  backdrop-filter: blur(12px);
  font-size: 12px;
  line-height: 1.4;
  pointer-events: auto;
}
.chapter-edit-status > span:nth-child(2) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.chapter-edit-status button {
  flex: none;
  padding: 4px 8px;
  border: 0;
  border-radius: 999px;
  background: color-mix(in srgb, currentColor 12%, transparent);
  color: inherit;
  font: inherit;
  cursor: pointer;
}
.edit-status-dot { width: 7px; height: 7px; flex: none; border-radius: 50%; background: #3b9b63; }
.edit-status-saving .edit-status-dot,
.edit-status-pending .edit-status-dot,
.edit-status-loading .edit-status-dot,
.edit-status-reconnecting .edit-status-dot { background: #d99b27; animation: edit-status-pulse 1s ease-in-out infinite alternate; }
.edit-status-error .edit-status-dot { background: #d64545; }
.day .chapter-edit-status { --edit-surface: #fff; --edit-ink: #354052; }
.night .chapter-edit-status { --edit-surface: #20252e; --edit-ink: #e0e6ef; }
@keyframes edit-status-pulse { to { opacity: .45; } }

.chapter-inline-editor {
  padding: 8px 0 24px;
  overflow-anchor: none;
}
.chapter-edit-title {
  margin: 0 0 12px;
  color: inherit;
  font-size: .9em;
  font-weight: 600;
  opacity: .7;
}
.chapter-edit-textarea {
  display: block;
  width: 100%;
  min-height: max(60vh, 420px);
  box-sizing: border-box;
  padding: 0;
  border: 0;
  border-radius: 0;
  outline: none;
  background: transparent;
  color: inherit;
  line-height: 1.8;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  overflow: hidden;
  resize: none;
  tab-size: 2;
}
.chapter-edit-textarea::selection { background: #76a9fa66; }

.day {
  :deep(.popup) {
    box-shadow:
      0 2px 4px rgba(0, 0, 0, 0.12),
      0 0 6px rgba(0, 0, 0, 0.04);
  }

  :deep(.tool-icon) {
    border: 1px solid rgba(0, 0, 0, 0.1);
    margin-top: -1px;
    color: #000;

    .icon-text {
      color: rgba(0, 0, 0, 0.4);
    }
  }

  :deep(.chapter) {
    border: 1px solid #d8d8d8;
    color: #262626;
  }
}

.night {
  :deep(.popup) {
    box-shadow:
      0 2px 4px rgba(0, 0, 0, 0.48),
      0 0 6px rgba(0, 0, 0, 0.16);
  }

  :deep(.tool-icon) {
    border: 1px solid #444;
    margin-top: -1px;
    color: #666;

    .icon-text {
      color: #666;
    }
  }

  :deep(.chapter) {
    border: 1px solid #444;
    color: #666;
  }

  :deep(.popper__arrow) {
    background: #666;
  }
}

.chapter-wrapper.chapter-compact {
  padding: 0;

  .tool-bar {
    left: 0;
    width: calc(100% - var(--dsh-sidebar-width, 0px));
    margin-left: 0 !important;

    .tools {
      flex-direction: row;
      justify-content: space-between;

      .tool-icon {
        border: none;
      }
    }
  }

  .read-bar {
    right: var(--dsh-sidebar-width, 0px);
    width: calc(100% - var(--dsh-sidebar-width, 0px));
    margin-right: 0 !important;

    .tools {
      flex-direction: row;
      justify-content: space-between;
      padding: 0 15px;

      .tool-icon {
        border: none;
        width: auto;

        .iconfont {
          display: inline-block;
        }
      }
    }
  }

  .chapter {
    width: 100% !important;
    padding: 0 20px;
    box-sizing: border-box;
  }
}
</style>

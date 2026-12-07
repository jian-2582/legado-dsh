import type { ReaderChapter } from '@/utils/readerMedia'
import { mediaRequestUrl } from '@/utils/mediaProgress'
/** https://github.com/gedoor/legado/tree/master/app/src/main/java/io/legado/app/api */
/** https://github.com/gedoor/legado/tree/master/app/src/main/java/io/legado/app/web */

import type { webReadConfig } from '@/web'
import ajax from './axios'
import type { NotebookNote, NotebookPage, NotebookSave } from '@/notebook'
import {
  bindSourceApiTokenEndpoint,
  getSourceApiToken,
  requestSourceApiToken,
  sourceApiTokenWebSocketProtocols,
} from './sourceToken'
import type {
  BaseBook,
  Book,
  BookChapter,
  BookProgress,
  ReviewPage,
  ReviewSummary,
  SeachBook,
} from '@/book'
import type { BookSoure, Source } from '@/source'
import type { SourceCheckState } from '@/utils/sourceCheckState'
import type { ExploreKind, ExplorePage, ExploreSource } from '@/explore'

export type LeagdoApiResponse<T> = {
  isSuccess: boolean
  errorMsg: string
  data: T
}

export type LegacyReviewSession = {
  id: string
  nonce: string
}

export type ChapterEditSession = { editId: string; title: string; content: string }

export let legado_http_entry_point = ''
export let legado_webSocket_entry_point = ''

let wsOnError: typeof WebSocket.prototype.onerror = () => {}
let wsOnMessage: typeof WebSocket.prototype.onmessage = () => {}
export const setWebsocketOnMessage = (callback: typeof wsOnMessage) =>
  (wsOnMessage = callback)
export const setWebsocketOnError = (callback: typeof wsOnError) => {
  //WebSocket.prototype.onerror = callback
  wsOnError = callback
}

export const setApiEntryPoint = (
  http_entry_point: string,
  webSocket_entry_point: string,
) => {
  const nextHttpEntryPoint = new URL(http_entry_point).toString()
  bindSourceApiTokenEndpoint(nextHttpEntryPoint)
  legado_http_entry_point = nextHttpEntryPoint
  legado_webSocket_entry_point = new URL(webSocket_entry_point).toString()
  ajax.defaults.baseURL = legado_http_entry_point
}

// 书架API
// Http
const getReadConfig = async (http_url = legado_http_entry_point) => {
  const { data } = await ajax.get<LeagdoApiResponse<string>>('getReadConfig', {
    baseURL: http_url.toString(),
    timeout: 3000,
  })
  if (data.isSuccess) {
    try {
      return JSON.parse(data.data) as webReadConfig
    } catch {}
  }
}
const saveReadConfig = (config: webReadConfig) =>
  ajax.post<LeagdoApiResponse<string>>('saveReadConfig', config)

/** @deprecated: 使用`API.saveBookProgressWithBeacon`以确保在页面或者直接关闭的情况下保存进度 */
const saveBookProgress = (bookProgress: BookProgress) =>
  ajax.post('saveBookProgress', bookProgress)

/**主要在直接关闭浏览器情况下可靠发送书籍进度 */
const saveBookProgressWithBeacon = (bookProgress: BookProgress) => {
  if (!bookProgress) return
  // 常规请求可能会被取消 使用Fetch keep-alive 或者 navigator.sendBeacon
  navigator.sendBeacon(
    new URL('saveBookProgress', legado_http_entry_point),
    JSON.stringify(bookProgress),
  )
}

const getNotebookNotes = (bookUrl = '', query = '', offset = 0, signal?: AbortSignal) =>
  ajax.get<LeagdoApiResponse<NotebookPage>>('getNotebookNotes', {
    params: { url: bookUrl || undefined, query, offset, limit: 40, _: Date.now() }, signal,
  })
const saveNotebookNote = (note: NotebookSave) =>
  ajax.post<LeagdoApiResponse<NotebookNote>>('saveNotebookNote', note)
const deleteNotebookNote = (note: Pick<NotebookNote, 'time' | 'revision'>) =>
  ajax.post<LeagdoApiResponse<boolean>>('deleteNotebookNote', { time: note.time, revision: note.revision })

const openChapterEdit = (bookUrl: string, chapterIndex: number) =>
  ajax.get<LeagdoApiResponse<ChapterEditSession>>('openChapterEdit', { params: { url: bookUrl, index: chapterIndex } })
const saveChapterEdit = (editId: string, content: string) =>
  ajax.post<LeagdoApiResponse<boolean>>('saveChapterEdit', { editId, content })

const getBookShelf = () => ajax.get<LeagdoApiResponse<Book[]>>('getBookshelf')

const getChapterList = (/** @type {string} */ bookUrl: string) =>
  ajax.get<LeagdoApiResponse<BookChapter[]>>(
    'getChapterList?url=' + encodeURIComponent(bookUrl),
  )

let contentRequestId = 0
const getBookContent = (
  /** @type {string} */ bookUrl: string,
  /** @type {number} */ chapterIndex: number,
  signal?: AbortSignal,
) =>
  ajax.get<LeagdoApiResponse<string>>(
    'getBookContent?url=' +
      encodeURIComponent(bookUrl) +
      '&index=' +
      chapterIndex,
    { signal, params: { _: `${Date.now()}-${++contentRequestId}` } },
  )

const getReaderChapter = (bookUrl: string, chapterIndex: number, signal?: AbortSignal) =>
  ajax.get<LeagdoApiResponse<ReaderChapter>>('getReaderChapter', {
    params: { url: bookUrl, index: chapterIndex, _: `${Date.now()}-${++contentRequestId}` }, signal,
  })
const getReaderMediaUrl = (token: string, source: string) =>
  mediaRequestUrl(legado_http_entry_point, token, source)
const closeReaderMedia = (token: string) => {
  const url = new URL('closeReaderMedia', legado_http_entry_point)
  url.searchParams.set('token', token)
  void fetch(url, { method: 'POST', keepalive: true }).catch(() => {})
}

export type SearchChapterContent = { index: number; title: string; content?: string | null; error?: string | null }

const getBookContentForSearch = (bookUrl: string, indexes: number[], replace: boolean, signal: AbortSignal) =>
  ajax.get<LeagdoApiResponse<SearchChapterContent[]>>('getBookContentForSearch', {
    params: { url: bookUrl, indexes: indexes.join(','), replace },
    signal,
    timeout: 15000,
  })

const getReviewSummary = (bookUrl: string, chapterIndex: number) =>
  ajax.get<LeagdoApiResponse<ReviewSummary>>('getReviewSummary', {
    params: { url: bookUrl, index: chapterIndex },
  })

const getReviewDetail = (
  bookUrl: string,
  chapterIndex: number,
  paraIndex: number,
  paraData: string,
  page: number,
  cursor?: string | null,
) =>
  ajax.get<LeagdoApiResponse<ReviewPage>>('getReviewDetail', {
    params: {
      url: bookUrl,
      index: chapterIndex,
      paraIndex,
      paraData,
      page,
      cursor: cursor || undefined,
    },
  })

const getReviewReplies = (
  bookUrl: string,
  chapterIndex: number,
  paraIndex: number,
  paraData: string,
  reviewId: string,
  page: number,
) =>
  ajax.get<LeagdoApiResponse<ReviewPage>>('getReviewReplies', {
    params: {
      url: bookUrl,
      index: chapterIndex,
      paraIndex,
      paraData,
      reviewId,
      page,
    },
  })

const openLegacyReview = (
  bookUrl: string,
  chapterIndex: number,
  src: string,
) =>
  ajax.post<LeagdoApiResponse<LegacyReviewSession>>('openLegacyReview', {
    url: bookUrl,
    index: chapterIndex,
    src,
  })

const runLegacyReview = (id: string, script: string) =>
  ajax.post<LeagdoApiResponse<string>>('runLegacyReview', { id, script })

const getLegacyReviewPageUrl = (session: LegacyReviewSession) => {
  const url = new URL('legacyReviewPage', legado_http_entry_point)
  url.searchParams.set('id', session.id)
  url.searchParams.set('nonce', session.nonce)
  return url.toString()
}

// 发现分类与联网由手机书源引擎执行。
const getExploreSources = (signal?: AbortSignal) =>
  ajax.get<LeagdoApiResponse<ExploreSource[]>>('getExploreSources', { signal })
const getExploreKinds = (sourceUrl: string, signal?: AbortSignal) =>
  ajax.get<LeagdoApiResponse<ExploreKind[]>>('getExploreKinds', {
    params: { sourceUrl }, signal, timeout: 50_000,
  })
const exploreBooks = (sourceUrl: string, url: string, page: number, signal?: AbortSignal) =>
  ajax.get<LeagdoApiResponse<ExplorePage>>('exploreBooks', {
    params: { sourceUrl, url, page }, signal, timeout: 50_000,
  })

// Search exactly one saved source, using the same native rule/JS engine as Android.
const searchSourceBooks = (sourceUrl: string, key: string, page: number, signal?: AbortSignal) =>
  ajax.get<LeagdoApiResponse<ExplorePage & { sourceName: string }>>('searchSourceBooks', {
    params: { sourceUrl, key, page }, signal, timeout: 50_000,
  })

// webSocket
const search = (
  searchKey: string,
  token: string | undefined,
  onReceive: (data: SeachBook[]) => void,
  onFinish: () => void,
  onAuthFailure?: () => void,
) => {
  let handshakeFailureReported = false
  const reportHandshakeFailure = () => {
    if (handshakeFailureReported) return
    handshakeFailureReported = true
    onAuthFailure?.()
  }
  const socket = new WebSocket(
    new URL('searchBook', legado_webSocket_entry_point),
    sourceApiTokenWebSocketProtocols(token),
  )
  socket.onerror = event => {
    reportHandshakeFailure()
    wsOnError?.call(socket, event)
  }

  socket.onopen = () => {
    socket.send(
      JSON.stringify({
        key: searchKey,
      }),
    )
  }
  socket.onmessage = event => {
    try {
      onReceive(JSON.parse(event.data))
      wsOnMessage?.call(socket, event)
    } catch {
      onFinish()
    }
  }

  socket.onclose = event => {
    if (event.code === 1008) reportHandshakeFailure()
    onFinish()
  }
}

const saveBook = (book: BaseBook) =>
  ajax.post<LeagdoApiResponse<string>>('saveBook', book)
const deleteBook = (book: BaseBook) =>
  ajax.post<LeagdoApiResponse<string>>('deleteBook', book)

const isBookSource = /bookSource/i.test(location.href)

// 源编辑API
// Http
const getSources = async () => {
  if (!isBookSource) return ajax.get('getRssSources')
  const response = await ajax.get('getBookSourcesForManagement')
  if (response.data.isSuccess) {
    const { sources, states } = response.data.data
    useSourceStore().rememberDeviceSources(sources, states)
    response.data.data = sources
  }
  return response
}

const getBookSourceCheckStates = () => ajax.get<LeagdoApiResponse<{
  states: SourceCheckState[]; sessionToken: string | null
}>>('getBookSourceCheckStates')
const startBookSourceCheck = (sources: Source[], keyword: string) =>
  ajax.post<LeagdoApiResponse<{sessionToken: string; sourceRevisions: Record<string, string>}>>(
    'startBookSourceCheck', { sources, keyword })
const stopBookSourceCheck = (sessionToken: string) =>
  ajax.post<LeagdoApiResponse<string>>('stopBookSourceCheck', { sessionToken })

const refreshSavedCheckStates = async (sources: Source[]) => {
  const store = useSourceStore()
  store.invalidateCheckSources(sources)
  try {
    const urls = sources.map(source => (source as BookSoure).bookSourceUrl)
    const { data } = await ajax.get('getBookSourcesForManagement', { params: { urls: JSON.stringify(urls) } })
    if (data.isSuccess) store.rememberSavedSources(data.data.sources, data.data.states)
  } catch {
    // A failed metadata refresh must not report an already committed source save as failed.
  }
}

const saveSource = (data: Source) =>
  isBookSource
    ? ajax.post<LeagdoApiResponse<string>>('saveBookSource', data).then(async response => {
      if (response.data.isSuccess) await refreshSavedCheckStates([data])
      return response
    })
    : ajax.post<LeagdoApiResponse<string>>('saveRssSource', data)

const saveJsSource = (script: string, openedSourceUrl?: string) =>
  ajax.post<LeagdoApiResponse<BookSoure>>('saveJsSource', script, {
    params: { openedSourceUrl },
    headers: { 'Content-Type': 'text/plain; charset=utf-8' },
  }).then(async response => {
    if (response.data.isSuccess) await refreshSavedCheckStates([response.data.data])
    return response
  })

const saveSources = (data: Source[]) =>
  isBookSource
    ? ajax.post<LeagdoApiResponse<Source[]>>('saveBookSources', data).then(async response => {
      if (response.data.isSuccess) await refreshSavedCheckStates(response.data.data)
      return response
    })
    : ajax.post<LeagdoApiResponse<Source[]>>('saveRssSources', data)

const deleteSource = (data: Source[]) =>
  isBookSource
    ? ajax.post<LeagdoApiResponse<string>>('deleteBookSources', data)
    : ajax.post<LeagdoApiResponse<string>>('deleteRssSources', data)

// webSocket
const debug = async (
  /** @type {string} */ sourceUrl: string,
  /** @type {string} */ searchKey: string,
  /** @type {(data: string) => void} */ onReceive: (data: string) => void,
  /** @type {() => void} */ onFinish: () => void,
) => {
  const token = getSourceApiToken() || (await requestSourceApiToken())
  const url = new URL(
    `${isBookSource ? 'bookSource' : 'rssSource'}Debug`,
    legado_webSocket_entry_point,
  )

  const socket = new WebSocket(url, sourceApiTokenWebSocketProtocols(token))
  socket.onerror = event => {
    wsOnError?.call(socket, event)
  }
  socket.onopen = () => {
    socket.send(
      JSON.stringify({
        tag: sourceUrl,
        key: searchKey,
      }),
    )
  }
  socket.onmessage = event => {
    onReceive(event.data)
    wsOnMessage?.call(socket, event)
  }

  socket.onclose = () => {
    onFinish()
  }
}

/**
 * 从阅读获取需要特定处理的书籍封面
 * @param {string} coverUrl
 */
const getProxyCoverUrl = (coverUrl: string) => {
  if (coverUrl.startsWith(legado_http_entry_point)) return coverUrl
  return new URL(
    'cover?path=' + encodeURIComponent(coverUrl),
    legado_http_entry_point,
  ).toString()
}
/**
 * 从阅读获取需要特定处理的图片
 * @param {string} bookUrl
 * @param {string} src
 * @param {number|`${number}`} width
 */
const getProxyImageUrl = (
  bookUrl: string,
  src: string,
  width: number | `${number}`,
) => {
  if (src.startsWith(legado_http_entry_point)) return src
  return new URL(
    'image?path=' +
      encodeURIComponent(src) +
      '&url=' +
      encodeURIComponent(bookUrl) +
      '&width=' +
      width,
    legado_http_entry_point,
  ).toString()
}

export default {
  getNotebookNotes,
  saveNotebookNote,
  deleteNotebookNote,
  openChapterEdit,
  saveChapterEdit,
  getReaderChapter,
  getReaderMediaUrl,
  closeReaderMedia,
  getExploreSources,
  getExploreKinds,
  exploreBooks,
  searchSourceBooks,
  getReadConfig,
  saveReadConfig,
  saveBookProgress,
  saveBookProgressWithBeacon,
  getBookShelf,
  getChapterList,
  getBookContent,
  getBookContentForSearch,
  getReviewSummary,
  getReviewDetail,
  getReviewReplies,
  openLegacyReview,
  runLegacyReview,
  getLegacyReviewPageUrl,
  search,
  saveBook,
  deleteBook,

  getSources,
  getBookSourceCheckStates,
  startBookSourceCheck,
  stopBookSourceCheck,
  saveSources,
  saveSource,
  saveJsSource,
  deleteSource,
  debug,

  getProxyCoverUrl,
  getProxyImageUrl,
}

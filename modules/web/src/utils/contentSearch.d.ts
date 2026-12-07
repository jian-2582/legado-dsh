export const SEARCH_RESULT_LIMIT: number
export type SearchScope = 'all' | 'down' | 'up'
export type SearchAnchor = {
  position: number
  fingerprint: string
  before: string
  after: string
}
export type ReadingSearchAnchor = SearchAnchor & { chapterIndex: number }
export type ContentSearchHit = SearchAnchor & {
  chapterIndex: number
  chapterTitle: string
  length: number
  tail: string
  excerptBefore: string
  excerptMatch: string
  excerptAfter: string
}
export type ChapterSearchMatch = Omit<
  ContentSearchHit,
  'chapterIndex' | 'chapterTitle'
>
export type SearchResponse = {
  matches: ChapterSearchMatch[]
  truncated: boolean
}
export function textFingerprint(text: string): string
export function makeSearchAnchor(text: string, position: number): SearchAnchor
export function resolveSearchAnchor(
  text: string,
  anchor: SearchAnchor,
): number | null
export function orderedSearchChapters<T extends { index: number }>(
  chapters: T[],
  scope: SearchScope,
  currentIndex: number,
): T[]
export function searchChapterText(input: {
  text: string
  query: string
  regex: boolean
  scope?: SearchScope
  anchor?: SearchAnchor
  limit?: number
}): SearchResponse

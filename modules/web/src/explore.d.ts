import type { SeachBook } from './book'

export type ExploreSource = {
  bookSourceUrl: string
  bookSourceName: string
  bookSourceGroup?: string
}
export type ExploreKind = {
  title: string
  url?: string
  type?: string
  children?: ExploreKind[]
}
export type ExploreCategory = {
  id: string
  title: string
  label: string
  url: string
}
export type ExplorePage = {
  books: SeachBook[]
  page: number
  hasMore: boolean
  truncated: boolean
}

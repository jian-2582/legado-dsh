export type NotebookNote = {
  time: number
  bookName: string
  bookAuthor: string
  chapterIndex: number
  chapterPos: number
  chapterName: string
  bookText: string
  content: string
  bookUrl: string | null
  revision: string
}
export type NotebookPage = { items: NotebookNote[]; total: number; offset: number; limit: number }
export type NotebookSeed = {
  bookUrl: string
  chapterIndex: number
  chapterPos: number
  chapterName: string
  bookText: string
}
export type NotebookSave = {
  time?: number
  revision?: string
  bookUrl?: string
  chapterIndex?: number
  chapterPos?: number
  bookText: string
  content: string
}

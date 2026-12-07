export type ReaderMedia = { token: string; url: string; mime: string }
export type ReaderVideo = ReaderMedia
export type ReaderChapter = {
  kind: 'text' | 'manga' | 'video' | 'audio'
  index: number
  title: string
  isVolume: boolean
  content?: string
  images?: string[]
  video?: ReaderVideo
  audio?: ReaderMedia
}

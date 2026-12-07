export type DshReadingContext = {
  bookUrl: string; name: string; author: string; origin?: string; chapterIndex: number; chapterTitle: string; selection: string
}
export function dshGatewayUrl(httpEndpoint: string, websocketEndpoint: string, path: string, fallbackPort: number): string
export function dshReadingContext(book: {bookUrl: string; name?: string; author?: string; origin?: string}, chapter?: {index: number; title: string}, selection?: string): DshReadingContext | null

export function createDshContentRefresh(options: {
  canRefresh: () => boolean
  refresh: (signal: AbortSignal, isCurrent: () => boolean) => Promise<void>
  onError?: (error: unknown) => void
}): { request(): void; resume(): void; dispose(): void }

export type DshSelectionAction = 'explain' | 'translate' | 'polish' | 'ask'
export function readDshSelection(selection: Selection | null, catalog: {index: number; title: string}[]): {text: string; catalogIndex: number} | {error: string} | null
export function dshSelectionPrompt(action: DshSelectionAction, context: DshReadingContext | null): string

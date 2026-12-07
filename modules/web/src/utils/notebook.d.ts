export const NOTEBOOK_QUOTE_LIMIT: number
export const NOTEBOOK_CONTENT_LIMIT: number
export function notebookValidation(quote: string, content: string): string
export function notebookDraftKey(endpoint: string, bookUrl: string, time?: number): string
export function notebookQuotePosition(text: string, quote: string, position?: number): number | null

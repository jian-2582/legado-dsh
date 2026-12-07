import type { ExploreCategory, ExploreKind } from '@/explore'
import type { SeachBook } from '@/book'
export function flattenExploreKinds(kinds: ExploreKind[]): {
  categories: ExploreCategory[]
  unsupported: number
}
export function mergeExploreBooks(
  current: SeachBook[],
  incoming: SeachBook[],
  limit?: number,
): SeachBook[]

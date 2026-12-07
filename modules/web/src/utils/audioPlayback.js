/** Keep persisted speed and seek positions valid before assigning HTMLMediaElement properties. */
export function audioRate(value) {
  const rate = Number(value)
  return [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3].includes(rate) ? rate : 1
}
export function audioSeekSeconds(position, delta, duration) {
  const target = (Number.isFinite(position) ? position : 0) + (Number.isFinite(delta) ? delta : 0)
  return Math.max(0, Math.min(Number.isFinite(duration) ? Math.max(0, duration) : Infinity, target))
}

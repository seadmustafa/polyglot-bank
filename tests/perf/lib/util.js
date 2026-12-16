// Small helpers, kept here so the scripts load nothing from the network at run time.

/** A random v4 UUID. */
export function uuid() {
  return crypto.randomUUID()
}

/**
 * A random whole number between min and max, both included. The load only needs spread, but the
 * numbers feed amounts and ids, so they come from the platform's secure generator all the same.
 */
export function between(min, max) {
  const word = new Uint32Array(1)
  crypto.getRandomValues(word)
  return min + (word[0] % (max - min + 1))
}

/** A random element of a non-empty array. */
export function pick(items) {
  return items[between(0, items.length - 1)]
}

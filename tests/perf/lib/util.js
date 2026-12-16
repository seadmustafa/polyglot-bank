// Small helpers, kept here so the scripts load nothing from the network at run time.

/** A random v4 UUID. */
export function uuid() {
  return crypto.randomUUID()
}

/** A random whole number between min and max, both included. */
export function between(min, max) {
  return min + Math.floor(Math.random() * (max - min + 1))
}

/** A random element of a non-empty array. */
export function pick(items) {
  return items[between(0, items.length - 1)]
}

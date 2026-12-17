// Load profiles shared by the scripts. PROFILE picks one: "smoke" proves the script works,
// "ci" is the pull request gate (a few minutes on a shared runner), "full" is the nightly run.
export const PROFILE = __ENV.PROFILE || 'ci'

const KNOWN = ['smoke', 'ci', 'full']
if (!KNOWN.includes(PROFILE)) {
  throw new Error(`PROFILE must be one of ${KNOWN.join(', ')}, not "${PROFILE}"`)
}

/** Picks the value for the current profile. */
export function byProfile(values) {
  return values[PROFILE]
}

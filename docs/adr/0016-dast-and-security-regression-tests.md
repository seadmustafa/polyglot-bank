# 16. DAST as an authenticated customer, and security findings pinned by tests

- Status: Accepted
- Date: 2026-12-16

## Context

The bank already reads its own code for weaknesses (CodeQL, Semgrep, gosec, bandit, Checkov,
Trivy, gitleaks). Phase 5 asks for dynamic testing and a penetration test report. Two traps are
common. A scanner pointed at a sign-in page tests only the sign-in page, because everything behind
it answers 401. And a pentest report is a snapshot: its findings are fixed once and silently come
back later because nothing checks them.

The bank has no budget for an external penetration test in this phase, and saying otherwise would
mislead anyone relying on the report.

## Decision

- **OWASP ZAP scans the running stack on every pull request, on main and weekly** (the DAST
  workflow, `scripts/dast.sh`), through the same nginx and gateway a browser uses: a baseline scan
  of the web app and an active API scan driven by the OpenAPI contract.
- **The scanner is a signed-in customer.** A Playwright helper signs a dedicated user in through
  the real authorization code flow and opens funded accounts. ZAP sends that session cookie and
  CSRF token on every request, and the script fails the run if the session did not survive the
  scan, so a green result can never mean "ZAP only saw 401s". The scan raises the per-customer
  rate limit; it never disables a control.
- **A small, explicit gate.** Any High risk alert fails the build, and so does any alert from a rule
  listed as `FAIL` in `platform/security/zap/rules.tsv`: the controls the bank relies on (cookie
  flags, framing and content-type headers, CSP, CORS, error disclosure). Ignoring a rule needs a
  reasoned line in that file, reviewed in a pull request.
- **Findings become tests.** `tests/e2e/tests/security.spec.ts` turns the review's checks into
  journeys that run with the other end-to-end tests: authentication on every customer route,
  defensive headers, cookie flags and no tokens in the browser, CSRF, access to another customer's
  accounts and transfers (IDOR), hostile input, idempotency and logout.
- **An honest report.** `docs/security/pentest-self-assessment.md` is labelled an internal
  self-assessment, not an independent penetration test. It lists method, tools, controls verified,
  findings with severity and status, and what was out of scope.

## Consequences

- The DAST and end-to-end workflows each add several minutes to a pull request. They run in
  parallel with the rest of CI.
- ZAP finds classes of bugs, not business-logic flaws; the IDOR and idempotency journeys cover the
  logic that matters most for a bank, and they grow with each new finding.
- An independent penetration test is still recommended before real customer money is involved; the
  self-assessment is its starting point, not its replacement.

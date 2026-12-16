# Dynamic application security testing (DAST)

OWASP ZAP attacks the running stack on every pull request, on main, and weekly with fresh rules
(the `DAST` workflow). It complements the static tools: those read the code, ZAP talks to the
system the way an attacker would, through the same nginx and gateway as a browser.

## What runs

`scripts/dast.sh` does three things against `http://localhost:5173`:

1. **Signs a scanner customer in.** A Playwright helper (`tests/e2e/tests/scanner-session.spec.ts`)
   creates a Keycloak user, signs in, verifies identity and opens two funded accounts. ZAP gets
   the session cookie and the CSRF token on every request through replacer rules, so it attacks
   the API as a customer, not just the sign-in wall. The script checks the session works before
   the scan and still works after it; a scan that lost its session fails.
2. **Baseline scan** of the web app: spider plus passive rules (headers, cookies, disclosure).
3. **API scan** of every operation in `contracts/openapi/public-api.v1.yaml`: active rules for
   injection (SQL, command, path traversal, XXE, SSTI), cross-site scripting, CRLF, buffer and
   format string tests, and the passive rules on every response. Sign-in, the callback and
   sign-out are left out: sign-out would end the scanner's session, and sign-in is rate limited
   by address. ZAP's OpenAPI import calls every operation once before the scan, and its URL
   exclusions do not cover that import, so the script hands ZAP a copy of the contract without
   those three operations (`dast-reports/api.yaml`) and keeps the exclusions as a second guard.
   The scan stops after 15 minutes (`ZAP_MAX_MINUTES`).

The workflow raises the gateway's per-customer rate limit (`RATE_LIMIT_PER_MINUTE`) for the scan,
so ZAP's thousands of requests are answered instead of refused with 429.

## The gate

- Any **High** risk alert fails the build.
- Rules marked `FAIL` in `platform/security/zap/rules.tsv` fail the build at any risk. They are
  controls the bank relies on (secure cookies, framing and content-type headers, CSP, no CORS
  wildcard, no error disclosure), so losing one is a regression.
- Everything else is a warning, kept in the `zap-reports` artifact and the job summary.

To silence a rule, add it to `rules.tsv` as `IGNORE` with a comment that says why, in the same
pull request that a reviewer approves. Do not widen the URL exclusions to make a finding go
away.

## Running it locally

```bash
make env && echo RATE_LIMIT_PER_MINUTE=100000 >> .env
make up-all
cd tests/e2e && pnpm install --frozen-lockfile && pnpm exec playwright install chromium && cd ../..
./scripts/dast.sh            # reports in dast-reports/
```

The findings ZAP and the review produced, and the regression tests that pin them down, are in
the [penetration test self-assessment](pentest-self-assessment.md).

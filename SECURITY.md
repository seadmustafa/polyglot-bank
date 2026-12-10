# Security policy

Polyglot Bank is a reference implementation, not a production bank. It is still built to be
secure, and reports are welcome.

## Reporting a vulnerability

Please **do not open a public issue**. Use GitHub's private vulnerability reporting:
**Security** tab → **Report a vulnerability**. Include the affected component, steps to reproduce
and the impact you expect.

You can expect an acknowledgement within 5 working days. Confirmed issues are fixed on `main`, and
the reporter is credited unless they prefer otherwise.

## Scope

In scope: code in this repository, its CI workflows and its container images.
Out of scope: third-party services it runs locally (Keycloak, Kafka, Vault and so on) unless the
issue is in how this repository configures them.

## What the project does to stay secure

- Every pull request runs CodeQL, Semgrep, gitleaks, Trivy, Checkov, hadolint, language-specific
  analysers and dependency audits; high or critical findings with a fix available fail the build.
- Container images are non-root, minimal, scanned, shipped with an SBOM and signed with cosign.
- Secrets never live in the repository; local secrets are generated into a git-ignored `.env`.
- Third-party GitHub Actions are pinned to full commit SHAs and kept current by Dependabot.

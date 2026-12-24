# Accessibility

Polyglot Bank's web app should be usable with a keyboard, a screen reader and zoom, and readable
in light and dark mode. The target is [WCAG 2.2](https://www.w3.org/TR/WCAG22/) level AA.
This page says what is in place, what is not, and how to report a barrier.

## What is in place

- The page declares its language (`lang="en"`) and works at any width down to a phone.
- Each card is a labelled `<section>` with a heading, so screen readers can list and jump
  between them; lists and figures carry their own labels.
- Loading states use `role="status"` and errors `role="alert"`, so they are announced.
- Controls are native buttons, links and form fields, so they work with a keyboard and assistive
  technology without custom handling.
- Colours follow the system's light or dark preference, and amounts use tabular figures so
  columns of money line up.

## Supported environments

The web app is tested in Chromium on desktop by the end-to-end suite. Current Firefox, Safari and
Edge are expected to work, but are not tested automatically.

## Known limitations

- **No automated accessibility checks yet.** No axe or Lighthouse scan runs in CI, so a
  regression would not fail the build.
- **No audit with assistive technology yet.** The app has not been tested end to end with a
  screen reader such as NVDA, JAWS or VoiceOver.
- **English only.** Text, dates and amounts are not localised.
- **Third-party screens are out of scope.** Keycloak's sign-in pages, and the Grafana and
  Mailpit consoles of the local platform, are tools with their own accessibility.

## Reporting a barrier

Open an issue with the
[accessibility template](https://github.com/seadmustafa/polyglot-bank/issues/new?template=accessibility.yml).
Say which page or control, what you expected, what happened, and which browser and assistive
technology you used. Accessibility reports are treated as bugs.

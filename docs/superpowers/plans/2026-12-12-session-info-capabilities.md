# Session Info Capabilities Implementation Plan

**Goal:** Claude Code, Codex and Pi share the MCP / skills / other tools layout, without counting MCP tools twice.

**Approved design:** The user approved the preceding conversation's proposal and requested implementation. MCP services contain expandable tool lists. Other tools exclude MCP tools. Missing inventories remain unknown, never empty or inferred from past calls. Skills retain descriptions and locations. Existing refresh and close behavior stays intact.

**Architecture:** Extract a pure presentation builder from SessionInfoTool. Extend InfoRow with an optional child InfoPage and reuse the existing section renderer for service tools. Pi's reported active tools are the source of its inventory; investigate other existing session sources without launching replacement sessions or treating configuration as connection status.

**Tech Stack:** Kotlin, existing Swing / IntelliJ Platform 262 components, JUnit 4.

## Constraints

- No new dependency or polling; use current session snapshots and refresh.
- All visible strings go into every message bundle.
- Keep configured service status separate from invocation counts and tool inventory.
- Keep unknown distinct from a reported empty list.
- Source-reading tests reuse SourceCode and existing Gradle source inputs.

## Review Focus

- Unknown inventories and legitimate empty inventories must differ.
- External MCP services in reported tools must not be discarded.
- Refresh must remove withdrawn tools and retain fold state.
- Search must find tools beneath services and restore folding after clearing.
- Long tool names, failure rows and unreadable data must remain usable.

## Steps

- [x] Add focused builder and UI tests for all three agents and the review cases.
- [x] Implement shared grouping and nested tool lists; wire the real panel entry.
- [x] Update translations and documentation; check existing promotional scenes.
- [x] Run focused tests, IDE inspections, build, broader regression tests and platform verification where applicable.
- [x] Record actual coverage and limits, including lack of live CLI verification.

## Verification Notes

- The existing terminal integration has no verified current-session full tool inventory source for Claude/Codex. Their SDK/app-server interfaces are not attached to these terminal sessions; the UI reports unknown rather than launching another process and substituting its inventory.
- Pi's list is the latest reported model declaration set, not every deferred or indirectly callable tool. The scope is documented and available on tool headers.
- A 300-tool reporter test reproduced the old 256-item truncation; the reporter now preserves the list through parsing and panel grouping.
- New behavioral tests reproduced missing invocation counts on discovered services, unfiltered collapsed search summaries, and long tool labels escaping the container. Each was fixed and the focused suite passed.
- Real Swing previews cover Claude, Codex and Pi at widths 420, 500 and 700. They are generated in `build/ui-preview/session-info-*.png`; these are component previews, not live CLI sessions.
- IDE code inspections reported no errors and the IDE build succeeded. Message-bundle inspections timed out; the full bundle tests and a separate unique/nonempty-key check cover all ten locales.
- Full regression: 4048 tests, 3962 passed, 86 skipped, zero failures/errors. One old source assertion explicitly forbade MCP tool lists; it was updated to preserve decoupling while asserting the newly approved shared grouping.
- `./gradlew test verifyPlugin` completed tests and packaging, but its verifier initialization failed with a JetBrains repository TLS handshake error.
- The same local verifier was then run directly with `check-plugin -offline` against the packaged `build/distributions/imux-1.5.13.zip`, `.verify/ides/installed-idea` (IU-262.10315.125) and `.verify/ides/IU-263.6800.24`. It exited 0; both verdicts are Compatible, with 1 deprecated, 440 experimental and 2 internal API usages, none classified as compatibility blockers.
- Offline reports: `build/verification-2026-12-12 at 13.09.22/`; log: `build/reports/plugin-verifier-offline.log`.
- No installation into the running IDE and no live end-to-end CLI clicking was performed.

## Delivery Checklist

- Entry: session-info is wired through the terminal's top-right tool strip. Session list double-click/context menu, terminal context menu, navigation line and Settings do not expose this popup and are not involved.
- Conversational triggers and phone bridge: not involved; no command, phone notification, binding or transport behavior changes.
- CLI coverage: Claude/Codex show unavailable inventories without false counts; Pi groups the latest declared-tool snapshot. All three share the same pages, skill rendering and unknown/empty semantics.
- Platforms: no process probes, path dialects or command construction changed. The reporter modification uses platform-independent JavaScript.
- Languages: ten bundles updated. Prompt resources are not involved.
- Docs/promotion: README and guide updated; plugin.xml descriptions and current marketplace/promo scenes remain valid, with the audit recorded in their documentation.
- Entry/exit and state: nested groups expand/collapse, search restores previous folds, refresh removes withdrawn tools and preserves chosen folds. Existing popup close/session-switch and refresh/retry tests pass.
- Pairing/injection switches, scheduled-review cancellation, phone binding/unbinding, closed-tab/offline-session restoration and connection/startup retries are not involved.

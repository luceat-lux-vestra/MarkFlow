# MarkFlow deterministic visual goldens

Issue #339 owns these baselines.

Each `.svg` golden is a text, reviewable wrapper around one exact PNG originally captured from the
reviewed IDEA 2026.2.3 / Xvfb visual environment. Those pixels remain a historical reference and are
not relabeled as 263. Stable IDEA 2026.3 acceptance records and reviews its own exact environment
identity, then compares its fresh editor-only capture with the retained reference; any material drift
requires a fresh reviewed 2026.3 baseline. Failures retain expected/actual/diff artifacts.

Rules:

- CI never updates these files.
- A baseline update requires a reviewed user-visible explanation.
- The historical 262 identity remains in `environment.txt`; stable 263 acceptance uses the separately reviewed `environment-2026.3.txt` captured from Starter Driver E2E run `44093118250` on actual `IU-263.7307.200`, and must match it exactly before image comparison.
- Two independent stable-263 runs (`44093118250` and `44096108201`) reproduced the environment identity and structure-list geometry byte-for-byte. Comparing their actual 263 captures with the unchanged strict comparator produced 134 differing pixels for typography, 143 for structure, and 143 for code (all <= the 183-pixel allowance); the capture is therefore reproducible enough to become the reviewed 263 authority.
- Materially changed 263 baselines live under `2026.3/<case>.svg`; typography, structure, and code use those versioned rasters. Derived/resources previously used the retained root reference because both real-263 runs stayed within the existing strict tolerance; #657 removes that fallback and requires all five versioned rasters.
- The original 2026.3 typography/code raster import comes from exact visual artifact `14332904986` / run `44096108201`, source SHA `a70a70ee2e3c1854ab9e7d599d1781fd3929e4f2`, and actual `IU-263.7307.200`; do not overwrite or relabel the retained 262 goldens.
- The 2026.3 **typography** raster was intentionally re-baselined for #637/#545 from exact visual artifact `14778724402` / run `45085435682`, source SHA `b6aed870a1c580e1b6f76b525bc33fdcdbe63bc8`, actual `IU-263.7307.200`. Review confirmed the single production Heading policy restores a clear H1/H2/H3 and Setext hierarchy with readable editor-relative vertical rhythm under the current LAF font family. Only `2026.3/typography.svg` changed; comparator thresholds, root historical goldens, and the other 2026.3 case goldens remain unchanged.
- The 2026.3 **structure** raster was intentionally re-baselined for #628 from exact visual artifact `14742194357` / run `44992286652`, source SHA `78f21f42646500ef6caa7eeddb2788af3d1c51de`, actual `IU-263.7307.200`. Review confirmed the new pixels reflect the intended compact list rhythm, current-LAF task checkbox treatment, and editor-relative thematic rule; structure-list geometry remained valid, allocated, and lexically ordered, with no Trial/Got-It overlay in the captured editor raster.
- Per-channel noise tolerance is narrow and the allowed changed-pixel ratio is bounded.
- Source/fidelity and semantic/runtime assertions remain separate proof layers.
- Expected/actual/diff artifacts are retained by the visual workflow for diagnosis.

## #657 current-GA migration candidate

Reviewed artifact `15329759562` / Build `46312269163` / visual job `141501832194`, source `5b31c1edbcbba9180a5d1f4d4234466ce0192215`, ZIP SHA-256 `08283ace1f9121fd245d698f95a3350f788e2f05d3448287278f9ddd2d7d9237`, plugin SHA-256 `ce2b69c2e088f201c6bd2365bcecb92e7e813a8e4f7a0cc0b851b496cf16ed73`. Actual IDEA IU-263.7307.200, Ubuntu 26.04 ARM64, Liberation Sans hash `075e71be4c58beda172ecb574a799308f04c3d054c6a5b7434954d3b0f1b28d8`, fontconfig 2.17.1, FreeType 2.14.2+dfsg-1ubuntu0.2. All five full-frame images and diffs were independently reviewed: typography 291, structure 112, code 218, derived 238, resources 249 differing pixels (limit 183). Changes are localized to glyph raster, caret phase and minor edge pixels; no content/layout regression observed. Structure passed and is unchanged. Import only the four exact reviewed candidate SVGs; historical root rasters and environment identities remain unchanged. All five versioned goldens are mandatory. Comparator, tolerances, semantic checks, capture envelope and mandatory gates remain unchanged. This is a candidate pending fresh exact-head CI, not a claim of reproducibility or release acceptance.

## #645 / #649 blockquote chrome candidate

Reviewed exact visual artifact `15837200286`, Build `47322364741`,
visual job `145006166464`, source `b09c5e24bda685b006c380c87000d91a5985fb6c`.

- ZIP SHA-256: `067a23214f3a20ebac822099c18aaa66dba447968ba082f5b9dec9261568e1eb`
- Plugin SHA-256: `17204c49874e68e030e63169b362a00ccb6e95f3cfbaee7ef43a6fdca5259afd`
- SVG SHA-256: `5287027c4bbd2e069c4a347eec43a27bd697e333737a1c07afbd20d87719b6e6`
- IDEA IU-263.7307.200
- Ubuntu 26.04 ARM64, ubuntu26-arm64/20261129.201.1
- Liberation Sans SHA-256: `075e71be4c58beda172ecb574a799308f04c3d054c6a5b7434954d3b0f1b28d8`
- Fontconfig 2.17.1, FreeType 2.14.2+dfsg-1ubuntu0.2
- Native EGL confirmed.

Independent ZIP integrity, embedded PNG identity and full-frame
comparison verified. Changed-pixel counts: typography 36,
structure 46525, code 46, derived 0, resources 0; limit 183.

The reviewed structure raster reflects intended blockquote bar,
padding and height changes. Subsequent list/table/text move together,
without obvious clipping or missing content in the representative
capture. Live evidence records document modification stamp zero,
one blockquote inlay, three list inlays, two task rows and one table.

Only the exact reviewed structure candidate is imported.
Other goldens, comparator, tolerance, font/environment authority
and semantic/runtime assertions remain unchanged.

All five Starter shards and the Starter Gate passed on the capture
HEAD. Build artifact finalization failed after successful Gradle build.
Fresh exact-HEAD CI and review remain mandatory.
This is not owner-manual acceptance or release approval.

## #645 / #666 shared code chrome candidate

Reviewed exact visual artifact `15840137822`, Build `47332945066`,
visual job `145042081032`, source `8a674f54223aa7fd194c126832d017736d4a3741`.

- ZIP SHA-256: `b23da872ea00b6086afe5cdb3652d6f982ef0028914a2a7966f7bf13536dfd8b`
- Plugin SHA-256: `447ba4fdd14fc99160067f30bfcf5e92c1c1b2a31e0ac2066d911b242c775d5b`
- SVG SHA-256: `ae56d444d6caf0290d428df2f47725b51f185a8632a3808f448ab952ca7390f0`
- IDEA IU-263.7307.200
- Ubuntu 26.04 ARM64, ubuntu26-arm64/20261129.201.1
- Liberation Sans SHA-256: `075e71be4c58beda172ecb574a799308f04c3d054c6a5b7434954d3b0f1b28d8`
- Fontconfig 2.17.1, FreeType 2.14.2+dfsg-1ubuntu0.2
- Native EGL confirmed.

Independent ZIP integrity, embedded PNG identity and full-frame
comparison verified. Differing-pixel counts using the unchanged
comparator: typography 141, structure 36, code 18247,
derived 0, resources 46; limit 183 per case.

The reviewed code raster reflects intentional editor-derived
fenced and indented code chrome changes. Both cards use wider
content geometry, with revised margins, padding and header height.
The representative code lines, language label and trailing
paragraph remain readable, without obvious clipping or missing
content. Minor caret variation is also present.

All five Starter Driver shards, Native Runtime gate, compilation,
tests, plugin verification and hardening passed on the capture
HEAD. The code raster mismatch is the sole primary CI failure.

Import only the exact reviewed 2026.3 code candidate.
All other versioned and historical goldens, comparator,
tolerances, font/environment authority, source/runtime assertions
and mandatory gates remain unchanged.

Fresh exact-HEAD CI and review remain mandatory.
This is not owner-manual acceptance or release approval.

## #645 / #667 shared table geometry candidate

Reviewed exact visual artifact `15900755740`, Build `47445723901`,
visual job `145435802131`, capture source `aa8aa60666ee8fe2012d8630f8ae4a1f51904312`.

- ZIP SHA-256: `400d7e5ae71b0b72d2b7cd689b98d34bbd306680049e19ffb1f225c83a9e9811`
- Plugin SHA-256: `8412c2d5d81264b5da52a7bdbcc1cb958971693b4f4d847b487f1929c48a71f2`
- SVG SHA-256: `841fa22387c109bee5c2470c9452994d1642839cb098de1e4d8f8c931492b221`
- IDEA IU-263.7307.200; 1200x760, Islands Light, Inter 13, scale 1.0
- Ubuntu 26 ARM64, ubuntu26-arm64/20261129.201.1
- Liberation Sans SHA-256: `075e71be4c58beda172ecb574a799308f04c3d054c6a5b7434954d3b0f1b28d8`
- Fontconfig 2.17.1, FreeType 2.14.2+dfsg-1ubuntu0.2; native EGL confirmed.

Independent ZIP integrity, embedded PNG identity and full-frame comparison
verified. Differing-pixel counts using the unchanged comparator: typography 46,
structure 10791, code 0, derived 46, resources 0; limit 183 per case.

The representative table is slightly wider and taller with evenly spaced rows,
visible borders and readable labels in all six cells. The trailing paragraph
moves down with the grid; preceding list and blockquote remain visually stable
apart from minor caret variation. This is intentional editor-derived table
geometry, not a claim of full theme, DPI, overflow or owner-manual acceptance.

The capture HEAD passed Build, Test, native evidence and all five Starter
shards. The structure mismatch was its only primary CI failure. The import
uses the reviewed historical capture, not a capture of the consolidated HEAD.
The table implementation and previous baseline are unchanged relative to the
capture composition, but main has advanced in CI, fixture setup and dependencies.
Fresh applicable exact-HEAD CI is mandatory on the consolidated candidate.

Only the versioned structure raster is replaced. Other goldens, comparator,
tolerance, environment authority and source/runtime assertions are unchanged.
This is not release approval.

## #757 Mermaid 13.0.0 default theme candidate

Reviewed exact visual artifact `18154334444`, Build `52544553796`,
visual job `162572240394`, capture source `da748adc5104e84464e999ac0b091b9ffde24624`.

- ZIP/archive SHA-256: `bb422a458bc09eaa175cb35f512cf4dbd2d20d53cb8c59e91fe330728fb49944`
- Plugin SHA-256: `8d10b5534bdb6d3220fa1ae35d03d8a00340483404b9429048299e7ac8f7bfdb`
- SVG SHA-256: `0cf1e80b04bc6d6dcf8b8e9a946aa84c2940c1b8c5e2c0da26d0fdbcfa207475`
- IDEA IU-263.7307.200; 1200x760, Islands Light, Inter 13, scale 1.0
- Ubuntu 26 ARM64, ubuntu26-arm64/20261213.214.1
- Liberation Sans SHA-256: `075e71be4c58beda172ecb574a799308f04c3d054c6a5b7434954d3b0f1b28d8`
- Fontconfig 2.17.1, FreeType 2.14.2+dfsg-1ubuntu0.2; native EGL confirmed.

Differing-pixel counts using the unchanged comparator: code 0, structure 46,
resources 96, typography 36, derived 36871; limit 183 per case.

The owner selected Option 2 for #757: adopt Mermaid 13.0.0's default theme
styling (`redux` style: 2px borders, 4px drop shadows, thicker arrowheads)
while removing the deprecated `look` configuration key and keeping
`layout: dagre` explicit. Only the versioned 2026.3 `derived.svg` raster is
replaced. All other goldens, comparator, tolerance, environment authority,
and source/runtime assertions remain unchanged. Fresh exact-HEAD
`run-full-e2e` CI is mandatory. This is not release approval.

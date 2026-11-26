# Product

## Register

product

## Users

- **Target users**: Students, parents, and study peers sharing a locally or LAN-hosted ETS100 web workbench from desktop browsers or mobile devices.
- **Usage context**: Users open the console on demand to inspect English listening & speaking homework questions, review verified answers and reading/oral transcripts, or execute automated score submission when needed.
- **Critical operational constraints**: Multiple users may connect simultaneously from separate browsers with different ETS accounts; however, each individual ETS account allows only one active client session at a time and cannot run concurrent tasks. Unsolicited cloud requests risk silently kicking off (`顶号`) the user's official mobile or desktop ETS client.

## Product Purpose

Provide a reliable, multi-user-isolated PC web workbench for ETS100 homework parsing, answer inspection, template reconciliation, and controlled auto-completion—without requiring Android Root/Shizuku or risking accidental cloud session kicks.

Success means:
1. Opening or switching tabs never fires unexpected cloud requests; cached data stays locally browsable.
2. Each browser client operates in an isolated session with at most one active task per ETS account.
3. Question stems, listening dialogues, multiple-choice options, and oral reference answers read with editorial clarity.
4. Cloud submissions show clear scope, estimated score, real-time progress, and an auditable post-submission ledger.

## Brand Personality

- **Voice & tone**: Crisp, transparent, academic, and cautious at write boundaries.
- **3-word personality**: Clean, Scholarly, Deliberate.
- **Emotional goals**: Users feel calm confidence while browsing parsed papers and complete clarity before confirming any cloud action that touches their official ETS account.

## Anti-references

- **Warm-cream / sand AI aesthetic**: No generic cream/beige paper defaults (`#f6f6f4`, `--paper`, `--sand`).
- **Dark terminal / hacker aesthetic**: No neon-on-black dashboards, glowing borders, or cryptic console theater.
- **SaaS hero-metric clutter**: No decorative KPI cards, gradient text, glassmorphism blur cards, or colored `border-left` accent stripes.
- **Destructive single-pane overwrites**: Never hide parsed question answers when viewing submission results or switching homework tabs.

## Design Principles

1. **Explicit Cloud Consent (`防顶号`)**: Local reads and cached views happen silently; any network request that authenticates, syncs homework, downloads papers, or submits scores clearly communicates its cloud impact before execution.
2. **One Account, One Pipeline**: Enforce single-task focus per ETS account while keeping multi-user sessions completely isolated across browsers.
3. **Reading-First Typography**: Prioritize legibility of English stems, dialogue transcripts, options, and reference answers with comfortable measure (`68ch`), `1rem` body text, and tabular figures for scores.
4. **Non-Destructive Workspace**: Separate question/answer review, official template diagnostics, and submission ledgers into persistent tabs rather than replacing one view with another.

## Accessibility & Inclusion

- Meet WCAG 2.1 AA contrast across all text, muted metadata, and interactive controls (`>= 4.5:1` for body and placeholders, `>= 3:1` for large text and UI boundaries).
- Full keyboard navigation, visible `:focus-visible` rings, native `<dialog>` modal focus trapping with `Esc` dismissal, and `44x44px` minimum touch targets on mobile.
- Support both bright academic light mode (default) and a calibrated dark theme, while respecting `prefers-reduced-motion`.

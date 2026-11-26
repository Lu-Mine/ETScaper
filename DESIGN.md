---
name: ETScaper Academic Workbench
description: Bright, high-readability academic workbench for multi-user ETS100 homework parsing, answer inspection, and controlled submission.
colors:
  cobalt-primary: "#2563eb"
  cobalt-deep: "#1d4ed8"
  cobalt-tint: "#eff6ff"
  slate-canvas: "#f8fafc"
  pure-surface: "#ffffff"
  slate-subtle: "#f1f5f9"
  slate-muted: "#e2e8f0"
  ink-primary: "#0f172a"
  ink-secondary: "#475569"
  ink-tertiary: "#64748b"
  border-hairline: "#e2e8f0"
  border-strong: "#cbd5e1"
  emerald-ok: "#0d7a49"
  emerald-tint: "#ecfdf5"
  amber-warn: "#b45309"
  amber-tint: "#fffbeb"
  crimson-err: "#dc2626"
  crimson-tint: "#fef2f2"
typography:
  headline:
    fontFamily: "\"Google Sans\", \"PingFang SC\", \"PingFang TC\", \"PingFang HK\", \"苹方-简\", \"Hiragino Sans GB\", \"Microsoft YaHei\", system-ui, -apple-system, \"Segoe UI\", sans-serif"
    fontSize: "1.375rem"
    fontWeight: 650
    lineHeight: 1.25
    letterSpacing: "-0.015em"
  title:
    fontFamily: "\"Google Sans\", \"PingFang SC\", \"PingFang TC\", \"PingFang HK\", \"苹方-简\", \"Hiragino Sans GB\", \"Microsoft YaHei\", system-ui, -apple-system, \"Segoe UI\", sans-serif"
    fontSize: "1.125rem"
    fontWeight: 600
    lineHeight: 1.35
    letterSpacing: "-0.01em"
  body:
    fontFamily: "\"Google Sans\", \"PingFang SC\", \"PingFang TC\", \"PingFang HK\", \"苹方-简\", \"Hiragino Sans GB\", \"Microsoft YaHei\", system-ui, -apple-system, \"Segoe UI\", sans-serif"
    fontSize: "1rem"
    fontWeight: 400
    lineHeight: 1.65
    letterSpacing: "normal"
  label:
    fontFamily: "\"Google Sans\", \"PingFang SC\", \"PingFang TC\", \"PingFang HK\", \"苹方-简\", \"Hiragino Sans GB\", \"Microsoft YaHei\", system-ui, -apple-system, \"Segoe UI\", sans-serif"
    fontSize: "0.8125rem"
    fontWeight: 500
    lineHeight: 1.4
    letterSpacing: "normal"
  mono:
    fontFamily: "\"Google Sans\", \"PingFang SC\", \"PingFang TC\", \"PingFang HK\", \"苹方-简\", \"Hiragino Sans GB\", \"Microsoft YaHei\", system-ui, -apple-system, \"Segoe UI\", sans-serif"
    fontSize: "0.8125rem"
    fontWeight: 500
    lineHeight: 1.45
    letterSpacing: "normal"
rounded:
  sm: "6px"
  md: "8px"
  lg: "12px"
  pill: "9999px"
spacing:
  xs: "4px"
  sm: "8px"
  md: "16px"
  lg: "24px"
  xl: "32px"
components:
  button-primary:
    backgroundColor: "{colors.cobalt-primary}"
    textColor: "{colors.pure-surface}"
    rounded: "{rounded.md}"
    padding: "10px 18px"
  button-primary-hover:
    backgroundColor: "{colors.cobalt-deep}"
  button-secondary:
    backgroundColor: "{colors.pure-surface}"
    textColor: "{colors.ink-primary}"
    rounded: "{rounded.md}"
    padding: "10px 16px"
  input-field:
    backgroundColor: "{colors.pure-surface}"
    textColor: "{colors.ink-primary}"
    rounded: "{rounded.md}"
    padding: "10px 12px"
  surface-panel:
    backgroundColor: "{colors.pure-surface}"
    textColor: "{colors.ink-primary}"
    rounded: "{rounded.lg}"
    padding: "24px"
---

# Design System: ETScaper Academic Workbench

## 1. Overview

**Creative North Star: "The Bright Scholarly Desk"**

ETScaper is a bright, composed academic desktop built for inspecting English listening & speaking papers and running controlled score submissions. Inspired by Notion's quiet document clarity, modern exam banks' crisp option grids, and Linear's disciplined state indicators, the interface puts reading comfort first while keeping cloud side effects unmistakably clear.

The canvas uses cool-slate neutrals tinted slightly toward cobalt (`hue 250–258` in OKLCH) rather than generic warm-cream paper defaults (`#f6f6f4`), dark hacker consoles, or SaaS metric cards. Surfaces are crisp white sheets over a subtle cool-slate desk, giving English passages, dialogue transcripts, choices, and reference answers clean contrast and zero visual noise.

**Key Characteristics:**
- Bright academic default (`#f8fafc` cool-slate canvas, `#ffffff` reading sheets) with calibrated dark mode support.
- Single cohesive system sans family paired with tabular monospace numbers for scores, question indices, and percentages.
- Explicit cloud-action confirmations (`防顶号`) and single-task progress banners instead of silent background triggers.
- Non-destructive 3-tab inspection (`试题与答案` / `提交成绩单` / `官方模板对账`).

## 2. Colors

A restrained product palette: cool-slate structural neutrals carry 90%+ of the surface, paired with one confident academic cobalt accent and strict semantic status tones.

### Primary
- **Cobalt Primary** (`oklch(0.50 0.19 258)` / `#2563eb`): Primary CTAs (`登录`, `解析题目与答案`, `开始自动完成`), active tabs, selected homework highlight, and keyboard focus rings.
- **Cobalt Deep** (`oklch(0.45 0.19 258)` / `#1d4ed8`): Hover and pressed states for primary buttons and interactive links.
- **Cobalt Tint** (`oklch(0.96 0.025 258)` / `#eff6ff`): Selected homework background wash, active filter pills, and focus surface highlights.

### Secondary
- **Emerald Ok** (`oklch(0.50 0.15 155)` / `#0d7a49`) & **Emerald Tint** (`#ecfdf5`): Correct multiple-choice options, reference answers, and template parity confirmation (`题量与官方模板一致`).
- **Amber Warn** (`oklch(0.55 0.15 65)` / `#b45309`) & **Amber Tint** (`#fffbeb`): Cloud kick warnings (`顶号提醒`), partial/stopped task notices, and missing template warnings.
- **Crimson Err** (`oklch(0.52 0.19 25)` / `#dc2626`) & **Crimson Tint** (`#fef2f2`): Error messages, failed sync states, and destructive stop/logout actions.

### Neutral
- **Slate Canvas** (`oklch(0.985 0.003 250)` / `#f8fafc`): Main viewport background outside panels.
- **Pure Surface** (`oklch(1 0 0)` / `#ffffff`): Primary reading sheets, question cards, header bar, and confirmation dialogs.
- **Slate Subtle** (`oklch(0.968 0.005 250)` / `#f1f5f9`): Secondary toolbar strips, sidebar container tints, and table header surfaces.
- **Ink Primary** (`oklch(0.18 0.015 250)` / `#0f172a`): Primary headings, question stems, and tabular score figures.
- **Ink Secondary** (`oklch(0.40 0.015 250)` / `#475569`): Body metadata, option labels, and explanatory descriptions.
- **Ink Tertiary** (`oklch(0.52 0.012 250)` / `#64748b`): Secondary timestamps, IDs, and input placeholders (maintains `>= 4.5:1` contrast against white).
- **Border Hairline** (`#e2e8f0`) & **Border Strong** (`#cbd5e1`): Clean 1px structural framing.

### Named Rules
**The Restraint & Semantic Rule.** Cobalt Primary is reserved exclusively for primary actions, active navigation selection, and focus states—never decorative banners. Every semantic color carries a paired text label or icon so state is never communicated by hue alone.

**The Anti-Cream Rule.** Neutral surfaces stay anchored to cool-slate (`hue 250`). Warm cream/beige backgrounds (`#f6f6f4`, `#faf7f2`) and pure zero-chroma gray (`#808080`) are forbidden.

## 3. Typography

**Display Font:** `"Google Sans", "PingFang SC", "PingFang TC", "PingFang HK", "苹方-简", "Hiragino Sans GB", "Microsoft YaHei", system-ui, -apple-system, "Segoe UI", sans-serif`
**Body Font:** `"Google Sans", "PingFang SC", "PingFang TC", "PingFang HK", "苹方-简", "Hiragino Sans GB", "Microsoft YaHei", system-ui, -apple-system, "Segoe UI", sans-serif`
**Label/Tabular Font:** `"Google Sans", "PingFang SC", "PingFang TC", "PingFang HK", "苹方-简", "Hiragino Sans GB", "Microsoft YaHei", system-ui, -apple-system, "Segoe UI", sans-serif` (`font-variant-numeric: tabular-nums`)

**Character:** Google Sans renders Latin letters, digits, and punctuation while falling back cleanly to PingFang SC for CJK characters, paired with tabular numerals for scores and tables. Fixed `rem` modular steps prevent unpredictable resizing across sidebars and dense tables.

### Hierarchy
- **Headline** (650, `1.375rem`, `line-height: 1.25`, `letter-spacing: -0.015em`): Selected homework title and confirmation dialog headings.
- **Title** (600, `1.125rem`, `line-height: 1.35`, `letter-spacing: -0.01em`): Top header product title and section group headers (`Section A · 听短对话选答案`).
- **Body** (400, `1rem` / `16px`, `line-height: 1.65`): Question stems, listening scripts, and reading passages (`max-width: 68ch` for optimal reading rhythm).
- **Label** (500, `0.8125rem`, `line-height: 1.4`): Form labels, filter chips, status badges, and compact metadata.
- **Mono** (500, `0.8125rem`, `font-variant-numeric: tabular-nums`): Question numbers (`01`), scores (`32.28 / 35`), percentages (`95%`), and homework IDs.

### Named Rules
**The Readable Measure Rule.** Question stems, transcripts, and reference oral answers are capped at `68ch` even on wide desktop viewports, while data tables (submission ledger and template diagnostics) may span the full workbench width.

## 4. Elevation

**The Flat-By-Default Rule.** Surfaces are flat at rest and separated by clean `1px` hairline borders (`--line`) and subtle background value shifts (`--bg-canvas` vs `--bg-surface` vs `--bg-subtle`). Drop shadows are omitted from static cards and never combined with `1px` borders to form "ghost cards". Only modal `<dialog>` backdrops and sticky headers use subtle structural separation (`0 8px 24px rgba(15, 23, 42, 0.08)` on `<dialog>`).

In dark mode (`[data-theme="dark"]`), depth relies strictly on a 3-step surface lightness ramp (`14%` canvas, `18%` primary panel, `22%` elevated sub-surface) with zero shadows.

## 5. Components

Tactile, predictable product controls with complete state coverage (`default`, `hover`, `focus-visible`, `active`, `disabled`, `loading`, `error`).

### Buttons
- **Shape:** Gently rounded (`8px` radius). Minimum height `40px` desktop / `44px` touch target on mobile.
- **Primary:** Solid Cobalt Primary (`#2563eb`) background, `#ffffff` text, `10px 18px` padding, transparent border.
- **Hover / Focus:** Shifts to Cobalt Deep (`#1d4ed8`); keyboard focus renders a `2px solid` Cobalt Primary ring with `2px` offset.
- **Secondary / Danger:** White surface with `1px solid #cbd5e1` border; danger actions use Crimson Err text and tint on hover without shouting at rest.

### Cards / Containers
- **Corner Style:** `12px` radius on major workbench sheets; `8px` on inner option blocks and list items. Never exceed `16px` on containers.
- **Background:** Pure Surface (`#ffffff`) on Slate Canvas (`#f8fafc`).
- **Border:** `1px solid #e2e8f0`. Never nest bordered cards more than two levels or use `border-left` / `border-right` stripes `> 1px`.
- **Internal Padding:** `20px–24px` for workbench sheets, `12px–16px` for question items.

### Inputs / Fields
- **Style:** Pure Surface (`#ffffff`) background, `1px solid #cbd5e1` border, `8px` radius, `10px 12px` padding, visible `<label>` above every field.
- **Focus:** Border shifts to Cobalt Primary with an accessible `3px` outer cobalt halo (`color-mix`).
- **Error / Disabled:** Crimson Err border + inline message connected via `aria-describedby`.

### Navigation & Tabs
- **Sidebar List:** Compact homework rows with active Cobalt Tint wash (`#eff6ff`) and full `1px` Cobalt border—never a thick left accent bar.
- **Workspace Tabs:** Horizontal segmented underline/pill bar (`试题与答案`, `提交成绩单`, `官方模板对账`) preserving state without destroying sibling panels.

### Confirmation Dialog (`<dialog>`)
- Native top-layer modal (`showModal()`) used strictly for cloud-session confirmations (`顶号` notice, paper download confirmation, and irreversible auto-complete submission).

## 6. Do's and Don'ts

### Do:
- **Do** use `1rem` (`16px`) minimum font size for question stems and prose, capped at `68ch` measure.
- **Do** highlight correct multiple-choice options inline with both an explicit `正确答案` / checkmark badge and `#ecfdf5` tint (`>= 4.5:1` text contrast).
- **Do** show real-time score estimation (`目标分 ≈ X / 总分`) next to the target score rate control.
- **Do** ensure every interactive element has `:focus-visible` outlines and `44x44px` minimum touch hit targets on small viewports.

### Don'ts:
- **Don't** use warm-cream/sand body backgrounds (`#f6f6f4`), neon-on-black dark mode, or generic SaaS hero-metric cards.
- **Don't** use `border-left` or `border-right` greater than `1px` as a colored accent stripe on cards, options, or callouts.
- **Don't** combine `1px` borders with wide soft drop shadows (`blur >= 16px`) on cards or buttons.
- **Don't** use `background-clip: text` gradients, decorative glassmorphism blurs, or `border-radius >= 24px` on cards/inputs.
- **Don't** fire unconfirmed cloud login/sync requests on page load or homework selection.

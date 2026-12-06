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
  xs: "4px"
  sm: "8px"
  md: "12px"
  lg: "16px"
  xl: "22px"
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
    height: "36px"
    padding: "0 14px"
  button-primary-hover:
    backgroundColor: "{colors.cobalt-deep}"
  button-secondary:
    backgroundColor: "{colors.pure-surface}"
    textColor: "{colors.ink-primary}"
    rounded: "{rounded.md}"
    height: "36px"
    padding: "0 14px"
  input-field:
    backgroundColor: "{colors.pure-surface}"
    textColor: "{colors.ink-primary}"
    rounded: "{rounded.md}"
    height: "38px"
    padding: "8px 12px"
  surface-panel:
    backgroundColor: "{colors.pure-surface}"
    textColor: "{colors.ink-primary}"
    rounded: "{rounded.lg}"
    padding: "24px"
  entry-card:
    backgroundColor: "{colors.pure-surface}"
    rounded: "{rounded.xl}"
    padding: "24px"
    elevation: "{elevation.lg}"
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
- **Headline** (650, `1.3125rem`, `line-height: 1.28`, `letter-spacing: -0.02em`): Selected homework title, entry-card heading and dialog titles.
- **Title** (600, `1.125rem`, `line-height: 1.35`, `letter-spacing: -0.01em`): Top header product title and section group headers (`Section A · 听短对话选答案`).
- **Body** (400, `1rem` / `16px`, `line-height: 1.75` on question stems and transcripts / `1.6` elsewhere): Question stems, listening scripts, and reading passages (`max-width: 68ch` for optimal reading rhythm).
- **Label** (500, `0.8125rem`, `line-height: 1.4`): Form labels, filter chips, status badges, and compact metadata.
- **Mono** (500, `0.8125rem`, `font-variant-numeric: tabular-nums`): Question numbers (`01`), scores (`32.28 / 35`), percentages (`95%`), and homework IDs. Digits intentionally stay on the system sans so counters match the surrounding text; true monospace (`--lm-font-mono`, JetBrains Mono stack) is reserved for identifiers, package directories and code, via `.lm-code`.

### Named Rules
**The Readable Measure Rule.** Question stems, transcripts, and reference oral answers are capped at `68ch` even on wide desktop viewports, while data tables (submission ledger and template diagnostics) may span the full workbench width.

## 4. Elevation

**The Three-Layer Surface Rule.** Depth is carried by exactly three surface tiers, each separated by a hairline (`--lm-line`) plus one value step:

1. **Canvas** (`--lm-bg`): the desk everything sits on — workbench ground, gate atmosphere.
2. **Surface** (`--lm-surface`): reading sheets, the sticky tab rail, list rows on hover — hairline border + `--lm-shadow-sm` + `--lm-shadow-inset-hairline` (the 1px lit top edge).
3. **Popover** (`--lm-popover`): task popover, toasts, dialogs — hairline + `--lm-shadow-md`.

A fourth, hero tier (`--lm-shadow-lg`) is reserved for the entry card and modal dialogs; it never appears on in-flow content.

**The Frosted Chrome Rule.** The 56px topbar and the section/search card are the only translucent surfaces: the topbar is `color-mix(surface 76%, transparent)` with `backdrop-filter: blur(12px) saturate(1.4)`, the card `color-mix(surface 58%, transparent)` with `blur(16px) saturate(1.7)`. Both are chrome floating over the paper. The header and tab rail stay opaque — but in canvas colour, not white, so they read as the page rather than as slabs lying on it.

**The Pinned Ladder Rule.** Desktop pins one ladder, each band directly under the one above it: topbar → 试卷信息 header → workspace tab rail → section/search card, with a `12px` band of canvas air above the card. Heights are measured at runtime (`--sticky-topbar-h` · `-head-h` · `-tabs-h`, summed into `--sticky-table-top`), so a band that is `position: static` on a narrow viewport measures 0 and the rest close up into the gap. The pinned header keeps every piece of information — title, summary, labelled buttons; only a too-long name truncates to one line, and below `980px` the buttons collapse to icons.

In dark mode depth follows the same hierarchy on a lightness ramp: `0.145` canvas → `0.186` subtle → `0.208` surface → `0.248` hover → `0.228` popover. Shadows stay soft and dark-tinted, no glow.

## 5. Components

Tactile, predictable product controls with complete state coverage (`default`, `hover`, `focus-visible`, `active`, `disabled`, `loading`, `error`).

### Buttons
- **Shape:** `12px` radius (`--lm-radius-md`), compact variant `8px`. Height rhythm `36px` default / `32px` small / `42px` entry CTA; `44px` touch target on mobile.
- **Primary:** Solid Cobalt Primary background, `#ffffff` text, `0 14px` padding, transparent border, `--lm-shadow-sm` at rest.
- **Hover / Focus:** Shifts to Cobalt Deep with `--lm-shadow-md`; press collapses to `translate: scale(0.985)` with the shadow removed; keyboard focus renders a `3px` `--lm-ring` halo (`0 0 0 3px`), never a clipped outline.
- **Hierarchy:** one filled primary per surface; secondary = hairline + surface; ghost = borderless label (`hover: --bg-subtle`); danger = soft tint surface with Crimson Err text, no border.

### Cards / Containers
- **Corner Style:** `22px` on the entry card, `16px` on sheets/auto-complete cards, `12px` on inner blocks and list rows, `8px` on compact rows; pill only for switches, progress tracks and drag handles.
- **Background:** Pure Surface on Slate Canvas; the workbench itself is canvas with hairline separators, not a white slab.
- **Border:** hairline `--lm-line`; strong `--lm-line-strong` only on inputs and popover edges. No accent stripes thicker than `2px`, no nested bordered cards.
- **Internal Padding:** `20px–24px` for sheets, `12px–16px` for list rows and question items.

### Inputs / Fields
- **Style:** Surface background, `1px solid --lm-line-strong` border, `12px` radius, `38px` height (`--lm-field-h`), visible `<label>` above every field.
- **Focus:** Border shifts to Cobalt Primary with a `3px` `--lm-ring` halo; hover raises the border to `--lm-muted`.
- **Spotlight:** pointer-tracked radial tint (`--lm-spot-x/y`, 120px) on text fields only, disabled on touch and whenever a reduced-motion preference is active.
- **Error / Disabled:** Crimson Err border + inline message connected via `aria-describedby`; disabled drops to 50% with a muted surface.

### Navigation & Tabs
- **Sidebar List:** full-bleed rows separated by one hairline each (`--lm-line`), so two assignments read as two rows rather than one smear; hover surface, and an active state of soft cobalt wash plus a `2px` left indicator that grows in (`scaleY 0.4 → 1`). Title stays ink-colored — never cobalt text on cobalt tint. The score carries the result before the number does: `< 24` red, `24–28.99` amber, `>= 29` green, unfinished stays muted; a parsed paper shows a green check plus `已解析`.
- **Segmented control / Workspace tabs / Section rail:** each carries one shared sliding indicator (`data-slot="tabs-indicator"`): a raised pill for the segmented control (`data-variant="seg"`), a `2px` cobalt underline for the tab rail (`tab`) and the section jump rail (`rail`). Geometry is written as `left` + `width` and glides on `280ms` `--lm-ease-out`, landing instantly under reduced motion; a `ResizeObserver` keeps it glued across re-renders and resizes.
- **Section rail:** text + underline only — no pill clusters. Rail and reader toolbar live in one frosted card (`.chrome-card`) that pins under the workspace tab rail, `12px` of canvas air above it; the card indents its content so the first label clears the page edge. Rails scroll horizontally on phones with a trailing-edge fade, never a hard-clipped label.

### Exam sections
- Header row carries the section title plus a quiet, non-interactive `N 题` count. Sections never fold: one column of questions is the whole reading model, and a collapsed block would hide the answer you jumped to.
- The stem rides the question's own meta line, before the score it belongs to: `#01 · 题型 · 题干 · 2 分 · 答案 B`, wrapping like a paragraph instead of taking a block of its own. Read-aloud items carry no stem there — their text is the answer itself, printed once in the answer box.

### Confirmation Dialog (`<dialog>`)
- Native top-layer modal (`showModal()`), surface `--lm-popover`, hairline border, `16px` radius, `--lm-shadow-lg`.
- Desktop entry: `scale(0.97 → 1)` + fade on `280ms` `--lm-ease-out`; exit on `180ms` `--lm-ease-in-out`.
- `<= 640px`: the same dialog docks as a bottom sheet — full width, `22px` top corners, `4×40px` drag indicator, `lmSheetIn` slide-up, `88dvh` cap, safe-area padding.

### Toast
- Floating popover surface with hairline, semantic leading icon (ok/err/warn/info), `--lm-shadow-md`; enters `translateY(10px) scale(0.98) → 0` on `280ms` `--lm-ease-out`, exits symmetric on `180ms`.
- Stack caps at four; on phones the stack spans the safe width above the home bar.

### Motion
- Every transition consumes `--lm-dur-*` and `--lm-ease-*`; no ad-hoc `300ms ease-in-out`.
- `html[data-motion="off"]` and `prefers-reduced-motion: reduce` collapse all durations to `0.001ms` and let the shared indicator/blur land instantly; elements marked `data-reduced-motion="fade"` keep a `150ms` opacity trace.

## 6. Do's and Don'ts

### Do:
- **Do** use `1rem` (`16px`) minimum font size for question stems and prose, capped at `68ch` measure.
- **Do** highlight correct multiple-choice options inline with both an explicit `正确答案` / checkmark badge and `#ecfdf5` tint (`>= 4.5:1` text contrast).
- **Do** show real-time score estimation (`目标分 ≈ X / 总分`) next to the target score rate control.
- **Do** ensure every interactive element has `:focus-visible` rings and `44x44px` minimum touch hit targets on small viewports.
- **Do** keep one sliding indicator per tab surface and let it glide on `--lm-dur-2` / `--lm-ease-out`, snapping instantly under reduced motion.
- **Do** pin the chrome as one measured ladder (topbar → paper header → tab rail → section/search card) and let runtime heights drive every offset.

### Don'ts:
- **Don't** use warm-cream/sand body backgrounds (`#f6f6f4`), neon-on-black dark mode, or generic SaaS hero-metric cards.
- **Don't** use `border-left` / `border-right` thicker than `2px` as an accent stripe; the sidebar active state is a `2px` indicator or a soft wash, nothing heavier.
- **Don't** stack shadow tiers on in-flow content cards — canvas, surface, popover, and the hero/modal tier are the only elevations, and no surface mixes `--lm-shadow-lg` with in-flow content.
- **Don't** use `background-clip: text` gradients, decorative glassmorphism, or `border-radius >= 24px` on cards/inputs; the functional topbar blur is the single exception and stays in the chrome.
- **Don't** reintroduce a collapsible exam section, pill clusters for section jumps, or the legacy `.seg-glider` / `.tab-glider` blocks.
- **Don't** fire unconfirmed cloud login/sync requests on page load or homework selection.
- **Don't** persist anything in `localStorage` / `sessionStorage`; view mode and the auto-complete config live in page memory only.

## 7. Token Layer (Lumetry Alignment)

`frontend/index.html` is a zero-build single file, so the whole system lives in one `<style>` block with two strictly separated layers.

**Structure layer (`--lm-*`, brand-agnostic).** Typography stacks (`--lm-font-*`, with `--lm-font-numeric` keeping digits on the system sans and `--lm-font-mono` reserved for IDs and codes), rhythm (`--lm-leading-body: 1.6`, `--lm-leading-reading: 1.75`, `--lm-track-tight: -0.02em`, `--lm-measure-reading: 68ch`), geometry (`--lm-hairline`, `--lm-radius-xs…xl`, `--lm-page-max: 1300px` — the workbench measure sized so the widest real section rail stays on one line inside its card: 918px of rail insets + 292px assignment list + 24px gutter + 40px page padding), elevation (`--lm-shadow-sm` / `-md` / `-lg`, tinted by `--lm-shadow-tint`), motion (`--lm-dur-instant` … `--lm-dur-4`, `--lm-ease-out` / `-in-out` / `-snappy`) and the z-scale (`--lm-z-*`). Adding a new project theme never touches this layer.

**Theme layer (`--lm-*` color slots, ETScaper cool-slate).** `--lm-bg`, `--lm-bg-subtle`, `--lm-surface`, `--lm-surface-hover`, `--lm-popover`, `--lm-scrim`, `--lm-ink`, `--lm-ink-secondary`, `--lm-muted`, `--lm-line`, `--lm-line-strong`, `--lm-accent` (+ `-hover` / `-ink` / `-soft` / `-line`), `--lm-ring`, `--lm-success|warning|danger` with paired `-soft` / `-line`. Every legacy variable (`--bg-canvas`, `--ink-1`, `--accent-tint`, `--ok`, `--dur`, `--ease`, …) is an alias into these slots, so markup never needs rewriting. Color literals exist only in the two theme blocks; `color-scheme: light|dark` is declared explicitly, and the OS preference is resolved once into `data-theme` at boot so there is exactly one dark palette.

**Motion contract.** `html[data-motion="on"|"off"]` is explicit intent and outranks `prefers-reduced-motion`; without the attribute the OS decides. Elements that should keep a trace of feedback opt into `[data-reduced-motion="fade"]`. Theme switching uses View Transitions (`::view-transition-old/new(root)`, `--lm-dur-4` dissolve) with an `html[data-theme-transition="css"]` token-color fallback, and the sun/moon toggle icons (`data-slot="theme-toggle-icon"`) are excluded so their rotation stays snappy.

**Scroll chrome.** Native, slim scrollbars stay available for long papers, tables and dialogs; only overlay chrome that previously hid its track carries `.lm-overlay-scroll`, scoped to `@media (pointer: fine)`.


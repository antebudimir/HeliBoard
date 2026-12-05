# Key Width Scale — Final Design (approved decisions incorporated)

## Goal

User-tunable resizing of functional keys (action, period, delete, shift, comma, space,
language, emoji, symbol_alpha, numpad, dpad) via scale factors, persisted in
SharedPreferences, applied at layout-inflate time. Every row always normalizes to full
keyboard width. No magic numbers in layout JSON. Letter keys are never individually resized.

## Scope

- **Main letter layouts only** (`KeyboardElement.isAlphabet`, i.e. ALPHABET + shifted
  variants). Symbols/number/phone/emoji layouts untouched. A per-layout-group toggle is
  deferred.
- Only two rows contain resizable keys: the **modifier row** (contains delete/shift) and
  the **bottom row** (contains action/period/space/comma/…). Per-row overrides therefore use
  **semantic row identifiers** (`modifier_row`, `bottom_row`) instead of numeric indices —
  numeric indices would shift when the optional number row is toggled.

## Key identification (code-based, per approved decision)

Group mapping table keyed on `mCode`, with two documented fallbacks:

| Group | Identifier |
| --- | --- |
| shift | `KeyCode.SHIFT` (-11) |
| delete | `KeyCode.DELETE` (-7) |
| symbol_alpha | `KeyCode.SYMBOL_ALPHA` (-10001) |
| language | `KeyCode.LANGUAGE_SWITCH` (-227) |
| emoji | `KeyCode.EMOJI` (-212) |
| numpad | `KeyCode.NUMPAD` (-205) |
| dpad | `KeyCode.DPAD` (-10054) |
| space | `Constants.CODE_SPACE` (' ') |
| action | **background type** `Key.BACKGROUND_TYPE_ACTION` — code varies (CODE_ENTER, SHIFT_ENTER, ACTION_NEXT, ACTION_PREVIOUS, internal action codes) |
| comma / period | **stable internal special label** (`KeyLabel.COMMA` / `KeyLabel.PERIOD`) at the KeyData level — see pushback below |

**Pushback (evidence):** comma and period codes are *not* stable — they are derived from the
localized label (`getPeriodLabel`/`labelComma` in [KeyLabel.kt](../app/src/main/java/helium314/keyboard/keyboard/internal/keyboard_parser/floris/KeyLabel.kt:155)) and even vary by input type
(`@` in email, `/` in URI). A pure code table cannot match them. The internal special labels
(`"comma"`, `"period"`) are stable by design (they are the label system's keys, not display
labels), so they are the reliable identifier. Everything else stays code-based as decided.

**Where the group is computed:** in [`TextKeyData.toKeyParams()`](../app/src/main/java/helium314/keyboard/keyboard/internal/keyboard_parser/floris/TextKeyData.kt:342), where the stable
special label is still available, stored in a new transient `KeyParams.widthScaleGroup` field.
The scaling step then only reads the group — no label/code re-parsing.

## Mechanism

New file `KeyWidthScale.kt` + hook in [`KeyboardParser.setReasonableWidths()`](../app/src/main/java/helium314/keyboard/keyboard/internal/keyboard_parser/KeyboardParser.kt:155),
applied per row **before** the existing `-1` fill expansion and normalization:

1. **Resolve scale** for each key: `effective = rowOverride[group][row] ?: global[group] ?: 1.0`
   (row ∈ {modifier_row, bottom_row}).
2. **Scale** target keys: `scaled = base * effective`.
3. **Compensate** so the row still sums to 1:
   - Row **has a fill key** (space, `mWidth == -1`): set scaled widths on non-fill keys; the
     fill key absorbs the delta via the existing logic → action/period grow, space shrinks.
   - Row **has no fill key** (modifier row): transfer the total delta to the **donor keys**
     (non-spacer, non-target keys in the row — for the default layout, `shift`),
     proportionally to base width, subject to the floor.
4. **Donor floor** (named constant `DONOR_FLOOR_FACTOR = 0.5f`):
   `donorFinal >= max(0.5 * donorBase, 0.5 * mDefaultKeyWidth)`.
   Applies to any donor, including the space bar when it is the fill-key donor.
5. The existing `setReasonableWidths` normalization still runs last → **row sum = 1 guaranteed**,
   and RTL / landscape / emoji / number-row / symbols / one-handed keep working because we only
   touch functional-key relative widths and let the proven normalization finish the job.

**Dynamic slider cap (no silent clamps):** the UI computes the maximum effective scale that
keeps every donor above the floor, given the *current* row composition (read from the built
preview keyboard's base widths), and caps the slider at that value. Example, default layout:
delete max = `1 + (shiftBase - floor)/deleteBase` = 1.5x; action/period caps depend on which
optional keys (language/emoji/numpad/dpad) are enabled, because they shrink the space bar's
absorbing capacity.

## Settings UI

- New entry on the Appearance screen: "Key width scales".
- Dialog with one slider per key group, range 0.5–3.0, **dynamically capped** per the above.
- **Live preview**: real `MainKeyboardView` wrapped in `AndroidView` (fidelity requirement —
  no second renderer). Precedent for building keyboards outside the IME:
  [EmojiSearchActivity.kt:300](../app/src/main/java/helium314/keyboard/keyboard/emoji/EmojiSearchActivity.kt:300).
  Re-inflation debounced at 250 ms (and on slider release).
- **Per-row overrides**: expandable section inside the same dialog, collapsed by default,
  with a "same for all rows" master toggle. Per-row sliders pre-filled from the global value;
  a per-row pref entry is **materialized only when that row's slider is touched**.
- "Reset to default" button.

## Persistence

- Prefs: `key_width_scale_<group>` (global), `key_width_scale_<group>_modifier_row`,
  `key_width_scale_<group>_bottom_row`.
- Read into `SettingsValues`, consumed by `KeyboardParser` at inflate time.
- `Defaults.kt`: all groups default to `1.0` (see open item below re: phase-1 constants).

## Concrete algorithm (for approval — matches draft in `KeyWidthScale.kt`)

### A. Group capture (where the group is decided)

- The group is decided **once, at parse time**, in `TextKeyData.toKeyParams()` — the only place
  where the stable internal special label (`"comma"`, `"period"`, `"action"`, …) is still
  available before `keyLabelToActualLabel` converts it to the locale-dependent display label.
- Result is stored in a new non-final field `KeyParams.widthScaleGroup` (int, enum ordinal;
  `0` = `Group.NONE` = not resizable). Spacers and letter keys stay `NONE`.
- The scaling step and the UI cap computation read only this stored field — no label/code
  re-parsing later. (This is the one change to `Key.java` beyond the field itself.)

### B. Row identification (`identifyRows`)

Rows are identified **semantically**, not by index (the optional number row shifts indices):

- `BOTTOM_ROW` = the **last** row containing a non-spacer key with `mCode == CODE_SPACE`.
- `MODIFIER_ROW` = the **first** row containing a non-spacer key with `mCode == KeyCode.DELETE`
  (and not the bottom row).
- Any row that is neither is not resizable (letter rows, number row).
- Rationale: in every alphabet layout the space bar is only in the bottom row, and delete is
  only in the modifier row. Custom functional layouts that move these keys simply get their
  rows identified by the same rule; a layout with no space/delete row is left untouched.

### C. Scale resolution

`effective(group, row) = rowOverride[group][row] ?: global[group] ?: 1.0`

- Phase 1: `global` reads the dev-only constants (action=2.0, period=2.0, delete=1.5, rest 1.0);
  `rowOverride` is always null. Phase 3 replaces both with SharedPreferences reads.

### D. Compensation (per row, in place, before `setReasonableWidths`)

Let `base(k)` = the key's width before scaling.

- `T` = **target keys** = resizable function keys (group ≠ NONE, non-spacer, not the fill key)
  whose effective scale **≠ 1.0**.
- `D` = **donor keys** = the *other* resizable function keys (group ≠ NONE, non-spacer, not in `T`).
- `delta = Σ_{k∈T} (scale(k)·base(k) − base(k))`. If `delta == 0`, do nothing.

> **Correction (found during implementation):** the original wording defined `T` as "group ≠ NONE"
> and `D` as "non-spacer, not in T". That made shift (group SHIFT, scale 1.0) a *target* even when
> unscaled, so the modifier row had **no donor** and delete's growth was silently dropped. The
> target/donor split must be by **scale ≠ 1.0**, not by group membership. Letter keys are never in
> `T` or `D` (group NONE).

**Case 1 — row has a fill key** (`mWidth == -1`, the space bar):

- Targets are scaled; the fill key is left at `-1`, so `setReasonableWidths` gives it
  `1 − Σ(other widths)` — it absorbs the delta automatically.
- Floor check: the fill key's resulting width is `fillBase − delta` where
  `fillBase = 1 − Σ_{k≠fill} base(k)` (computed, since the stored value is `-1`).
  If `fillBase − delta < floor(fillBase)` with `floor(w) = max(0.5·w, 0.5·mDefaultKeyWidth)`,
  the delta is **clamped**: every target's applied delta is multiplied by
  `allowedDelta / delta` (proportional scale-back), so the fill key lands exactly on its floor.
  (The UI cap in E makes this clamp unreachable through the sliders; it is a safety net.)

**Case 2 — row has no fill key** (the modifier row):

- Donors absorb the delta **proportionally to base width**:
  `share(d) = delta · base(d) / Σ_{e∈D} base(e)` (negative = shrink).
- Each donor is clamped to its floor: `base(d) + share(d) ≥ floor(base(d))`.
- If clamping changed the total, the remainder is added to the donor with the **largest base
  width** that still has headroom (single pass; with one donor — the default layout — this is
  exact, no remainder).
- If there are no donors, the row is left unscaled (log a warning).

**Invariant:** after D, `Σ row widths` is unchanged, so the existing
`setReasonableWidths` normalization (spacer insertion / rescale) sees the same total as before
and the row still sums to 1. Letter keys are never touched.

### E. Dynamic slider cap (`maxScaleFor`) — REVISED (review note #1)

The cap must account for **committed deltas from the other scaled targets in the same row**,
because a row can have two scaled targets (action + period = the shipped preset). Let
`committed = Σ_{t'≠t} (scale(t') − 1)·base(t')` (headroom already consumed by the other
sliders' current values). For target `t` (base `b_t`), the max scale keeping every donor above
its floor:

- **Fill-key row:** `maxScale = 1 + (fillBase − floor(fillBase) − committed) / b_t`, capped 3.0.
- **Donor row:** `maxTotal = min_d (base(d) − floor(base(d))) / shareFraction(d)` where
  `shareFraction(d) = base(d) / Σ base(e)`; then `maxScale = 1 + (maxTotal − committed) / b_t`,
  capped 3.0.
- If the numerator is ≤ 0 (other sliders already consumed all headroom), `maxScale = 1.0`
  (this target can no longer grow).
- The cap is **recomputed whenever any slider in the row changes** (not only on row-composition
  change), and set as the slider's `valueRange` upper bound, so a clamped value is unreachable.

### F. Edge cases

- `delta < 0` (user shrinks a target): donors *grow*; no floor applies to growth, the same
  proportional transfer works unchanged.
- Multiple targets in one row (e.g. action + period both scaled): deltas sum; compensation is
  once per row, not per key.
- Number row on/off: row identification is content-based, so it is unaffected.
- One-handed / split / landscape: scaling happens on relative widths before
  `determineAbsoluteValues`/`addSplit`, so all of them operate on the already-scaled row.

### G. Current draft state (on disk, for reference)

- `KeyWidthScale.kt` exists with A (partially — `groupOf` is implemented but the
  `toKeyParams` capture is **not wired yet**), B, C, D, E.
- `KeyParams.widthScaleGroup` field exists in `Key.java` but is **never assigned** → the
  feature is currently a no-op.
- `KeyboardParser` hook is **not added yet**.
- Known draft issues to fix when re-implementing: `maxScaleFor` fill-key branch uses the raw
  `-1` as `fillBase` (must compute `1 − Σ others`); unused `remaining`/`appliedDelta` vars;
  `Group.entries` requires Kotlin 1.9+ (verify toolchain).

## Implementation order (working keyboard at every commit)

1. `KeyWidthScale.kt` (group table, scale resolution, donor compensation, floor constant,
   max-scale computation) + `KeyParams.widthScaleGroup` + `KeyboardParser` hook.
   Scales read from a constants file in `KeyWidthScale.kt`.
2. Unit tests (below).
3. Settings plumbing: pref keys, `SettingsValues`, `Defaults`, AppearanceScreen entry.
4. `KeyWidthScalePreference.kt` dialog: sliders + dynamic caps + per-row section +
   `AndroidView` preview with debounce.

## Tests

- **Group mapping fixture test** (revised per review note #2): build keyboards from the real
  English and an RTL layout (e.g. Arabic); assert every non-letter key maps to **exactly one
  group or is explicitly `NONE`**, and that the `NONE`-mapped key set on the English fixture is
  **exactly** the expected whitelist (mic, clipboard, settings/one-handed, toolbar keys, …).
  This catches an *accidentally* unmapped key (the real silent failure mode) without failing on
  deliberately-unresizable keys. Also assert action/period/delete/shift/space/comma land in the
  expected groups.
- Row sum always = 1 after scaling (multiple layouts, with/without number row).
- Space shrinks when action/period grow; shift shrinks when delete grows; floor respected.
- **Single-donor exactness** (review note #4): with one donor (the shipped modifier-row
  configuration), the Case 2 transfer is exact — assert the donor lands exactly on
  `base + delta` with no remainder.
- **Non-standard delete row** (review note #4): a custom layout where delete appears in a
  non-standard row is still identified as the modifier row by the content-based rule.
- **Multi-target cap** (review note #1): with action at 2.0x, the period cap is computed against
  the *remaining* headroom, not the full headroom.
- Max-scale cap: slider value at the cap renders exactly the floor; above the cap is
  unreachable from the UI.
- No regression in existing `KeyboardParserTest` / `LayoutTest`; preview diff clean apart
  from the intentionally resized keys.

## Resolved: defaults

- **Shipped defaults = 1.0 for all groups** (no visible change on update). `Defaults.kt` is the
  single source of truth for defaults.
- Phase 1 (pre-UI): a dev-only constants override in `KeyWidthScale.kt` with
  `action=2.0, period=2.0, delete=1.5` for local verification. **Deleted once prefs are wired**
  (phase 3) — it must not survive as a second source of defaults.
- Phase 4 nicety (optional, drop if it complicates the dialog): a one-tap "apply preset" button
  in the dialog that sets action=2.0, period=2.0, delete=1.5.

## Phase 4 — slider dialog with live preview (design)

### Two keyboards, two purposes

- **Base keyboard** (all scales = 1.0): built once per *row-composition* change. Its
  `keysInRows` `KeyParams` carry **base widths** (no scaling applied). Used **only** for cap
  computation via `maxScaleFor`. This is the load-bearing part: caps must be computed from
  unscaled base widths, not from the already-scaled preview widths.
- **Preview keyboard** (in-progress scales): built on each debounced slider change. Rendered in
  the `AndroidView` (`MainKeyboardView` + `setKeyboard`). Display only.

### Scale source during the dialog

The dialog holds in-progress values in Compose state: `globalScales: Map<Group, Float>` +
`rowOverrides: Map<Pair<Group, Row>, Float>`. To build either keyboard, the dialog sets
`KeyWidthScale.scaleProvider` to a lambda reading those in-progress values, builds, then the
preview shows the result. On dialog close (confirm or dismiss), `scaleProvider` is reset to
`null` so the real keyboard falls back to persisted prefs. (While the modal dialog is open the
user is in settings, not typing, so the global side effect is acceptable.)

### Cap recomputation (no stale caps)

- Cap for slider `g` = `maxScaleFor(g, baseRow, rowId, params, currentScales)` where
  `currentScales` = the in-progress values of the *other* groups (committed delta).
- Recomputed **whenever any slider value changes** (committed delta changes) and **whenever row
  composition changes** (emoji/language/numpad/dpad key toggles → rebuild base keyboard).
- The dialog never caches a cap; it is derived from current state each composition.

### Preview re-inflation

- Debounced at 250ms **and** on slider release (`onValueChangeFinished`).
- Re-renders in **both** directions: growing a target (donors shrink) and shrinking a target
  below 1.0 (donors grow) — the latter is counterintuitive, so it must not be skipped.

### Per-row section

- Collapsed by default.
- "Same for all rows" master toggle (on = per-row sliders hidden, global applies to all rows).
- When off: per-row sliders appear, pre-filled from the global value.
- A per-row pref is **materialized only when touched** (moved); otherwise the per-row pref is
  absent and `rowScale` returns null → falls back to global.

### Buttons

- **Reset-to-default**: all in-progress values → 1.0, clear per-row overrides.
- **Preset** (optional, drop if it complicates): action=2.0, period=2.0, delete=1.5.

### Dialog test target

The scaling math is already covered; the dialog-level test targets the **cap logic**: slider max
reflects `maxScaleFor` for the current row composition, and a value above the floor-triggering
threshold is unreachable (i.e. the cap is ≤ the floor-triggering scale).

### Files

- New: `settings/dialogs/KeyWidthScaleDialog.kt` (the dialog + preview + cap logic).
- Modified: `AppearanceScreen.kt` (replace stub with the real dialog).
- New: `KeyWidthScaleDialogTest.kt` (cap-logic test).

### Conditions (approved review)

1. **Disposal-safe provider lifecycle:** `DisposableEffect` sets `scaleProvider` on
   enter, clears it in `onDispose` — any exit path (back, touch-outside, process death,
   recomposition) resets it. Not just the happy-path close.
2. **Use-after-reset race guard:** the debounced build captures the scale snapshot at
   *schedule* time, not at execution time. The build sets the provider to the snapshot
   lambda, builds, then restores the saved provider in a `finally`. An in-flight build
   completes consistently with the state the user saw.
3. **Base keyboard rebuild triggers:** composition change (emoji/language/numpad/dpad
   toggles) **and** configuration change (orientation, one-handed mode). Rotation inside a
   modal is rare; correctness beats the optimization.
4. **Test scope:** cap-logic test + disposal test (manual-verification checklist if
   automated is disproportionate).
5. **Preset button:** included.

### Persistence model (final, phase-4 review)

**Sliders, reset, and preset modify only in-progress Compose state; the OK/confirm button is
the sole writer to SharedPreferences. Cancel, back, and touch-outside dismiss discard all
in-progress changes.** The preview reflects in-progress values via the provider snapshot, so
the user sees the effect before committing.

### Rotation / configuration change (phase-4 review, note 1)

`SettingsActivity` declares **no** `configChanges="orientation|screenSize"` in
`AndroidManifest.xml` (only the transparent `SettingsActivity2`-style activity does). Rotation
therefore **recreates the activity**, destroying the Compose tree — including the dialog and
its `LaunchedEffect(Unit)` base-keyboard build. On re-entry the base keyboard and caps are
rebuilt fresh from the new geometry. **No stale-cap bug; no extra rebuild trigger needed.**
(If the activity ever gains `configChanges` handling, the base build must be keyed on
configuration — revisit then.)

### Build serialization invariant (phase-4 review, note 3)

The debounced preview builds run on the main thread and are serialized: when the
`LaunchedEffect` key changes, the previous coroutine is cancelled before the new one starts,
so two builds can never overlap their provider set/restore pairs. Noted as a code comment so
a future refactor doesn't move builds onto a dispatcher.

## Status: COMPLETE (phases 1–4 delivered)

Original scope fully delivered via settings (no hardcoded layout edits): 2× action, 2× period,
1.5× delete at shift's expense, all user-tunable, per-row, letters resize as a group.

### Wrap-up checklist (close-out)

- [ ] Run the disposal checklist on a real device, portrait and landscape (incl. touch-outside
      dismiss variant).
- [ ] Hide (or disable with a hint) sliders for groups absent from the current layout
      (e.g. NUMPAD in qwerty) — phase-4 review note 4.
- [ ] Commit organization: keep the four phases as separate commits (fork hygiene for future
      upstream merges).

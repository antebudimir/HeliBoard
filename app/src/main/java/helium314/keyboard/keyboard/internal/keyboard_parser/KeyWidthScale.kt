// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.keyboard.internal.keyboard_parser

import androidx.annotation.VisibleForTesting
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.Key.KeyParams
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyLabel
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import kotlin.math.max
import kotlin.math.min

/**
 * User-tunable width scaling for functional keys (fork feature).
 *
 * Letter keys are never individually resizable; only the functional key groups in [Group] are.
 * Scales are applied per row in [KeyboardParser.setReasonableWidths], before the `-1` fill-key
 * expansion and the final normalization, so every row still sums to full keyboard width.
 *
 * Group identification is done once at parse time in
 * [helium314.keyboard.keyboard.internal.keyboard_parser.floris.TextKeyData.toKeyParams], where the
 * stable internal special label (e.g. `"comma"`, `"period"`, `"action"`) is still available before
 * it is converted to the locale-dependent display label. The result is stored in
 * [KeyParams.widthScaleGroup]. This confines all label-dependence to a single parse-time location.
 */
object KeyWidthScale {
    private const val TAG = "KeyWidthScale"

    /** Donor keys (e.g. shift, space) must never shrink below this fraction of their base width. */
    const val DONOR_FLOOR_FACTOR = 0.5f

    /** Slider range for user-facing scale factors. */
    const val MIN_SCALE = 0.5f
    const val MAX_SCALE = 3.0f

    const val DEFAULT_SCALE = 1.0f

    /**
     * Semantic row identifiers. Numeric indices are not used because the optional number row
     * shifts them.
     */
    enum class Row { MODIFIER_ROW, BOTTOM_ROW }

    /**
     * Scale groups. [NONE] means the key is not resizable (letter keys, spacers, and keys
     * intentionally outside the feature such as mic/clipboard/toolbar keys).
     */
    enum class Group {
        NONE, ACTION, PERIOD, COMMA, DELETE, SHIFT, SPACE,
        LANGUAGE, EMOJI, SYMBOL_ALPHA, NUMPAD, DPAD;

        /** Stable name used in pref keys (`key_width_scale_<prefName>[_<row>]`). */
        val prefName: String get() = name.lowercase()

        companion object {
            val all = entries.filter { it != NONE }
        }
    }

    /**
     * Test seam: when non-null, [globalScale]/[rowScale] read from this provider instead of
     * [Settings]. Unit tests inject fixed values here so the suite does not depend on
     * SharedPreferences or any file scheduled for deletion.
     */
    @VisibleForTesting
    var scaleProvider: ((group: Group, row: Row?) -> Float)? = null

    /** Global scale for a group, from SharedPreferences (default 1.0). */
    fun globalScale(group: Group): Float =
        scaleProvider?.invoke(group, null) ?: Settings.getValues().mKeyWidthScale[group.ordinal]

    /** Per-row override for a group, or null if the user has not set one. */
    fun rowScale(group: Group, row: Row): Float? {
        scaleProvider?.let { return it(group, row) }
        val values = Settings.getValues()
        val scale = when (row) {
            Row.MODIFIER_ROW -> values.mKeyWidthScaleModifierRow[group.ordinal]
            Row.BOTTOM_ROW -> values.mKeyWidthScaleBottomRow[group.ordinal]
        }
        return if (scale != DEFAULT_SCALE) scale else null
    }

    /** Effective scale for a key: per-row override, falling back to the global value. */
    fun effectiveScale(group: Group, row: Row): Float = rowScale(group, row) ?: globalScale(group)

    /**
     * Classify a key into a scale group, using the **stable internal special label** (the
     * `label` field of [helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyData]),
     * which is locale-independent. Must be called from `toKeyParams` before the label is
     * converted to its display form.
     *
     * The action key is matched by its stable label `"action"` (its code varies with the editor's
     * IME action, so code-based matching is not possible); comma/period are matched by their
     * stable labels because their codes are derived from the localized label and vary by input
     * type. All other groups have a stable special label that maps 1:1.
     */
    fun groupOf(label: String): Group = when (label) {
        KeyLabel.ACTION -> Group.ACTION
        KeyLabel.DELETE -> Group.DELETE
        KeyLabel.SHIFT -> Group.SHIFT
        KeyLabel.COMMA -> Group.COMMA
        KeyLabel.PERIOD -> Group.PERIOD
        KeyLabel.SPACE -> Group.SPACE
        KeyLabel.LANGUAGE_SWITCH -> Group.LANGUAGE
        "emoji" -> Group.EMOJI // toolbarKeyStrings[ToolbarKey.EMOJI]
        KeyLabel.SYMBOL_ALPHA -> Group.SYMBOL_ALPHA
        KeyLabel.NUMPAD -> Group.NUMPAD
        KeyLabel.DPAD -> Group.DPAD
        else -> Group.NONE
    }

    /**
     * Identify the semantic row type from the row's content (content-based, not index-based, so
     * the optional number row does not shift the identification).
     *
     * @return [Row.BOTTOM_ROW] if the row contains a space key, [Row.MODIFIER_ROW] if it contains
     *   the delete key, else null (not resizable).
     */
    fun rowTypeOf(row: List<KeyParams>): Row? {
        val hasSpace = row.any { !it.isSpacer && it.mCode == Constants.CODE_SPACE }
        if (hasSpace) return Row.BOTTOM_ROW
        val hasDelete = row.any { !it.isSpacer && it.mCode == KeyCode.DELETE }
        return if (hasDelete) Row.MODIFIER_ROW else null
    }

    /**
     * Apply width scales to a single row (in place). Call before the `-1` fill-key expansion in
     * [KeyboardParser.setReasonableWidths].
     *
     * @param row the full row (functional keys + base keys), before fill-key expansion.
     * @param rowId the semantic row type (from [rowTypeOf]).
     * @param params keyboard params (for [KeyboardParams.mDefaultKeyWidth]).
     */
    fun applyToRow(row: List<KeyParams>, rowId: Row, params: KeyboardParams) {
        val baseWidths = row.associate { it to it.mWidth }
        val fillKey = row.firstOrNull { !it.isSpacer && it.mWidth == -1f }

        // targets: resizable function keys actually being scaled (scale != 1.0), excluding the fill key
        val targets = row.filter { key ->
            !key.isSpacer && key !== fillKey && key.widthScaleGroup != Group.NONE.ordinal &&
                    effectiveScale(Group.entries[key.widthScaleGroup], rowId) != DEFAULT_SCALE
        }
        if (targets.isEmpty()) return

        // donors: resizable function keys not being scaled (the fill key absorbs in the bottom row)
        val donors = if (fillKey != null) emptyList()
            else row.filter { !it.isSpacer && it.widthScaleGroup != Group.NONE.ordinal && it !in targets }
        // If there is no fill key and no donors, the delta cannot be compensated. Bail out
        // *before* mutating any key (fail-safe, not fail-corrupt): scaling the targets first and
        // then discovering there is no compensation would leave the row with a sum != 1. Leaving
        // the row entirely unscaled keeps it consistent. This is the degenerate case where every
        // resizable key in the row is itself a target (e.g. both shift and delete scaled).
        if (fillKey == null && donors.isEmpty()) {
            Log.w(TAG, "row $rowId: no donor keys to compensate; leaving row unscaled")
            return
        }

        // scale targets and accumulate the total delta
        var delta = 0f
        targets.forEach { key ->
            val base = baseWidths.getValue(key)
            val scale = effectiveScale(Group.entries[key.widthScaleGroup], rowId)
            key.mWidth = base * scale
            delta += key.mWidth - base
        }
        if (delta == 0f) return

        if (fillKey != null) {
            // the fill key (space bar) absorbs the delta in setReasonableWidths; check its floor
            val fillBase = 1f - row.filter { !it.isSpacer && it !== fillKey }.sumOf { baseWidths.getValue(it).toDouble() }.toFloat()
            val fillFloor = floor(fillBase, params)
            if (fillBase - delta < fillFloor) {
                // clamp: scale back the targets proportionally so the fill key lands on its floor
                val allowedDelta = fillBase - fillFloor
                if (allowedDelta <= 0f) return
                targets.forEach { key ->
                    val base = baseWidths.getValue(key)
                    val scale = effectiveScale(Group.entries[key.widthScaleGroup], rowId)
                    key.mWidth = base + (scale - 1f) * base * (allowedDelta / delta)
                }
                Log.v(TAG, "row $rowId: clamped delta $delta to $allowedDelta to respect fill key floor")
            }
        } else {
            // no fill key: transfer the delta to the donor keys (resizable function keys not being scaled)
            val donorBaseSum = donors.sumOf { baseWidths.getValue(it).toDouble() }.toFloat()
            if (donorBaseSum <= 0f) return
            // each donor shrinks by delta * (donorBase / donorBaseSum), clamped to its floor
            val shares = donors.associateTo(mutableMapOf()) { donor ->
                val base = baseWidths.getValue(donor)
                val shrink = delta * (base / donorBaseSum)
                val maxShrink = base - floor(base, params)
                donor to if (shrink > maxShrink) maxShrink else shrink
            }
            var distributed = shares.values.sum()
            // if clamping changed the total, push the remainder onto the largest-base donor with headroom
            val diff = delta - distributed
            if (diff != 0f) {
                val adjustable = donors.filter { d ->
                    val base = baseWidths.getValue(d)
                    base - shares.getValue(d) - diff >= floor(base, params)
                }
                if (adjustable.isNotEmpty()) {
                    val target = adjustable.maxBy { baseWidths.getValue(it) }
                    shares[target] = shares.getValue(target) + diff
                }
            }
            donors.forEach { donor ->
                donor.mWidth = baseWidths.getValue(donor) - shares.getValue(donor)
            }
        }
    }

    /**
     * Compute the maximum effective scale for [group] in [row] such that no donor key violates
     * the floor, given the current row composition and the **committed** scales of the other
     * targets in the row. Used to cap the slider so the user never sets a value that would be
     * silently clamped.
     *
     * @param row the row (base widths, before scaling).
     * @param rowId the semantic row type.
     * @param params keyboard params.
     * @param currentScales the current effective scale of every group (default 1.0); used to
     *   compute the headroom already consumed by the other scaled targets in the row.
     * @return the maximum scale, in [1.0, MAX_SCALE].
     */
    fun maxScaleFor(group: Group, row: List<KeyParams>, rowId: Row, params: KeyboardParams,
                    currentScales: Map<Group, Float>): Float {
        val target = row.firstOrNull { !it.isSpacer && it.widthScaleGroup == group.ordinal }
            ?: return MAX_SCALE
        val targetBase = target.mWidth
        if (targetBase <= 0f) return MAX_SCALE

        // headroom already consumed by the other scaled targets in this row
        val committed = row.filter { !it.isSpacer && it !== target && it.widthScaleGroup != Group.NONE.ordinal }
            .sumOf { key ->
                val g = Group.entries[key.widthScaleGroup]
                ((currentScales[g] ?: DEFAULT_SCALE) - 1f) * key.mWidth.toDouble()
            }.toFloat()

        val fillKey = row.firstOrNull { !it.isSpacer && it.mWidth == -1f }
        return if (fillKey != null) {
            val fillBase = 1f - row.filter { !it.isSpacer && it !== fillKey }.sumOf { it.mWidth.toDouble() }.toFloat()
            val available = fillBase - floor(fillBase, params) - committed
            if (available <= 0f) 1f else (1f + available / targetBase).coerceAtMost(MAX_SCALE)
        } else {
            // donors: resizable function keys not being scaled (same definition as applyToRow)
            val donors = row.filter { !it.isSpacer && it !== target && it.widthScaleGroup != Group.NONE.ordinal }
            if (donors.isEmpty()) return MAX_SCALE
            val donorBaseSum = donors.sumOf { it.mWidth.toDouble() }.toFloat()
            if (donorBaseSum <= 0f) return MAX_SCALE
            // the donor with the least headroom per unit of delta constrains the scale
            var maxTotalDelta = Float.MAX_VALUE
            donors.forEach { donor ->
                val base = donor.mWidth
                val maxShrink = base - floor(base, params)
                // a donor already at its floor contributes no headroom
                val maxDeltaFromDonor = maxShrink.coerceAtLeast(0f) * (donorBaseSum / base)
                maxTotalDelta = min(maxTotalDelta, maxDeltaFromDonor)
            }
            val available = maxTotalDelta - committed
            if (available <= 0f) 1f else (1f + available / targetBase).coerceAtMost(MAX_SCALE)
        }
    }

    private fun floor(base: Float, params: KeyboardParams): Float =
        max(DONOR_FLOOR_FACTOR * base, DONOR_FLOOR_FACTOR * params.mDefaultKeyWidth)
}

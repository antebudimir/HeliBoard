// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.view.inputmethod.EditorInfo
import helium314.keyboard.keyboard.Key.KeyParams
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.keyboard.KeyboardId
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.internal.KeyboardBuilder
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.keyboard.internal.UniqueKeysCache
import helium314.keyboard.keyboard.internal.keyboard_parser.KeyWidthScale
import helium314.keyboard.keyboard.internal.keyboard_parser.KeyWidthScale.Group
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.RichInputMethodSubtype
import helium314.keyboard.latin.utils.SubtypeUtilsAdditional
import helium314.keyboard.settings.dialogs.computeCap
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Dialog-level cap-logic test. The scaling math is covered by [KeyWidthScaleTest]; this test
 * targets the *new* phase-4 logic: [computeCap] must reflect [KeyWidthScale.maxScaleFor] for the
 * current row composition, and a committed delta from a sibling target must lower the cap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [
    ShadowInputMethodManager2::class,
    ShadowProximityInfo::class,
])
class KeyWidthScaleDialogTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val params = KeyboardParams(UniqueKeysCache.NO_CACHE)

    init {
        params.mId = KeyboardLayoutSet.getFakeKeyboardId(KeyboardElement.ALPHABET)
    }

    @Test fun `computeCap reflects maxScaleFor for current row composition`() {
        // build the keyboard with all scales = 1.0 to get true base rows
        KeyWidthScale.scaleProvider = { _, _ -> KeyWidthScale.DEFAULT_SCALE }
        val (_, baseRows) = buildKeyboard(KeyboardElement.ALPHABET, Locale.ENGLISH, "qwerty")
        val baseRowTypes = baseRows.map { KeyWidthScale.rowTypeOf(it) }
        val allOnes = Group.all.associateWith { KeyWidthScale.DEFAULT_SCALE }

        // for each resizable group present in a row, computeCap must equal maxScaleFor
        for (group in Group.all) {
            val rowIndex = baseRows.indexOfFirst { row -> row.any { it.widthScaleGroup == group.ordinal } }
            if (rowIndex < 0) continue
            val rowType = baseRowTypes[rowIndex] ?: continue
            val expected = KeyWidthScale.maxScaleFor(group, baseRows[rowIndex], rowType, params, allOnes)
            val actual = computeCap(group, baseRows, baseRowTypes, params, allOnes)
            assertEquals(expected, actual, 1e-4f, "cap for $group must equal maxScaleFor")
            // cap must be within the slider range
            assertTrue(actual >= 1.0f, "cap $actual < 1.0 for $group")
            assertTrue(actual <= KeyWidthScale.MAX_SCALE, "cap $actual > MAX_SCALE for $group")
        }
    }

    @Test fun `committed delta from sibling target lowers the cap`() {
        // bottom row: action and period are both targets, space is the fill key.
        // With action committed at 2.0, the cap for period must be <= the cap with action at 1.0.
        KeyWidthScale.scaleProvider = { _, _ -> KeyWidthScale.DEFAULT_SCALE }
        val (_, baseRows) = buildKeyboard(KeyboardElement.ALPHABET, Locale.ENGLISH, "qwerty")
        val baseRowTypes = baseRows.map { KeyWidthScale.rowTypeOf(it) }

        val rowIndex = baseRows.indexOfFirst { row -> row.any { it.widthScaleGroup == Group.PERIOD.ordinal } }
        assertTrue(rowIndex >= 0, "period row not found")
        val rowType = baseRowTypes[rowIndex]!!

        val capPeriodAlone = computeCap(
            Group.PERIOD, baseRows, baseRowTypes, params,
            Group.all.associateWith { KeyWidthScale.DEFAULT_SCALE },
        )
        val capPeriodWithActionCommitted = computeCap(
            Group.PERIOD, baseRows, baseRowTypes, params,
            Group.all.associateWith { KeyWidthScale.DEFAULT_SCALE } + mapOf(Group.ACTION to 2.0f),
        )
        assertTrue(
            capPeriodWithActionCommitted <= capPeriodAlone + 1e-4f,
            "cap with committed action (${capPeriodWithActionCommitted}) must be <= cap alone ($capPeriodAlone)",
        )
    }

    @Test fun `computeCap returns MAX_SCALE for group not in any row`() {
        KeyWidthScale.scaleProvider = { _, _ -> KeyWidthScale.DEFAULT_SCALE }
        val (_, baseRows) = buildKeyboard(KeyboardElement.ALPHABET, Locale.ENGLISH, "qwerty")
        val baseRowTypes = baseRows.map { KeyWidthScale.rowTypeOf(it) }
        // NUMPAD is not present in the qwerty layout
        val cap = computeCap(Group.NUMPAD, baseRows, baseRowTypes, params,
            Group.all.associateWith { KeyWidthScale.DEFAULT_SCALE })
        assertEquals(KeyWidthScale.MAX_SCALE, cap, 1e-4f)
    }

    @Test fun `dialog buildKeyboard produces positive key widths`() {
        // Regression: the dialog's buildKeyboard must use real geometry, not the fake test
        // ID (which has zero width/height and makes every key's absolute width 0, throwing
        // "key needs positive width and height" in Key's constructor).
        KeyWidthScale.scaleProvider = { _, _ -> KeyWidthScale.DEFAULT_SCALE }
        val (kb, rows) = helium314.keyboard.settings.dialogs.buildKeyboard(latinIME, KeyboardElement.ALPHABET)
        assertTrue(rows.isNotEmpty(), "dialog buildKeyboard returned no rows")
        val allKeys = rows.flatten()
        assertTrue(allKeys.isNotEmpty(), "dialog buildKeyboard returned no keys")
        allKeys.forEach { key ->
            assertTrue(key.mWidth > 0f, "key ${key.mCode} has non-positive width ${key.mWidth}")
        }
        // the keyboard itself must have a positive base width
        assertTrue(kb.mBaseWidth > 0, "keyboard base width is ${kb.mBaseWidth}")
    }

    // ---- helper (mirrors KeyWidthScaleTest.buildKeyboard) ----

    private fun buildKeyboard(element: KeyboardElement, locale: Locale, layout: String): Pair<Keyboard, List<List<KeyParams>>> {
        val editorInfo = EditorInfo()
        val subtype = SubtypeUtilsAdditional.createEmojiCapableAdditionalSubtype(locale, layout, true)
        val layoutParams = KeyboardLayoutSet.Params()
        val editorInfoField = KeyboardLayoutSet.Params::class.java.getDeclaredField("editorInfo").apply { isAccessible = true }
        editorInfoField.set(layoutParams, editorInfo)
        val subtypeField = KeyboardLayoutSet.Params::class.java.getDeclaredField("subtype").apply { isAccessible = true }
        subtypeField.set(layoutParams, RichInputMethodSubtype.get(subtype))
        val widthField = KeyboardLayoutSet.Params::class.java.getDeclaredField("keyboardWidth").apply { isAccessible = true }
        widthField.setInt(layoutParams, 500)
        val heightField = KeyboardLayoutSet.Params::class.java.getDeclaredField("keyboardHeight").apply { isAccessible = true }
        heightField.setInt(layoutParams, 300)

        val keysInRowsField = KeyboardBuilder::class.java.getDeclaredField("keysInRows").apply { isAccessible = true }
        val id = KeyboardId(element, layoutParams)
        val builder = KeyboardBuilder(latinIME, KeyboardParams(UniqueKeysCache.NO_CACHE))
        builder.load(id)
        @Suppress("UNCHECKED_CAST")
        return builder.build() to keysInRowsField.get(builder) as ArrayList<ArrayList<KeyParams>>
    }
}

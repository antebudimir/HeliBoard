// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodSubtype
import helium314.keyboard.keyboard.Key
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
import helium314.keyboard.keyboard.internal.keyboard_parser.KeyWidthScale.Row
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.RichInputMethodSubtype
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.SubtypeUtilsAdditional
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [
    ShadowInputMethodManager2::class,
    ShadowProximityInfo::class,
])
class KeyWidthScaleTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    private val params = KeyboardParams()

    // the preset the feature is verified against (matches the phase-1 dev override)
    private val preset = mapOf(
        Group.ACTION to 2.0f,
        Group.PERIOD to 2.0f,
        Group.DELETE to 1.5f,
    )

    init {
        params.mId = KeyboardLayoutSet.getFakeKeyboardId(KeyboardElement.ALPHABET)
        // inject scales via the test seam so the suite does not depend on SharedPreferences
        KeyWidthScale.scaleProvider = { group, _ -> preset[group] ?: 1.0f }
    }

    // ---- group mapping fixture (review note #2) ----

    @Test fun `group mapping - english qwerty`() {
        val (_, keys) = buildKeyboard(KeyboardElement.ALPHABET, Locale.ENGLISH, "qwerty")
        val allKeys = keys.flatten().filter { !it.isSpacer }
        // core keys always present in the alphabet layout: assert presence + correct group
        requireGroup(allKeys, Group.ACTION) { it.mBackgroundType == Key.BACKGROUND_TYPE_ACTION }
        requireGroup(allKeys, Group.DELETE) { it.mCode == KeyCode.DELETE }
        requireGroup(allKeys, Group.SHIFT) { it.mCode == KeyCode.SHIFT }
        requireGroup(allKeys, Group.SPACE) { it.mCode == Constants.CODE_SPACE }
        requireGroup(allKeys, Group.SYMBOL_ALPHA) { it.mCode == KeyCode.SYMBOL_ALPHA }
        // period/comma: codes are derived from the localized label (English: '.' and ',')
        requireGroup(allKeys, Group.PERIOD) { it.mCode == '.'.code }
        requireGroup(allKeys, Group.COMMA) { it.mCode == ','.code }
        // optional keys (present only when enabled): validate mapping if present, no presence requirement
        assertGroup(allKeys, Group.LANGUAGE) { it.mCode == KeyCode.LANGUAGE_SWITCH }
        assertGroup(allKeys, Group.EMOJI) { it.mCode == KeyCode.EMOJI }
        assertGroup(allKeys, Group.NUMPAD) { it.mCode == KeyCode.NUMPAD }
        assertGroup(allKeys, Group.DPAD) { it.mCode == KeyCode.DPAD }
        // letter keys must be NONE
        allKeys.filter { it.mLabel?.let { l -> l.length == 1 && l[0].isLetter() } == true }
            .forEach { assertEquals(Group.NONE.ordinal, it.widthScaleGroup, "letter key '${it.mLabel}' should be NONE") }
    }

    @Test fun `group mapping - arabic rtl`() {
        val (_, keys) = buildKeyboard(KeyboardElement.ALPHABET, Locale("ar"), "qwerty")
        val allKeys = keys.flatten().filter { !it.isSpacer }
        // locale-independent resizable keys (period/comma codes are locale-dependent, so skipped here)
        requireGroup(allKeys, Group.ACTION) { it.mBackgroundType == Key.BACKGROUND_TYPE_ACTION }
        requireGroup(allKeys, Group.DELETE) { it.mCode == KeyCode.DELETE }
        requireGroup(allKeys, Group.SHIFT) { it.mCode == KeyCode.SHIFT }
        requireGroup(allKeys, Group.SPACE) { it.mCode == Constants.CODE_SPACE }
        requireGroup(allKeys, Group.SYMBOL_ALPHA) { it.mCode == KeyCode.SYMBOL_ALPHA }
        assertGroup(allKeys, Group.LANGUAGE) { it.mCode == KeyCode.LANGUAGE_SWITCH }
        assertGroup(allKeys, Group.EMOJI) { it.mCode == KeyCode.EMOJI }
    }

    /** Assert every key matching [predicate] maps to [expected]; no presence requirement. */
    private fun assertGroup(keys: List<KeyParams>, expected: Group, predicate: (KeyParams) -> Boolean) {
        keys.filter(predicate).forEach {
            assertEquals(expected.ordinal, it.widthScaleGroup, "key '${it.mLabel}' (code ${it.mCode}) expected group $expected")
        }
    }

    /** Like [assertGroup] but also requires at least one matching key (for keys always present). */
    private fun requireGroup(keys: List<KeyParams>, expected: Group, predicate: (KeyParams) -> Boolean) {
        val matching = keys.filter(predicate)
        assertTrue(matching.isNotEmpty(), "no key matched for expected group $expected")
        assertGroup(keys, expected, predicate)
    }

    // ---- row identification ----

    @Test fun `row type - bottom row has space`() {
        val row = listOf(key(Constants.CODE_SPACE, 1f, Group.SPACE))
        assertEquals(Row.BOTTOM_ROW, KeyWidthScale.rowTypeOf(row))
    }

    @Test fun `row type - modifier row has delete`() {
        val row = listOf(key(KeyCode.DELETE, 0.15f, Group.DELETE), key(KeyCode.SHIFT, 0.15f, Group.SHIFT))
        assertEquals(Row.MODIFIER_ROW, KeyWidthScale.rowTypeOf(row))
    }

    @Test fun `row type - letter row is null`() {
        val row = listOf(key('a'.code, 1f, Group.NONE), key('b'.code, 1f, Group.NONE))
        assertNull(KeyWidthScale.rowTypeOf(row))
    }

    @Test fun `row type - non-standard delete row still identified`() {
        // delete in a row that also has letters (non-standard position) is still the modifier row
        val row = listOf(key('z'.code, 1f, Group.NONE), key(KeyCode.DELETE, 0.15f, Group.DELETE))
        assertEquals(Row.MODIFIER_ROW, KeyWidthScale.rowTypeOf(row))
    }

    // ---- compensation: fill-key row (space absorbs delta) ----

    @Test fun `space shrinks when action grows - no clamp`() {
        // bottom row: action (0.15, target), space (-1 fill), 8 letters * 0.05 = 0.40
        // non-fill base = 0.55, fillBase = 0.45, floor = max(0.225, 0.5*defaultKeyWidth)
        val action = key(KeyCode.UNSPECIFIED, 0.15f, Group.ACTION)
        val space = key(Constants.CODE_SPACE, -1f, Group.SPACE)
        val letters = (0 until 8).map { key(('a' + it).code, 0.05f, Group.NONE) }
        val row = letters + listOf(action, space)
        KeyWidthScale.applyToRow(row, Row.BOTTOM_ROW, params)
        // action 2.0x -> 0.30, delta = +0.15; fillBase - delta = 0.30 >= floor -> no clamp
        assertEquals(0.30f, action.mWidth, 1e-4f)
        val nonFillSum = row.filter { it.mWidth != -1f }.sumOf { it.mWidth.toDouble() }
        val fillWidth = 1.0 - nonFillSum
        // space shrank from 0.45 to 0.30
        assertEquals(0.30, fillWidth, 1e-4)
        assertEquals(1.0, nonFillSum + fillWidth, 1e-4)
    }

    @Test fun `space floor clamp - preset case`() {
        // bottom row: action (0.15) + period (0.15) targets, 11 letters * 0.05 = 0.55, space (-1 fill)
        // non-fill base = 0.85, fillBase = 0.15, floor = max(0.075, 0.5*defaultKeyWidth) = 0.075
        val action = key(KeyCode.UNSPECIFIED, 0.15f, Group.ACTION)
        val period = key(KeyCode.UNSPECIFIED, 0.15f, Group.PERIOD)
        val space = key(Constants.CODE_SPACE, -1f, Group.SPACE)
        val letters = (0 until 11).map { key(('a' + it).code, 0.05f, Group.NONE) }
        val row = letters + listOf(action, period, space)
        KeyWidthScale.applyToRow(row, Row.BOTTOM_ROW, params)
        // delta = 0.30 would drive space below its floor; clamped so space lands exactly on the floor
        val nonFillSum = row.filter { it.mWidth != -1f }.sumOf { it.mWidth.toDouble() }
        val fillWidth = 1.0 - nonFillSum
        val floor = maxOf(0.5 * 0.15, 0.5 * params.mDefaultKeyWidth)
        assertEquals(floor, fillWidth, 1e-4)
        // targets scaled back proportionally: applied delta = fillBase - floor
        val fillBase = 0.15
        val delta = 0.30
        val appliedDelta = fillBase - floor
        val expectedTarget = 0.15 + 0.15 * (appliedDelta / delta)
        assertEquals(expectedTarget, action.mWidth.toDouble(), 1e-4)
        assertEquals(expectedTarget, period.mWidth.toDouble(), 1e-4)
        assertEquals(1.0, nonFillSum + fillWidth, 1e-4)
    }

    // ---- compensation: donor row (shift shrinks when delete grows) ----

    @Test fun `shift shrinks when delete grows - single donor exact`() {
        // modifier row: shift (0.15, donor), delete (0.15, target). No fill key.
        val shift = key(KeyCode.SHIFT, 0.15f, Group.SHIFT)
        val delete = key(KeyCode.DELETE, 0.15f, Group.DELETE)
        val row = listOf(shift, delete)
        KeyWidthScale.applyToRow(row, Row.MODIFIER_ROW, params)
        // delete 1.5x -> 0.225, delta = +0.075. Single donor shift absorbs it exactly.
        assertEquals(0.225f, delete.mWidth, 1e-4f)
        assertEquals(0.15f - 0.075f, shift.mWidth, 1e-4f) // 0.075
        // row still sums to 1 (0.225 + 0.075 = 0.30, but base was 0.30 too)
        assertEquals(0.30f, shift.mWidth + delete.mWidth, 1e-4f)
    }

    @Test fun `donor floor respected`() {
        // a tiny donor that would be driven below its floor is clamped
        val shift = key(KeyCode.SHIFT, 0.10f, Group.SHIFT)
        val delete = key(KeyCode.DELETE, 0.10f, Group.DELETE)
        val row = listOf(shift, delete)
        KeyWidthScale.applyToRow(row, Row.MODIFIER_ROW, params)
        // delete 1.5x -> 0.15, delta = +0.05. shift base 0.10, floor = max(0.5*0.10, 0.5*defaultKeyWidth).
        // shift can shrink to at most its floor; it must not go below it.
        val floor = maxOf(0.5f * 0.10f, 0.5f * params.mDefaultKeyWidth)
        assertTrue(shift.mWidth >= floor - 1e-4f, "shift ${shift.mWidth} below floor $floor")
    }

    // ---- dynamic cap (review note #1) ----

    @Test fun `cap accounts for committed delta of other target`() {
        // bottom row: action (0.15) and period (0.15) both targets, space fill.
        val action = key(KeyCode.UNSPECIFIED, 0.15f, Group.ACTION)
        val period = key(KeyCode.UNSPECIFIED, 0.15f, Group.PERIOD)
        val space = key(Constants.CODE_SPACE, -1f, Group.SPACE)
        val letters = (0 until 11).map { key(('a' + it).code, 0.05f, Group.NONE) }
        val row = letters + listOf(action, period, space)
        // with action committed at 2.0, the period cap must be lower than the cap with action at 1.0
        val capPeriodAlone = KeyWidthScale.maxScaleFor(Group.PERIOD, row, Row.BOTTOM_ROW, params,
            mapOf(Group.ACTION to 1.0f, Group.PERIOD to 1.0f))
        val capPeriodWithActionCommitted = KeyWidthScale.maxScaleFor(Group.PERIOD, row, Row.BOTTOM_ROW, params,
            mapOf(Group.ACTION to 2.0f, Group.PERIOD to 1.0f))
        assertTrue(capPeriodWithActionCommitted <= capPeriodAlone,
            "cap with committed action (${capPeriodWithActionCommitted}) must be <= cap alone ($capPeriodAlone)")
    }

    @Test fun `cap is at least 1 and at most MAX_SCALE`() {
        val action = key(KeyCode.UNSPECIFIED, 0.15f, Group.ACTION)
        val space = key(Constants.CODE_SPACE, -1f, Group.SPACE)
        val letters = (0 until 14).map { key(('a' + it).code, 0.05f, Group.NONE) }
        val row = letters + listOf(action, space)
        val cap = KeyWidthScale.maxScaleFor(Group.ACTION, row, Row.BOTTOM_ROW, params,
            mapOf(Group.ACTION to 1.0f))
        assertTrue(cap >= 1.0f, "cap $cap < 1")
        assertTrue(cap <= KeyWidthScale.MAX_SCALE, "cap $cap > MAX_SCALE")
    }

    // ---- degenerate case: both shift and delete scaled, no donors ----

    @Test fun `both shift and delete scaled - row left unscaled`() {
        // modifier row: shift (0.15, scale 1.2) and delete (0.15, scale 1.5) are both targets.
        // No other resizable function keys remain as donors, so the row must be left unscaled.
        KeyWidthScale.scaleProvider = { group, _ ->
            when (group) {
                Group.DELETE -> 1.5f
                Group.SHIFT -> 1.2f
                else -> 1.0f
            }
        }
        val shift = key(KeyCode.SHIFT, 0.15f, Group.SHIFT)
        val delete = key(KeyCode.DELETE, 0.15f, Group.DELETE)
        val row = listOf(shift, delete)
        KeyWidthScale.applyToRow(row, Row.MODIFIER_ROW, params)
        // both keys must be at their base widths (unscaled)
        assertEquals(0.15f, shift.mWidth, 1e-4f)
        assertEquals(0.15f, delete.mWidth, 1e-4f)
        // restore the preset for subsequent tests
        KeyWidthScale.scaleProvider = { group, _ -> preset[group] ?: 1.0f }
    }

    // ---- all-defaults no-op + pref round-trip (through the real Settings.getValues() path) ----

    @Test fun `all defaults - no-op through real settings path`() {
        // clear the seam so scales come from Settings.getValues() (all 1.0 with no user config)
        KeyWidthScale.scaleProvider = null
        val (_, keys) = buildKeyboard(KeyboardElement.ALPHABET, Locale.ENGLISH, "qwerty")
        val allKeys = keys.flatten().filter { !it.isSpacer }
        // delete key must be at its base width (0.15 from functional_keys.json)
        val deleteKey = allKeys.first { it.mCode == KeyCode.DELETE }
        assertEquals(0.15f, deleteKey.mWidth, 1e-4f)
        // shift key must be at its base width (0.15)
        val shiftKey = allKeys.first { it.mCode == KeyCode.SHIFT }
        assertEquals(0.15f, shiftKey.mWidth, 1e-4f)
        // action key must be at its base width (0.15)
        val actionKey = allKeys.first { it.mBackgroundType == Key.BACKGROUND_TYPE_ACTION }
        assertEquals(0.15f, actionKey.mWidth, 1e-4f)
        // restore the seam
        KeyWidthScale.scaleProvider = { group, _ -> preset[group] ?: 1.0f }
    }

    @Test fun `pref round-trip - persisted value flows through to parsed width`() {
        // write a non-default pref value and verify it flows through Settings.getValues()
        KeyWidthScale.scaleProvider = null
        val context = latinIME
        val prefs = context.prefs()
        prefs.edit().putFloat("key_width_scale_delete", 1.5f).apply()
        // trigger a settings reload so SettingsValues picks up the new value
        val settings = Settings.getInstance()
        val current = settings.getCurrent()
        settings.loadSettings(context, current.mLocale, current.mInputAttributes)
        // build the keyboard and verify the delete key reflects the 1.5x scale
        val (_, keys) = buildKeyboard(KeyboardElement.ALPHABET, Locale.ENGLISH, "qwerty")
        val allKeys = keys.flatten().filter { !it.isSpacer }
        val deleteKey = allKeys.first { it.mCode == KeyCode.DELETE }
        // delete base = 0.15, scaled 1.5x = 0.225; shift (donor) absorbs the delta
        assertEquals(0.225f, deleteKey.mWidth, 1e-4f)
        // clean up: remove the pref and reload
        prefs.edit().remove("key_width_scale_delete").apply()
        settings.loadSettings(context, current.mLocale, current.mInputAttributes)
        // restore the seam
        KeyWidthScale.scaleProvider = { group, _ -> preset[group] ?: 1.0f }
    }

    // ---- helpers ----

    private fun key(code: Int, width: Float, group: Group): KeyParams {
        val kp = KeyParams("a", code, params, width, 0, Key.BACKGROUND_TYPE_NORMAL, null)
        kp.widthScaleGroup = group.ordinal
        return kp
    }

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

// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.dialogs

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import helium314.keyboard.keyboard.Key.KeyParams
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.keyboard.KeyboardId
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.MainKeyboardView
import helium314.keyboard.keyboard.internal.KeyboardBuilder
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.keyboard.internal.UniqueKeysCache
import helium314.keyboard.keyboard.internal.keyboard_parser.KeyWidthScale
import helium314.keyboard.keyboard.internal.keyboard_parser.KeyWidthScale.Group
import helium314.keyboard.keyboard.internal.keyboard_parser.KeyWidthScale.Row
import helium314.keyboard.latin.R
import helium314.keyboard.latin.RichInputMethodSubtype
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.ResourceUtils
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.prefs
import kotlinx.coroutines.delay

/**
 * Slider dialog for functional key width scales (fork feature).
 *
 * Shows one slider per [Group], a live keyboard preview, a per-row override section,
 * and reset/preset buttons. Caps are derived (not cached) from [KeyWidthScale.maxScaleFor]
 * on every composition, so they always reflect the current row composition and committed deltas.
 */
@Composable
fun KeyWidthScaleDialog(
    onDismissRequest: () -> Unit,
    onDone: () -> Unit,
) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()

    // in-progress scale values
    var globalScales by remember { mutableStateOf(loadGlobalScales(prefs)) }
    var rowOverrides by remember { mutableStateOf(loadRowOverrides(prefs)) }
    var sameForAllRows by remember { mutableStateOf(true) }
    var showPerRow by rememberSaveable { mutableStateOf(false) }

    // preview keyboard (display only)
    var previewKeyboard by remember { mutableStateOf<Keyboard?>(null) }
    // base rows for cap computation (all scales = 1.0)
    var baseRows by remember { mutableStateOf<List<List<KeyParams>>?>(null) }
    var baseRowTypes by remember { mutableStateOf<List<KeyWidthScale.Row?>?>(null) }
    // groups actually present in the current layout (sliders for absent groups are hidden)
    var presentGroups by remember { mutableStateOf<Set<Group>?>(null) }

    // params for cap computation (real geometry, not the fake test ID — the fake ID has
    // zero width/height, which would make every key's absolute width 0)
    val params = remember {
        val p = KeyboardParams(UniqueKeysCache.NO_CACHE)
        p.mId = buildKeyboardId(ctx, KeyboardElement.ALPHABET)
        p
    }

    // --- provider lifecycle (disposal-safe, condition 1) ---
    // Set the provider on enter, clear on dispose. The lambda reads the *state objects*
    // (not values), so it always sees the current in-progress scales.
    DisposableEffect(Unit) {
        val savedProvider = KeyWidthScale.scaleProvider
        KeyWidthScale.scaleProvider = { group, row ->
            if (row != null) {
                rowOverrides[group to row] ?: globalScales[group] ?: KeyWidthScale.DEFAULT_SCALE
            } else {
                globalScales[group] ?: KeyWidthScale.DEFAULT_SCALE
            }
        }
        onDispose {
            KeyWidthScale.scaleProvider = savedProvider
        }
    }

    // --- base keyboard build (all 1.0, for cap computation) ---
    // Built once; rebuilt when the dialog first appears. On rotation the activity is
    // recreated (no configChanges in the manifest), so this effect re-runs with fresh geometry.
    LaunchedEffect(Unit) {
        val savedProvider = KeyWidthScale.scaleProvider
        KeyWidthScale.scaleProvider = { _, _ -> KeyWidthScale.DEFAULT_SCALE }
        try {
            val (_, rows) = buildKeyboard(ctx, KeyboardElement.ALPHABET)
            baseRows = rows
            baseRowTypes = rows.map { KeyWidthScale.rowTypeOf(it) }
            presentGroups = rows.flatten()
                .mapNotNull { if (it.widthScaleGroup != Group.NONE.ordinal) Group.entries[it.widthScaleGroup] else null }
                .toSet()
        } finally {
            KeyWidthScale.scaleProvider = savedProvider
        }
    }

    // --- preview keyboard rebuild (debounced 250ms, condition 2: snapshot at schedule time) ---
    // INVARIANT: builds run on the main thread and are serialized — when the key
    // (globalScales, rowOverrides) changes, the previous effect's coroutine is cancelled
    // before the new one starts, so two builds can never overlap their set/restore pairs.
    // Do not move this onto a background dispatcher without reworking the provider guard.
    LaunchedEffect(globalScales, rowOverrides) {
        delay(250)
        // capture the scale snapshot at schedule time (condition 2)
        val snapshotGlobal = globalScales.toMap()
        val snapshotRow = rowOverrides.toMap()
        val savedProvider = KeyWidthScale.scaleProvider
        KeyWidthScale.scaleProvider = { group, row ->
            if (row != null) snapshotRow[group to row] ?: snapshotGlobal[group] ?: KeyWidthScale.DEFAULT_SCALE
            else snapshotGlobal[group] ?: KeyWidthScale.DEFAULT_SCALE
        }
        try {
            val (kb, _) = buildKeyboard(ctx, KeyboardElement.ALPHABET)
            previewKeyboard = kb
        } finally {
            KeyWidthScale.scaleProvider = savedProvider
        }
    }

    // --- cap computation (derived, not cached) ---
    fun capFor(group: Group): Float =
        computeCap(group, baseRows, baseRowTypes, params, globalScales)

    ThreeButtonAlertDialog(
        onDismissRequest = onDismissRequest,
        onConfirmed = {
            saveGlobalScales(prefs, globalScales)
            saveRowOverrides(prefs, rowOverrides)
            onDone()
        },
        confirmButtonText = stringResource(android.R.string.ok),
        cancelButtonText = stringResource(android.R.string.cancel),
        title = { Text(stringResource(R.string.prefs_key_width_scale)) },
        content = {
            val scrollState = rememberScrollState()
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(8.dp),
            ) {
                // live preview
                AndroidView(
                    factory = { context ->
                        MainKeyboardView(context, null).apply {
                            isFocusable = false
                            isFocusableInTouchMode = false
                        }
                    },
                    update = { view ->
                        previewKeyboard?.let { view.setKeyboard(it) }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp),
                )

                // one slider per group (only groups present in the current layout)
                Group.all.filter { presentGroups?.contains(it) == true }.forEach { group ->
                    val current = globalScales[group] ?: KeyWidthScale.DEFAULT_SCALE
                    val cap = capFor(group)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(group.name, modifier = Modifier.weight(0.4f))
                        Text("${(current * 100).toInt()}%", modifier = Modifier.weight(0.2f))
                    }
                    Slider(
                        value = current,
                        onValueChange = { globalScales = globalScales + (group to it) },
                        valueRange = KeyWidthScale.MIN_SCALE..cap,
                    )
                }

                // per-row section
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(R.string.prefs_key_width_scale_per_row))
                    Checkbox(
                        checked = sameForAllRows,
                        onCheckedChange = { sameForAllRows = it },
                    )
                }
                if (!sameForAllRows) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(stringResource(R.string.prefs_key_width_scale_show_per_row))
                        Checkbox(
                            checked = showPerRow,
                            onCheckedChange = { showPerRow = it },
                        )
                    }
                    if (showPerRow) {
                        Row.entries.forEach { row ->
                            Text(row.name, modifier = Modifier.padding(top = 8.dp))
                            Group.all.filter { presentGroups?.contains(it) == true }.forEach { group ->
                                val global = globalScales[group] ?: KeyWidthScale.DEFAULT_SCALE
                                val rowVal = rowOverrides[group to row] ?: global
                                val cap = capFor(group)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("${group.name} (${row.name})", modifier = Modifier.weight(0.5f))
                                    Text("${(rowVal * 100).toInt()}%", modifier = Modifier.weight(0.2f))
                                }
                                Slider(
                                    value = rowVal,
                                    onValueChange = { rowOverrides = rowOverrides + (group to row to it) },
                                    valueRange = KeyWidthScale.MIN_SCALE..cap,
                                )
                            }
                        }
                    }
                }

                // buttons
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = {
                        globalScales = Group.all.associateWith { KeyWidthScale.DEFAULT_SCALE }
                        rowOverrides = emptyMap()
                    }) {
                        Text(stringResource(R.string.prefs_key_width_scale_reset))
                    }
                    TextButton(onClick = {
                        globalScales = Group.all.associateWith { KeyWidthScale.DEFAULT_SCALE } + mapOf(
                            Group.ACTION to 2.0f,
                            Group.PERIOD to 2.0f,
                            Group.DELETE to 1.5f,
                        )
                    }) {
                        Text(stringResource(R.string.prefs_key_width_scale_preset))
                    }
                }
            }
        },
    )
}

// --- pref I/O helpers ---

private fun loadGlobalScales(prefs: SharedPreferences): Map<Group, Float> {
    val result = mutableMapOf<Group, Float>()
    Group.all.forEach { group ->
        val v = prefs.getFloat("key_width_scale_${group.prefName}", KeyWidthScale.DEFAULT_SCALE)
        if (v != KeyWidthScale.DEFAULT_SCALE) result[group] = v
    }
    return result
}

private fun loadRowOverrides(prefs: SharedPreferences): Map<Pair<Group, Row>, Float> {
    val result = mutableMapOf<Pair<Group, Row>, Float>()
    Group.all.forEach { group ->
        Row.entries.forEach { row ->
            val rowName = if (row == Row.MODIFIER_ROW) "modifier_row" else "bottom_row"
            val v = prefs.getFloat("key_width_scale_${group.prefName}_$rowName", KeyWidthScale.DEFAULT_SCALE)
            if (v != KeyWidthScale.DEFAULT_SCALE) result[group to row] = v
        }
    }
    return result
}

private fun saveGlobalScales(prefs: SharedPreferences, scales: Map<Group, Float>) {
    val editor = prefs.edit()
    Group.all.forEach { group ->
        val key = "key_width_scale_${group.prefName}"
        val v = scales[group] ?: KeyWidthScale.DEFAULT_SCALE
        if (v == KeyWidthScale.DEFAULT_SCALE) editor.remove(key) else editor.putFloat(key, v)
    }
    editor.apply()
}

private fun saveRowOverrides(prefs: SharedPreferences, overrides: Map<Pair<Group, Row>, Float>) {
    val editor = prefs.edit()
    Group.all.forEach { group ->
        Row.entries.forEach { row ->
            val rowName = if (row == Row.MODIFIER_ROW) "modifier_row" else "bottom_row"
            val key = "key_width_scale_${group.prefName}_$rowName"
            val v = overrides[group to row] ?: KeyWidthScale.DEFAULT_SCALE
            if (v == KeyWidthScale.DEFAULT_SCALE) editor.remove(key) else editor.putFloat(key, v)
        }
    }
    editor.apply()
}

// --- cap computation (testable, derived not cached) ---

/**
 * Compute the maximum scale for [group] given the base rows (all scales = 1.0), the row types,
 * the keyboard params, and the current in-progress global scales (committed deltas).
 *
 * Returns [KeyWidthScale.MAX_SCALE] if the group is not present in any row (no cap needed).
 */
fun computeCap(
    group: Group,
    baseRows: List<List<KeyParams>>?,
    baseRowTypes: List<KeyWidthScale.Row?>?,
    params: KeyboardParams,
    globalScales: Map<Group, Float>,
): Float {
    val rows = baseRows ?: return KeyWidthScale.MAX_SCALE
    val types = baseRowTypes ?: return KeyWidthScale.MAX_SCALE
    val rowIndex = rows.indexOfFirst { row -> row.any { it.widthScaleGroup == group.ordinal } }
    if (rowIndex < 0) return KeyWidthScale.MAX_SCALE
    val rowType = types[rowIndex] ?: return KeyWidthScale.MAX_SCALE
    return KeyWidthScale.maxScaleFor(group, rows[rowIndex], rowType, params, globalScales)
}

// --- keyboard build helper ---

/**
 * Build a [KeyboardId] with real geometry and the user's actual subtype, mirroring the
 * production path in [helium314.keyboard.keyboard.KeyboardSwitcher]. The fake test ID
 * ([KeyboardLayoutSet.getFakeKeyboardId]) has zero width/height and must not be used here:
 * it makes every key's absolute width 0 and [KeyboardBuilder.build] throws
 * "key needs positive width and height".
 */
internal fun buildKeyboardId(context: Context, element: KeyboardElement): KeyboardId {
    val sv = Settings.getValues()
    val params = KeyboardLayoutSet.Params()
    params.editorInfo = EditorInfo()
    params.subtype = RichInputMethodSubtype.get(SubtypeSettings.getSelectedSubtype(context.prefs()))
    params.settingsValues = sv
    params.keyboardWidth = ResourceUtils.getKeyboardWidth(context, sv)
    params.keyboardHeight = ResourceUtils.getKeyboardHeight(context.resources, sv)
    return KeyboardId(element, params)
}

internal fun buildKeyboard(context: Context, element: KeyboardElement): Pair<Keyboard, List<List<KeyParams>>> {
    val id = buildKeyboardId(context, element)
    val builder = KeyboardBuilder(context, KeyboardParams(UniqueKeysCache.NO_CACHE))
    builder.load(id)
    val kb = builder.build()
    @Suppress("UNCHECKED_CAST")
    val rows = try {
        val field = KeyboardBuilder::class.java.getDeclaredField("keysInRows").apply { isAccessible = true }
        field.get(builder) as ArrayList<ArrayList<KeyParams>>
    } catch (e: Exception) {
        emptyList()
    }
    return kb to rows
}

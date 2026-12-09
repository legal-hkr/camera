@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package sh.hnet.camera.ui.settings

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import sh.hnet.camera.R
import sh.hnet.camera.ui.components.DialogConfirmButton
import sh.hnet.camera.ui.components.SettingsGroup
import sh.hnet.camera.ui.components.SettingsPage
import sh.hnet.camera.ui.components.settingsRowColors

/** A license a shipped component comes under. */
private enum class License { APACHE, MIT, GPL }

/** A shipped component, its license, and the license's text as the component gives it (its own copyright line), where the app shows it. */
private class Component(val name: String, val license: License, val text: Int? = null)

/**
 * What ships in the app and under which license (checked against the release runtime classpath;
 * update when a dependency is added), and the authors whose work the app's own code is ported from:
 * all Apache 2.0 but RCD, the photo processing's demosaicing, ported from RawTherapee's
 * `rtengine/rcd_demosaic.cc` (GPL-3.0, as the app), Jamy Lafenetre's implementation of the
 * handheld multi-frame merge, whose parameters and details the photo processing follows (MIT), and
 * Björn Ottosson's Oklab, the color space of the photo processing's color grid (public domain or
 * MIT, its matrices taken under MIT).
 */
private val COMPONENTS = listOf(
    Component("AndroidX (Jetpack Compose, Material 3, Navigation 3, DataStore, Lifecycle, Activity, Core, ExifInterface)", License.APACHE, R.raw.apache_license_2_0),
    Component("zxing-cpp", License.APACHE, R.raw.apache_license_2_0),
    Component("Ratio Corrected Demosaicing (Luis Sanz Rodríguez, Ingo Weyrich; RawTherapee)", License.GPL),
    Component("Handheld Multi-Frame Super-Resolution (Jamy Lafenetre)", License.MIT, R.raw.mit_license_handheld_sr),
    Component("Oklab (Björn Ottosson)", License.MIT, R.raw.mit_license_oklab),
    Component("Kotlin", License.APACHE, R.raw.apache_license_2_0),
    Component("kotlinx.coroutines", License.APACHE, R.raw.apache_license_2_0),
    Component("kotlinx.serialization", License.APACHE, R.raw.apache_license_2_0),
    Component("Guava", License.APACHE, R.raw.apache_license_2_0),
    Component("Okio", License.APACHE, R.raw.apache_license_2_0),
    Component("JSpecify", License.APACHE, R.raw.apache_license_2_0),
    Component("JetBrains Java Annotations", License.APACHE, R.raw.apache_license_2_0),
    Component("Material Symbols", License.APACHE, R.raw.apache_license_2_0),
)

/**
 * Settings › About › Licenses: each component and its license, the text on tap (the GPL's on the
 * app's own license page, [onOpenGpl]).
 */
@Composable
fun LicensesScreen(onBack: () -> Unit, onOpenGpl: () -> Unit) {
    val resources = LocalResources.current
    // The component whose license is shown (its place in the list)
    var showing by rememberSaveable { mutableStateOf<Int?>(null) }
    val apache = stringResource(R.string.label_apache_license)
    val mit = stringResource(R.string.label_mit_license)
    val gpl = stringResource(R.string.label_about_license_name)
    fun nameOf(kind: License) = when (kind) {
        License.APACHE -> apache
        License.MIT -> mit
        License.GPL -> gpl
    }
    SettingsPage(title = stringResource(R.string.label_licenses), onBack = onBack) {
        SettingsGroup {
            COMPONENTS.forEachIndexed { index, component ->
                row { shapes ->
                    SegmentedListItem(
                        onClick = { if (component.license == License.GPL) onOpenGpl() else showing = index },
                        shapes = shapes,
                        colors = settingsRowColors(),
                        supportingContent = { Text(nameOf(component.license)) },
                    ) {
                        Text(component.name)
                    }
                }
            }
        }
    }
    showing?.let { COMPONENTS.getOrNull(it) }?.let { component ->
        val raw = component.text ?: return@let
        val licenseText = remember(resources, raw) { resources.openRawResource(raw).bufferedReader().use { it.readText() } }
        AlertDialog(
            onDismissRequest = { showing = null },
            title = { Text(nameOf(component.license)) },
            text = {
                SelectionContainer(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    Text(licenseText, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { DialogConfirmButton(onClick = { showing = null }) { Text(stringResource(R.string.button_close)) } },
        )
    }
}

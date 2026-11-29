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
private enum class License { APACHE, GPL }

/**
 * What ships in the app and under which license (checked against the release runtime classpath;
 * update when a dependency is added), and the authors whose work the app's own code is ported from:
 * all Apache 2.0 but RCD, the photo processing's demosaicing, ported from RawTherapee's
 * `rtengine/rcd_demosaic.cc` (GPL-3.0, as the app).
 */
private val COMPONENTS = listOf(
    "AndroidX (Jetpack Compose, Material 3, Navigation 3, DataStore, Lifecycle, Activity, Core, ExifInterface)" to License.APACHE,
    "zxing-cpp" to License.APACHE,
    "Ratio Corrected Demosaicing (Luis Sanz Rodríguez, Ingo Weyrich; RawTherapee)" to License.GPL,
    "Kotlin" to License.APACHE,
    "kotlinx.coroutines" to License.APACHE,
    "kotlinx.serialization" to License.APACHE,
    "Guava" to License.APACHE,
    "Okio" to License.APACHE,
    "JSpecify" to License.APACHE,
    "JetBrains Java Annotations" to License.APACHE,
    "Material Symbols" to License.APACHE,
)

/**
 * Settings › About › Licenses: each component and its license, the text on tap (the GPL's on the
 * app's own license page, [onOpenGpl]).
 */
@Composable
fun LicensesScreen(onBack: () -> Unit, onOpenGpl: () -> Unit) {
    val resources = LocalResources.current
    val licenseText = remember(resources) { resources.openRawResource(R.raw.apache_license_2_0).bufferedReader().use { it.readText() } }
    var showing by rememberSaveable { mutableStateOf(false) }
    val license = stringResource(R.string.label_apache_license)
    val gpl = stringResource(R.string.label_about_license_name)
    SettingsPage(title = stringResource(R.string.label_licenses), onBack = onBack) {
        SettingsGroup {
            COMPONENTS.forEach { (name, kind) ->
                row { shapes ->
                    SegmentedListItem(
                        onClick = { if (kind == License.GPL) onOpenGpl() else showing = true },
                        shapes = shapes,
                        colors = settingsRowColors(),
                        supportingContent = { Text(if (kind == License.GPL) gpl else license) },
                    ) {
                        Text(name)
                    }
                }
            }
        }
    }
    if (showing) {
        AlertDialog(
            onDismissRequest = { showing = false },
            title = { Text(license) },
            text = {
                SelectionContainer(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    Text(licenseText, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { DialogConfirmButton(onClick = { showing = false }) { Text(stringResource(R.string.button_close)) } },
        )
    }
}

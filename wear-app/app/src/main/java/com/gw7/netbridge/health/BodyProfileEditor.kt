package com.gw7.netbridge.health

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.sync.HealthUserProfile
import com.gw7.netbridge.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun StepControl(label: String, value: Int, range: IntRange, change: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Button(
            onClick = { change(value - 1) },
            enabled = value > range.first,
            modifier = Modifier.size(40.dp)
        ) {
            Text("−")
        }
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            WatchDetail(label, centered = true)
        }
        Button(
            onClick = { change(value + 1) },
            enabled = value < range.last,
            modifier = Modifier.size(40.dp)
        ) {
            Text("+")
        }
    }
}

@Composable
internal fun BodyProfileEditor(store: HealthRecordStore, initial: HealthUserProfile?,
                               cancel: () -> Unit, startAfterSave: Boolean = false, saved: (HealthUserProfile) -> Unit) {
    var height by remember { mutableIntStateOf(initial?.heightCm?.roundToInt() ?: 170) }
    var weight by remember { mutableIntStateOf(initial?.weightKg?.roundToInt() ?: 70) }
    var age by remember { mutableIntStateOf(initial?.age ?: 30) }
    var sex by remember { mutableStateOf(initial?.sex ?: "male") }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    WatchExpressivePage {
        item { WatchHeading(stringResource(R.string.wear_body_profile_title), pageTitle = true) }
        item { StepControl(stringResource(R.string.wear_body_profile_height_fmt, height), height, 40..250) { height = it } }
        item { StepControl(stringResource(R.string.wear_body_profile_weight_fmt, weight), weight, 5..400) { weight = it } }
        item { StepControl(stringResource(R.string.wear_body_profile_age_fmt, age), age, 1..120) { age = it } }
        item { WatchListAction(
            stringResource(R.string.wear_body_profile_sex),
            stringResource(if (sex == "male") R.string.wear_body_profile_male_switch else R.string.wear_body_profile_female_switch)
        ) {
            sex = if (sex == "male") "female" else "male"
        } }
        if (failed) item { WatchDetail(stringResource(R.string.wear_body_profile_save_failed)) }
        item { WatchListAction(stringResource(if (startAfterSave) R.string.wear_body_profile_save_start else R.string.wear_body_profile_save), enabled = !saving, primary = true) {
            val profile = HealthUserProfile(height.toDouble(), weight.toDouble(), sex, age)
            saving = true
            scope.launch {
                try {
                    failed = !store.saveProfile(profile)
                    if (!failed) saved(profile)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
                finally { saving = false }
            }
        } }
        item { WatchListAction(stringResource(R.string.wear_body_profile_cancel), enabled = !saving) { cancel() } }
    }
}

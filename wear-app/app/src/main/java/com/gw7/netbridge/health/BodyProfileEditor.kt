package com.gw7.netbridge.health

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.Text
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.sync.HealthUserProfile
import com.gw7.netbridge.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun StepControl(label: String, value: Int, range: IntRange, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { change(value - 1) }, enabled = value > range.first) { Text("−") }
        Box(Modifier.weight(1f)) { WatchDetail(label, centered = true) }
        Button(onClick = { change(value + 1) }, enabled = value < range.last) { Text("+") }
    }
}

@Composable
internal fun BodyProfileEditor(store: HealthRecordStore, initial: HealthUserProfile?,
                               cancel: () -> Unit, startAfterSave: Boolean = false, saved: (HealthUserProfile) -> Unit) {
    var height by remember { mutableIntStateOf(initial?.heightCm?.roundToInt() ?: 170) }
    var weight by remember { mutableIntStateOf(initial?.weightKg?.roundToInt() ?: 70) }
    var age by remember { mutableIntStateOf(initial?.age ?: 30) }
    var sex by remember { mutableStateOf(initial?.sex) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    WatchPage {
        item { WatchHeading("Body profile", pageTitle = true) }
        item { WatchDetail("Check all values before saving on this watch.") }
        item { StepControl("Height $height cm", height, 40..250) { height = it } }
        item { StepControl("Weight $weight kg", weight, 5..400) { weight = it } }
        item { StepControl("Age $age", age, 1..120) { age = it } }
        item { WatchAction("Sex", sex ?: "Select male or female") {
            sex = if (sex == "male") "female" else "male"
        } }
        if (startAfterSave) item {
            WatchDetail("Save & continue starts the measurement and saves the result. Touch both electrodes now.")
        }
        if (failed) item { WatchDetail("Profile could not be saved. Check local Health settings.") }
        item { WatchAction("Save & continue", enabled = !saving && sex != null, primary = true) {
            val profile = HealthUserProfile(height.toDouble(), weight.toDouble(), checkNotNull(sex), age)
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
        item { WatchAction("Cancel", enabled = !saving) { cancel() } }
    }
}

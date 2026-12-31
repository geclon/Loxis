package com.gw7.netbridge.health.activity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Only retirement of master Health access (or a data wipe) invalidates a workout. */
internal class WorkoutAuthorization {
    private val generation = MutableStateFlow(0L)
    val changes = generation.asStateFlow()

    fun settingsCommitted(previouslyEnabled: Boolean, nowEnabled: Boolean) {
        if (previouslyEnabled != nowEnabled) retire()
    }

    fun retire() { generation.update { it + 1L } }
    fun valid(captured: Long) = captured == generation.value
}

/** Initial OS grants are a per-workout ceiling. Revocation closes that session;
 * later grants do not broaden the sources it can open. */
internal class WorkoutPermissionFence(permissions: Set<String>, granted: (String) -> Boolean) {
    private val initial = permissions.filterTo(mutableSetOf(), granted)
    fun allows(permission: String, granted: (String) -> Boolean) = permission in initial && granted(permission)
    fun valid(granted: (String) -> Boolean) = initial.all(granted)
}

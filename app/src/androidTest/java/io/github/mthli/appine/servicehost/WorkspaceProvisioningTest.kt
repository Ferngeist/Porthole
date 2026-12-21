package io.github.mthli.appine.servicehost

import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mthli.appine.AppCaller
import io.github.mthli.appine.AppWorkspaces
import io.github.mthli.appine.LocalWorkspace
import io.github.mthli.appine.PackageIdentity
import io.github.mthli.appine.PortholeActivity
import io.github.mthli.appine.PortholeViewModel
import io.github.mthli.appine.WorkspaceNaming
import io.github.mthli.appine.WorkspaceNetworkSwitch
import io.github.mthli.appine.WorkspaceOwners
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class WorkspaceProvisioningTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val appWorkspaces = AppWorkspaces.get(context)
    private val local = LocalWorkspace(context)
    private val network = WorkspaceNetworkSwitch(context)
    private val owners = WorkspaceOwners(context)

    @Test
    fun denialCreatesNoStore() {
        val caller = portholeCaller()
        val key = "deny-${UUID.randomUUID().toString().take(8)}"
        val before = local.names().toSet()
        val outcome = appWorkspaces.request(caller, key, network = true)
        val token = checkNotNull(outcome.approval)
        assertFalse(outcome.granted)
        val candidate = checkNotNull(outcome.workspace)
        assertEquals(before, local.names().toSet())
        assertNotNull(appWorkspaces.approval(token))
        assertFalse(appWorkspaces.decide(token, allow = false))
        assertNull(appWorkspaces.approval(token))
        assertFalse(local.contains(candidate))
        assertNull(appWorkspaces.ownerOf(candidate))
        assertNull(appWorkspaces.resolve(caller, key))
        assertEquals(before, local.names().toSet())
    }

    @Test
    fun approvalHandlesNameCollisions() {
        val caller = portholeCaller()
        val base = WorkspaceNaming.slug(caller.label)
        val createdBase = !local.contains(base) && local.create(base)
        val key = "collision-${UUID.randomUUID().toString().take(8)}"
        val outcome = appWorkspaces.request(caller, key, network = false)
        val candidate = checkNotNull(outcome.workspace)
        val token = checkNotNull(outcome.approval)
        assertTrue(candidate != base)
        assertTrue(local.contains(base))
        try {
            assertTrue(appWorkspaces.decide(token, allow = true))
            assertTrue(local.contains(candidate))
            assertEquals(candidate, appWorkspaces.resolve(caller, key)?.workspace)
            assertEquals(key, appWorkspaces.ownerOf(candidate)?.key)
            assertTrue(local.contains(base))
            if (createdBase) assertNull(appWorkspaces.ownerOf(base))
        } finally {
            removeWorkspace(candidate)
            if (createdBase) removeWorkspace(base)
        }
    }

    @Test
    fun laterNetworkAccessRequiresConsent() {
        val caller = portholeCaller()
        val key = "network-${UUID.randomUUID().toString().take(8)}"
        val initial = appWorkspaces.request(caller, key, network = false)
        val workspace = checkNotNull(initial.workspace)
        try {
            assertTrue(appWorkspaces.decide(checkNotNull(initial.approval), allow = true))
            val ws = checkNotNull(appWorkspaces.resolve(caller, key)?.workspace)
            assertEquals(workspace, ws)
            assertFalse(network.enabled(ws))

            val later = appWorkspaces.request(caller, key, network = true)
            assertFalse(later.granted)
            assertEquals(ws, later.workspace)
            assertFalse(later.network)
            assertFalse(network.enabled(ws))
            val approval = checkNotNull(later.approval)
            assertEquals(ws, appWorkspaces.approval(approval)?.workspace)
            assertTrue(checkNotNull(appWorkspaces.approval(approval)).network)

            assertTrue(appWorkspaces.decide(approval, allow = true))
            assertTrue(network.enabled(ws))
            assertTrue(
                checkNotNull(appWorkspaces.resolve(caller, key)).network,
            )
        } finally {
            removeWorkspace(workspace)
        }
    }

    @Test
    fun openingAMissingStoreReportsItAndRefreshesWithoutRecreating() {
        val existing = "unowned-${UUID.randomUUID().toString().take(8)}"
        val missing = "missing-${UUID.randomUUID().toString().take(8)}"
        assertTrue(local.create(existing))
        try {
            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.refreshNames()
                }
                await("unowned store listed") { existing in viewModel.state.value.names }
                scenario.onActivity { viewModel.openWorkspace(missing) }
                await("missing store reported") {
                    val error = viewModel.state.value.openError
                    error != null && "missing" in error
                }
                await("list refreshed") { viewModel.state.value.openingName == null }
                assertFalse(local.contains(missing))
                assertFalse(missing in viewModel.state.value.names)
                assertTrue(existing in viewModel.state.value.names)
            }
        } finally {
            removeWorkspace(existing)
        }
    }

    @Test
    fun returningToPortholeRefreshesWorkspacesCreatedMeanwhile() {
        val external = "resume-${UUID.randomUUID().toString().take(8)}"
        ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
            lateinit var viewModel: PortholeViewModel
            scenario.onActivity {
                viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
            }
            await("initial list loaded") { !viewModel.state.value.namesLoading }
            scenario.moveToState(Lifecycle.State.STARTED)
            assertTrue(local.create(external))
            try {
                scenario.moveToState(Lifecycle.State.RESUMED)
                await("resumed list refreshed") { external in viewModel.state.value.names }
            } finally {
                removeWorkspace(external)
            }
        }
    }

    private fun portholeCaller(): AppCaller =
        checkNotNull(
            PackageIdentity.resolveCaller(context.packageManager, context.packageName, Process.myUid()),
        )

    private fun removeWorkspace(name: String) {
        owners.remove(name)
        network.set(name, false)
        File(LocalWorkspace.directory(context), name).deleteRecursively()
    }

    private fun await(
        label: String,
        ready: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(50)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
    }
}

package io.github.mthli.appine

import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class WorkspaceDetailsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val local = LocalWorkspace(context)
    private val owners = WorkspaceOwners(context)
    private val network = WorkspaceNetworkSwitch(context)

    @Test
    fun unownedDetailsSurviveRecreationWithoutObsoleteControls() {
        val name = unique()
        assertTrue(local.create(name))
        try {
            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.openWorkspace(name)
                }
                await("unowned workspace") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == name && current.owner == null
                }
                scenario.onActivity { viewModel.onCommandChange("echo saved") }
                scenario.recreate()
                await("recreated workspace") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == name && current.command == "echo saved"
                }
                val device = UiDevice.getInstance(instrumentation)
                device.expectText("Unowned")
                device.expectText("Network")
                device.expectText("Advanced")
                device.expectText("Run command")
                device.expectText("Jobs")
                assertFalse(device.hasObject(By.text("Detach")))
                assertFalse(device.hasObject(By.text("Check Alpine")))
                assertFalse(device.hasObject(By.text("New workspace")))
                assertFalse(device.hasObject(By.text("Keep running")))
            }
        } finally {
            cleanup(name)
        }
    }

    @Test
    fun ownedDetailsShowOwnerDetachAndJobsAcrossRecreation() {
        val name = unique()
        val key = "details-${UUID.randomUUID().toString().take(8)}"
        assertTrue(local.create(name))
        val owner = checkNotNull(PackageIdentity.installedOwner(context.packageManager, context.packageName))
        assertTrue(owners.save(WorkspaceOwnerRecord(name, key, owner)))
        try {
            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.openWorkspace(name)
                }
                await("owned workspace") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == name && current.owner != null
                }
                scenario.recreate()
                await("recreated owned workspace") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == name && current.owner != null
                }
                val device = UiDevice.getInstance(instrumentation)
                device.expectText("Owner")
                device.expectText("Detach")
                device.expectText("Network")
                device.expectText("Advanced")
                device.expectText("Jobs")
                assertFalse(device.hasObject(By.text("Unowned")))
            }
        } finally {
            cleanup(name)
        }
    }

    private fun unique() = "details-${UUID.randomUUID().toString().take(8)}"

    private fun cleanup(name: String) {
        owners.remove(name)
        network.set(name, false)
        File(LocalWorkspace.directory(context), name).deleteRecursively()
    }

    private fun UiDevice.expectText(text: String) {
        assertTrue("Missing text: $text", wait(Until.hasObject(By.text(text)), UI_TIMEOUT))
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
        const val UI_TIMEOUT = 15_000L
        const val TIMEOUT_MS = 30_000L
    }
}

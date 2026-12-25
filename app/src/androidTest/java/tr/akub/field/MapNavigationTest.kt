package tr.akub.field

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MapNavigationTest {
    @Test
    fun offlineTargetAndCancellation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as FieldApp
        instrumentation.runOnMainSync {
            val store = ViewModelStore()
            try {
                val vm =
                    ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[
                        FieldModel::class.java]
                val start = Pos(41.67, 26.55, 42.0)
                val pin = Pin("Üs", Kind.BASE, Pos(41.68, 26.57, 52.0))
                val d = Destination(pin, owner = "ekip")
                vm.directions(d, TravelMode.WALK, start, false)
                assertEquals(RoutePhase.DIRECT, vm.trip?.phase)
                assertEquals(OFFLINE_ROUTE, vm.trip?.reason)
                assertEquals(pin, vm.target)
                assertEquals("ekip", vm.targetOwner)
                vm.fullMap = true
                vm.fullMap = false
                assertEquals(pin, vm.target)
                vm.directions(d, TravelMode.DRIVE, null, true)
                assertEquals(RoutePhase.WAITING, vm.trip?.phase)
                vm.updateRoute(null, pin.point, false)
                assertEquals(RoutePhase.DIRECT, vm.trip?.phase)
                vm.lock(pin)
                assertNull(vm.trip)
                assertNull(vm.targetOwner)
                vm.clearSiteLock()
                assertNull(vm.target)
            } finally {
                store.clear()
            }
        }
    }
}

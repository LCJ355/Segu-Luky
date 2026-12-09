package com.intercom.segluky

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class SafetyStateStoreTest {

    @After
    fun cleanup() {
        SafetyStateStore.update { SafetySnapshot() }
    }

    @Test
    fun resetKeepsTheVehicleProfileForTheSensorPreview() {
        SafetyStateStore.update {
            it.copy(
                vehicleProfile = VehicleProfile.MOTO,
                phase = SafetyPhase.MONITORING,
                detail = "Monitor activo"
            )
        }
        SafetyStateStore.reset()

        val snapshot = SafetyStateStore.snapshot.value
        assertEquals(VehicleProfile.MOTO, snapshot.vehicleProfile)
        assertEquals(SafetyPhase.STOPPED, snapshot.phase)
        assertEquals("", snapshot.detail)
    }
}

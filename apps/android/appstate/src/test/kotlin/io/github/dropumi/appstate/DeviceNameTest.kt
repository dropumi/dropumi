// SPDX-License-Identifier: MPL-2.0
package io.github.dropumi.appstate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNameTest {
    @Test
    fun onlyTheCoresOwnPatternIsADefaultName() {
        assertTrue(DeviceName.isDefault("Dropumi-3FA9"))
        assertTrue(DeviceName.isDefault("Dropumi-1A2B"))
        assertFalse(DeviceName.isDefault("Dropumi-3fa9"))
        assertFalse(DeviceName.isDefault("Dropumi-3FA"))
        assertFalse(DeviceName.isDefault("Dropumi-3FA9 "))
        assertFalse(DeviceName.isDefault("Maya's phone"))
        assertFalse(DeviceName.isDefault(null))
    }

    @Test
    fun suggestionIsTheFirstNameThatIsNotBlankTrimmed() {
        assertEquals("Galaxy A54", DeviceName.suggestion(null, "  ", " Galaxy A54 ", "SM-A546B"))
        assertEquals("SM-A546B", DeviceName.suggestion(null, "", "SM-A546B"))
        assertNull(DeviceName.suggestion(null, " \t"))
        assertNull(DeviceName.suggestion())
    }
}

// SPDX-FileCopyrightText: 2026 Jean-Cyril Poiraud <jclgms@gmail.com>
// SPDX-License-Identifier: AGPL-3.0-only
package com.etwow.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleScooterTransportTest {

    @Test
    fun `la temporisation double puis plafonne`() {
        assertEquals(2_000L, nextRetryDelay(1_000L))
        assertEquals(8_000L, nextRetryDelay(4_000L))
        assertEquals(RETRY_MAX_MS, nextRetryDelay(20_000L))
        assertEquals(RETRY_MAX_MS, nextRetryDelay(RETRY_MAX_MS))
    }

    @Test
    fun `les noms connus sont acceptes`() {
        assertTrue(isScooterName("E-TWOW"))
        assertTrue(isScooterName("GTSport"))
        assertTrue(isScooterName("TK-SIM"))
        assertTrue(isScooterName("BR2262e-s-1234"))
        assertTrue(isScooterName("ET-WOW 42"))
        assertFalse(isScooterName("iPhone"))
    }
}

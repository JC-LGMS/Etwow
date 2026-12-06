// SPDX-FileCopyrightText: 2026 Jean-Cyril Poiraud <jclgms@gmail.com>
// SPDX-License-Identifier: AGPL-3.0-only
package com.etwow.ble

import com.etwow.data.Connection

/**
 * Liaison avec la trottinette. Deux implémentations : BLE réel et simulateur.
 * Le transport ne décode rien : il remonte les notifications brutes.
 */
interface ScooterTransport {
    interface Listener {
        fun onConnection(state: Connection, name: String?, address: String?)
        fun onNotification(bytes: ByteArray)
        fun onLog(line: String)
    }

    fun start()
    fun stop()

    /** Rend false si la trame n'a pas pu être remise à la liaison (pas de caractéristique). */
    fun write(frame: ByteArray): Boolean
}

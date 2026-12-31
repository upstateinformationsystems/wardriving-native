// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

// JVM actual: no BLE transport exists on the JVM (tests exercise the pure
// tick/gate/decode paths only, never connect()).
internal actual suspend fun bleTransportFor(
    identifier: String,
    name: String?,
    onDebug: ((String) -> Unit)?,
): org.meshtastic.sdk.RadioTransport =
    throw UnsupportedOperationException("BLE transport is iOS-only; JVM target is for unit tests")

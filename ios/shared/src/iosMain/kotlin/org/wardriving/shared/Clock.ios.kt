// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/** iOS epoch-ms clock via Foundation. */
internal actual fun nowEpochMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

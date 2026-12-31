// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import WidgetKit
import SwiftUI

@main
struct WardrivingWidgetBundle: WidgetBundle {
    var body: some Widget {
        WardrivingWidget()
        SurveyLiveActivity()
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later

plugins {
    alias(libs.plugins.agp.app) apply false
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

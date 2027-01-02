package net.af0.where

internal val flavorLibraries =
    listOf(
        apache("Maps Compose, Maps KTX", "Copyright © Google LLC", "com.google.maps.android:"),
        // Not open source itself. The asset has the notices of the open source code inside it, and is
        // generated from the AARs by PlayServicesLicensesTask (build.gradle.kts).
        Library(
            "Google Play services",
            "Copyright © Google LLC",
            "Third-party notices",
            "play-services.txt",
            modules = listOf("com.google.android.gms:"),
        ),
    )

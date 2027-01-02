package net.af0.where

internal val flavorLibraries =
    listOf(
        // The asset is upstream's platform/android/LICENSE.md, which also covers the C++ libraries
        // compiled into MapLibre. Update it along with the dependency.
        Library(
            "MapLibre Native",
            "Copyright © 2021 MapLibre contributors",
            "BSD 2-Clause License",
            "maplibre.txt",
            modules = listOf("org.maplibre.gl:android-sdk"),
        ),
        Library(
            "MapLibre Gestures",
            "Copyright © 2018 Mapbox, 2024 MapLibre contributors",
            "BSD 2-Clause License",
            "maplibre-gestures.txt",
            modules = listOf("org.maplibre.gl:maplibre-android-gestures"),
        ),
        Library(
            "MapLibre Java (GeoJSON, Turf)",
            "Copyright © 2018 Mapbox",
            "MIT License",
            "maplibre-java.txt",
            modules = listOf("org.maplibre.gl:android-sdk-geojson", "org.maplibre.gl:android-sdk-turf"),
        ),
        apache("Timber", "Copyright © 2013 Jake Wharton", "com.jakewharton.timber:"),
    )

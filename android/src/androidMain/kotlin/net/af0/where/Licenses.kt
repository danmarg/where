package net.af0.where

/** Third-party code in the app. The iOS counterpart is `ios/Sources/Where/Settings.bundle`. */
internal data class Library(
    val name: String,
    val copyright: String,
    val license: String,
    /** The license text, in `assets/licenses`. */
    val asset: String,
    /** Attribution from the library's NOTICE file, which Apache-2.0 requires passing on. */
    val notice: String? = null,
    /**
     * Prefixes of the `group:module` ids this entry covers; LicensesTest checks that every shipped
     * module has one. Empty for code bundled inside another library.
     */
    val modules: List<String> = emptyList(),
)

internal const val APACHE_2 = "Apache License 2.0"
internal const val APACHE_2_ASSET = "apache-2.0.txt"

internal fun apache(
    name: String,
    copyright: String,
    vararg modules: String,
    notice: String? = null,
) = Library(name, copyright, APACHE_2, APACHE_2_ASSET, notice, modules.toList())

private val commonLibraries =
    listOf(
        apache("Accompanist", "Copyright © 2020 The Android Open Source Project", "com.google.accompanist:"),
        apache("AndroidX, Jetpack Compose", "Copyright © The Android Open Source Project", "androidx."),
        apache("Compose Multiplatform", "Copyright © JetBrains s.r.o.", "org.jetbrains.compose."),
        apache("Gson", "Copyright © 2008 Google Inc.", "com.google.code.gson:"),
        apache("Guava ListenableFuture", "Copyright © 2007 The Guava Authors", "com.google.guava:"),
        // Dual licensed, LGPL-2.1-or-later or Apache-2.0; used here under the latter.
        apache("Java Native Access (JNA)", "Copyright © Timothy Wall and contributors", "net.java.dev.jna:"),
        apache(
            "Kotlin standard library",
            "Copyright © 2010–2024 JetBrains s.r.o. and Kotlin Programming Language contributors",
            "org.jetbrains.kotlin:",
            "org.jetbrains:annotations",
            notice =
                "Kotlin Compiler\n" +
                    "Copyright 2010-2024 JetBrains s.r.o and respective authors and developers",
        ),
        apache(
            "kotlinx.coroutines, kotlinx.serialization, kotlinx-io, atomicfu",
            "Copyright © JetBrains s.r.o. and contributors",
            "org.jetbrains.kotlinx:",
            notice =
                "kotlinx.coroutines library.\n" +
                    "Copyright 2016-2025 JetBrains s.r.o and contributors\n\n" +
                    "kotlinx.serialization library.\n" +
                    "Copyright 2017-2019 JetBrains s.r.o and respective authors and developers\n\n" +
                    "kotlinx-io library.\n" +
                    "Copyright 2017-2023 JetBrains s.r.o and respective authors and developers\n\n" +
                    "kotlinx.atomicfu library.\n" +
                    "Copyright 2017 JetBrains s.r.o and respective authors and developers",
        ),
        apache("Ktor", "Copyright © JetBrains s.r.o.", "io.ktor:"),
        Library("libffi (in JNA)", "Copyright © Anthony Green, Red Hat, Inc and others", "MIT License", "libffi.txt"),
        Library("libsodium", "Copyright © Frank Denis", "ISC License", "libsodium.txt"),
        apache("MOKO Resources, MOKO Graphics", "Copyright © 2019 IceRock Development", "dev.icerock.moko:"),
        apache(
            "multiplatform-crypto-libsodium-bindings",
            "Copyright © 2020 Ugljesa Jovanovic",
            "com.ionspin.kotlin:",
        ),
        apache("OkHttp, Okio", "Copyright © Square, Inc.", "com.squareup.okhttp3:", "com.squareup.okio:"),
        Library("Protocol Buffers (in Tink)", "Copyright © 2008 Google Inc.", "BSD 3-Clause License", "protobuf.txt"),
        Library(
            "Public Suffix List (in OkHttp)",
            "Mozilla Foundation and contributors",
            "Mozilla Public License 2.0",
            "public-suffix-list.txt",
        ),
        Library(
            "resource-loader",
            "Copyright © Libly - Terl Tech Ltd",
            "MIT License",
            "resource-loader.txt",
            modules = listOf("com.goterl:"),
        ),
        Library(
            "SLF4J",
            "Copyright © 2004–2022 QOS.ch Sarl (Switzerland)",
            "MIT License",
            "slf4j.txt",
            modules = listOf("org.slf4j:"),
        ),
        apache("SQLDelight", "Copyright © 2016 Square, Inc.", "app.cash.sqldelight:"),
        Library(
            "ThreeTen (in the Kotlin standard library's kotlin.time)",
            "Copyright © 2007-present, Stephen Colebourne & Michael Nascimento Santos",
            "BSD 3-Clause License",
            "threeten.txt",
        ),
        apache("Tink", "Copyright © Google LLC", "com.google.crypto.tink:"),
        apache("ZXing", "Copyright © 2007 ZXing authors", "com.google.zxing:"),
        apache("ZXing Android Embedded", "Copyright © ZXing authors, Journey Mobile", "com.journeyapps:"),
    )

/** Everything in this build, including what only its flavor ships ([flavorLibraries]). */
internal val libraries: List<Library> = (commonLibraries + flavorLibraries).sortedBy { it.name.lowercase() }

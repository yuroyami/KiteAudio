/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.buildplugins.abi

import org.jetbrains.amper.plugins.Configurable

@Configurable
interface AbiCheckSettings {
    /** Directory of the committed JVM ABI dump, relative to the module directory. The file is `<module>.api`. */
    val dumpDir: String get() = "api/jvm"

    /** Whether the check also covers the Android classes. Set it for a module with public API that only Android has. */
    val android: Boolean get() = false

    /** Directory of the committed Android ABI dump, relative to the module directory. The file is `<module>.api`. */
    val androidDumpDir: String get() = "api/android"

    /**
     * Platforms of the merged klib ABI dump, such as `iosArm64` and `js`. Empty means no klib check.
     * The klib check reads the klibs that `./kotlin build` wrote, so it needs a build of each platform first.
     */
    val klibPlatforms: List<String> get() = emptyList()

    /** Directory of the committed klib ABI dump, relative to the module directory. The file is `<module>.klib.api`. */
    val klibDumpDir: String get() = "api"
}

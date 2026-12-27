package com.henry.dalapp.host

/** Where the phone and the Windows window look for a newer official release. */
object DalappRelease {
    const val LATEST_API = "https://api.github.com/repos/Hhhhenrry-HA/Dalapp/releases/latest"

    /** Release asset suffix of the Windows installer, set by the release workflow. */
    const val WINDOWS_INSTALLER_SUFFIX = "-windows-x64.msi"
}

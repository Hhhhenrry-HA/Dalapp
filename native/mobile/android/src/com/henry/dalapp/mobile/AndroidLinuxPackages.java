package com.henry.dalapp.mobile;

import android.content.res.AssetManager;

/** Optional embedded Linux distribution; target facts and pin come from the trusted caller. */
public final class AndroidLinuxPackages {
    private AndroidLinuxPackages() {}

    /** Call off the Android UI thread. Reads only the selected asset from this APK. */
    public static LinuxPackageAssets.Receipt verify(
            AssetManager assets, String trustedManifestSha256, String targetOs, String targetMachine)
            throws LinuxPackageAssets.Failure {
        return LinuxPackageAssets.verify(name -> assets.open(name, AssetManager.ACCESS_STREAMING),
                LinuxAssetCatalog.INDEX, trustedManifestSha256, targetOs, targetMachine);
    }
}

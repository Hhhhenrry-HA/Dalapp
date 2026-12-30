package com.henry.dalapp.mobile;

import android.content.res.AssetManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;

/** Optional embedded Linux distribution; target facts and pin come from the trusted caller. */
public final class AndroidLinuxPackages {
    private AndroidLinuxPackages() {}

    public static String manifestPin() {
        return LinuxAssetCatalog.INDEX == null ? "" : LinuxAssetCatalog.INDEX.pin();
    }

    /** The APK and its build-pinned catalog are immutable. Never extract an executable. */
    public static InputStream upload(AssetManager assets, String machine) throws IOException {
        verify(assets, manifestPin(), "Linux", machine);
        String source = LinuxPackageAssets.Target.select("Linux", machine).resource();
        InputStream index = assets.open(LinuxPackageAssets.MANIFEST, AssetManager.ACCESS_STREAMING);
        try {
            return new SequenceInputStream(index, assets.open(source, AssetManager.ACCESS_STREAMING));
        } catch (IOException e) {
            index.close();
            throw e;
        }
    }

    /** Call off the Android UI thread. Reads only the selected asset from this APK. */
    public static LinuxPackageAssets.Receipt verify(
            AssetManager assets, String trustedManifestSha256, String targetOs, String targetMachine)
            throws LinuxPackageAssets.Failure {
        return LinuxPackageAssets.verify(name -> assets.open(name, AssetManager.ACCESS_STREAMING),
                LinuxAssetCatalog.INDEX, trustedManifestSha256, targetOs, targetMachine);
    }
}

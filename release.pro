# SPDX-License-Identifier: GPL-3.0-only
-keep,allowoptimization class cv.nguoiquanli.fbbg.FacebookModule {
    public <init>();
    public void onModuleLoaded(...);
    public void onPackageReady(...);
}
-dontwarn androidx.annotation.**

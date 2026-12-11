# SPDX-License-Identifier: GPL-3.0-only
-keep,allowoptimization class com.nguoiquanli.fbbg.FacebookModule {
    public <init>();
    public void onModuleLoaded(...);
    public void onPackageReady(...);
}
-dontwarn androidx.annotation.**

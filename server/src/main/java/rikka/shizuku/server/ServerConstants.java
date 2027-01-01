package rikka.shizuku.server;

import moe.shizuku.server.BuildConfig;

public class ServerConstants {

    public static final int MANAGER_APP_NOT_FOUND = 50;

    // Part of the Shizuku API contract with client apps, must not be renamed.
    public static final String PERMISSION = "moe.shizuku.manager.permission.API_V23";
    public static final String MANAGER_APPLICATION_ID = "com.acer51_doctom.huzuku";
    public static final String REQUEST_PERMISSION_ACTION = MANAGER_APPLICATION_ID + ".intent.action.REQUEST_PERMISSION";

    // Reported as the server patch version, so that the running server shows the app version (e.g. 13.7).
    public static final int PATCH_VERSION = BuildConfig.VERSION_MINOR;

    public static final int BINDER_TRANSACTION_getApplications = 10001;
}

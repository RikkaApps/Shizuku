package rikka.shizuku.server;

public class ServerConstants {

    public static final int MANAGER_APP_NOT_FOUND = 50;

    public static final String PERMISSION = "moe.shizuku.manager.permission.API_V23";
    public static final String MANAGER_APPLICATION_ID = "moe.shizuku.privileged.api";
    public static final String REQUEST_PERMISSION_ACTION = MANAGER_APPLICATION_ID + ".intent.action.REQUEST_PERMISSION";
    /** The permission dialog's token: an extra of its intent, given back in its answer. */
    public static final String REQUEST_PERMISSION_TOKEN = MANAGER_APPLICATION_ID + ".intent.extra.REQUEST_PERMISSION_TOKEN";

    public static final int BINDER_TRANSACTION_getApplications = 10001;
    /** The manager's challenge: answered with the HMAC-SHA256 of its nonce under the start token. */
    public static final int BINDER_TRANSACTION_answerChallenge = 10002;
}

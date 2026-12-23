package rikka.shizuku.server;

import static android.Manifest.permission.WRITE_SECURE_SETTINGS;
import static rikka.shizuku.ShizukuApiConstants.ATTACH_APPLICATION_API_VERSION;
import static rikka.shizuku.ShizukuApiConstants.ATTACH_APPLICATION_PACKAGE_NAME;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_PERMISSION_GRANTED;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_PATCH_VERSION;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_SECONTEXT;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_UID;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_VERSION;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE;
import static rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED;
import static rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME;
import static rikka.shizuku.server.ServerConstants.MANAGER_APPLICATION_ID;
import static rikka.shizuku.server.ServerConstants.PERMISSION;

import android.content.ComponentName;
import android.content.Context;
import android.content.IContentProvider;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.UserInfo;
import android.ddm.DdmHandleAppName;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hamondev.shevery.api.SheveryApiConstants;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import kotlin.collections.ArraysKt;
import moe.shizuku.api.BinderContainer;
import moe.shizuku.common.util.BuildUtils;
import moe.shizuku.common.util.InstalledPackagesCompat;
import moe.shizuku.common.util.OsUtils;
import moe.shizuku.server.IShizukuApplication;
import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.DeviceIdleControllerApis;
import rikka.hidden.compat.PackageManagerApis;
import rikka.hidden.compat.UserManagerApis;
import rikka.parcelablelist.ParcelableListSlice;
import rikka.rish.RishConfig;
import rikka.shizuku.ShizukuApiConstants;
import rikka.shizuku.errorprotect.ErrorProtect;
import rikka.shizuku.server.api.IContentProviderUtils;
import rikka.shizuku.server.util.Android17Compat;
import rikka.shizuku.server.util.ClientPackageValidator;
import rikka.shizuku.server.util.HandlerUtil;
import rikka.shizuku.server.util.ManagerApplicationLookup;
import rikka.shizuku.server.util.ManagerUserResolver;
import rikka.shizuku.server.util.UserHandleCompat;

public class ShizukuService extends Service<ShizukuUserServiceManager, ShizukuClientManager, ShizukuConfigManager> {

    private static final String TAG = "Shizuku";
    private static final long HEARTBEAT_INTERVAL_MS = 5_000L;
    private static final ExecutorService BINDER_DISPATCH_EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "shevery-binder-dispatch");
        t.setDaemon(true);
        return t;
    });

    public static void main(String[] args) {
        try {
            Log.i(TAG, "Starting Shizuku server (pid=" + android.os.Process.myPid() + ", uid=" + android.os.Process.myUid() + ")...");
            DdmHandleAppName.setAppName("shizuku_server", 0);
            RishConfig.setLibraryPath(System.getProperty("shizuku.library.path"));

            Looper.prepareMainLooper();
            new ShizukuService();
            Looper.loop();
        } catch (Throwable tr) {
            Log.e(TAG, "Fatal exception in Shizuku server main", tr);
            System.exit(1);
        }
    }

    private static void waitSystemService(String name) {
        while (ServiceManager.getService(name) == null) {
            try {
                LOGGER.i("service " + name + " is not started, wait 200ms.");
                Thread.sleep(200);
            } catch (InterruptedException e) {
                LOGGER.w(e.getMessage(), e);
            }
        }
    }

    private static volatile int managerUserId = ManagerUserResolver.USER_SYSTEM;

    public static int getManagerUserId() {
        return managerUserId;
    }

    public static ApplicationInfo getManagerApplicationInfo() {
        return Android17Compat.getApplicationInfo(MANAGER_APPLICATION_ID, 0, managerUserId);
    }

    public static List<Integer> getUserIdsNoThrow() {
        return ManagerUserResolver.dispatchUsers(queryUserIdsNoThrow(), managerUserId, getCurrentUserIdNoThrow());
    }

    private static volatile boolean userQueryFailureLogged;

    // The hidden-compat user id helper silently falls back to user 0 alone when getUsers fails.
    @Nullable
    private static List<Integer> queryUserIdsNoThrow() {
        try {
            List<Integer> userIds = new ArrayList<>();
            for (UserInfo user : UserManagerApis.getUsers(true, true, true)) {
                userIds.add(user.id);
            }
            return userIds;
        } catch (Throwable tr) {
            if (!userQueryFailureLogged) {
                userQueryFailureLogged = true;
                LOGGER.w(tr, "getUsers");
            }
            return null;
        }
    }

    @Nullable
    private static Integer getCurrentUserIdNoThrow() {
        try {
            Object result = android.app.ActivityManager.class.getMethod("getCurrentUser").invoke(null);
            return result instanceof Integer ? (Integer) result : null;
        } catch (Throwable tr) {
            LOGGER.w(tr, "getCurrentUser");
            return null;
        }
    }

    @Nullable
    private static Boolean isSystemUserFullNoThrow() {
        try {
            UserInfo info = UserManagerApis.getUserInfo(ManagerUserResolver.USER_SYSTEM);
            return info == null ? null : (info.flags & ManagerUserResolver.FLAG_FULL) != 0;
        } catch (Throwable tr) {
            LOGGER.w(tr, "getUserInfo");
            return null;
        }
    }

    private static int getProfileGroupIdNoThrow(@Nullable UserInfo userInfo) {
        if (userInfo == null) return ManagerUserResolver.NO_PROFILE_GROUP_ID;
        try {
            return UserInfo.class.getField("profileGroupId").getInt(userInfo);
        } catch (Throwable tr) {
            return ManagerUserResolver.NO_PROFILE_GROUP_ID;
        }
    }

    private static ManagerApplicationLookup.Result<ManagerUserResolver.Match<ApplicationInfo>> lookupManagerApplication() {
        return ManagerApplicationLookup.resolve(
                () -> ManagerUserResolver.findManager(isSystemUserFullNoThrow(), queryUserIdsNoThrow(), getCurrentUserIdNoThrow(),
                        managerUserId, userId -> {
                            ApplicationInfo info = Android17Compat.getApplicationInfoOrThrow(MANAGER_APPLICATION_ID, 0, userId);
                            if (info != null && (info.sourceDir == null || info.sourceDir.isEmpty())) {
                                throw new IllegalStateException("Manager APK path is unavailable");
                            }
                            return info;
                        }),
                () -> {
                    Android17Compat.invalidate("package");
                    android.os.SystemClock.sleep(1_000L);
                });
    }

    @SuppressWarnings({"FieldCanBeLocal"})
    private final Handler mainHandler = new Handler(Looper.myLooper());
    private final ShizukuClientManager clientManager;
    private final ShizukuConfigManager configManager;
    private volatile int managerAppId;
    private Runnable heartbeatRunnable;
    private final ApkChangedListener managerApkListener = this::onManagerApkChanged;
    private final ExecutorService managerLookupExecutor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "manager-package-lookup");
        thread.setDaemon(true);
        return thread;
    });

    private void onManagerApkChanged() {
        managerLookupExecutor.execute(() -> {
            ManagerApplicationLookup.Result<ManagerUserResolver.Match<ApplicationInfo>> result = lookupManagerApplication();
            if (result.application != null) {
                managerUserId = result.application.userId;
                managerAppId = UserHandleCompat.getAppId(result.application.value.uid);
                ApkChangedObservers.stop(managerApkListener);
                ApkChangedObservers.start(result.application.value.sourceDir, managerApkListener);
            } else if (result.confirmedMissing) {
                LOGGER.w("manager app is confirmed uninstalled in all users, exiting...");
                System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
            } else {
                Log.w(TAG, "Manager package lookup unavailable; keeping server alive", result.failure);
                mainHandler.postDelayed(this::onManagerApkChanged, 5_000L);
            }
        });
    }

    public ShizukuService() {
        super();

        HandlerUtil.setMainHandler(mainHandler);

        LOGGER.i("starting server...");

        waitSystemService("package");
        waitSystemService(Context.ACTIVITY_SERVICE);
        waitSystemService(Context.USER_SERVICE);
        waitSystemService(Context.APP_OPS_SERVICE);

        ManagerApplicationLookup.Result<ManagerUserResolver.Match<ApplicationInfo>> lookup = lookupManagerApplication();
        ApplicationInfo ai = lookup.application != null ? lookup.application.value : null;
        if (ai == null) {
            if (lookup.confirmedMissing) {
                Log.e(TAG, "Manager application " + MANAGER_APPLICATION_ID + " is confirmed missing");
                System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
            }
            System.exit(ServerConstants.MANAGER_APP_LOOKUP_UNAVAILABLE);
            throw new IllegalStateException("Manager package lookup unavailable after retries", lookup.failure);
        }

        assert ai != null;
        managerUserId = lookup.application.userId;
        // ai.uid includes the user id when the manager lives in a secondary user.
        managerAppId = UserHandleCompat.getAppId(ai.uid);
        LOGGER.i("manager resolved in user %d", managerUserId);

        configManager = getConfigManager();
        clientManager = getClientManager();

        ApkChangedObservers.start(ai.sourceDir, managerApkListener);

        BinderSender.register(this);

        if (configManager.getErrorProtectEnabled()) {
            applyErrorProtectState(true);
        }

        mainHandler.post(() -> {
            sendBinderToManager();
            sendBinderToClient();
        });
    }

    private void applyErrorProtectState(boolean enabled) {
        if (heartbeatRunnable != null) {
            mainHandler.removeCallbacks(heartbeatRunnable);
            heartbeatRunnable = null;
        }

        if (enabled) {
            if (!ErrorProtect.isStarted()) {
                LOGGER.i("Starting ErrorProtect watchdog...");
                ErrorProtect.start(
                        ErrorProtect.DEFAULT_TIMEOUT_MS,
                        ErrorProtect.DEFAULT_POLL_INTERVAL_MS,
                        new ErrorProtect.Listener() {
                            @Override
                            public void onServiceRecovered(@NonNull String name) {
                                LOGGER.i("ErrorProtect: system service '%s' recovered, refreshing bindings", name);
                                Android17Compat.invalidate(name);
                                mainHandler.post(() -> {
                                    if (Context.ACTIVITY_SERVICE.equals(name)) {
                                        BinderSender.register(ShizukuService.this);
                                    }
                                    if (Context.ACTIVITY_SERVICE.equals(name)
                                            || "package".equals(name)
                                            || Context.USER_SERVICE.equals(name)) {
                                        sendBinderToManager();
                                        sendBinderToClient();
                                    }
                                });
                            }

                            @Override
                            public void onFatalFault(@NonNull String reason) {
                                LOGGER.e("ErrorProtect detected fatal fault (%s), terminating server for recovery", reason);
                            }
                        }
                );
                LOGGER.i("ErrorProtect watchdog started");
            }

            Runnable heartbeat = new Runnable() {
                @Override
                public void run() {
                    if (!ErrorProtect.isStarted()) return;
                    ErrorProtect.beat();
                    mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
                }
            };
            heartbeatRunnable = heartbeat;
            ErrorProtect.beat();
            mainHandler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS);
        } else {
            if (ErrorProtect.isStarted()) {
                ErrorProtect.stop();
                LOGGER.i("ErrorProtect watchdog stopped");
            }
        }
    }

    @Override
    public ShizukuUserServiceManager onCreateUserServiceManager() {
        return new ShizukuUserServiceManager();
    }

    @Override
    public ShizukuClientManager onCreateClientManager() {
        return new ShizukuClientManager(getConfigManager());
    }

    @Override
    public ShizukuConfigManager onCreateConfigManager() {
        return new ShizukuConfigManager();
    }

    @Override
    public boolean checkCallerManagerPermission(String func, int callingUid, int callingPid) {
        return UserHandleCompat.getAppId(callingUid) == managerAppId;
    }

    public static boolean isShizukuStubActive(int userId) {
        return Android17Compat.getApplicationInfo(ServerConstants.SHIZUKU_STUB_APPLICATION_ID, 0, userId) != null;
    }

    private int checkCallingPermission() {
        try {
            int pid = Binder.getCallingPid();
            int uid = Binder.getCallingUid();
            ShizukuConfig.PackageEntry entry = configManager.find(uid);
            if (entry != null) {
                if (entry.isAllowed()) {
                    return PackageManager.PERMISSION_GRANTED;
                }
                if (entry.isDenied()) {
                    return PackageManager.PERMISSION_DENIED;
                }
            }
            if (ActivityManagerApis.checkPermission(ServerConstants.PERMISSION, pid, uid) == PackageManager.PERMISSION_GRANTED) {
                return PackageManager.PERMISSION_GRANTED;
            }
            int userId = UserHandleCompat.getUserId(uid);
            if (isShizukuStubActive(userId)) {
                return ActivityManagerApis.checkPermission(ServerConstants.LEGACY_SHIZUKU_PERMISSION, pid, uid);
            }
            return PackageManager.PERMISSION_DENIED;
        } catch (Throwable tr) {
            LOGGER.w(tr, "checkCallingPermission");
            return PackageManager.PERMISSION_DENIED;
        }
    }

    @Override
    public boolean checkCallerPermission(String func, int callingUid, int callingPid, @Nullable ClientRecord clientRecord) {
        if (UserHandleCompat.getAppId(callingUid) == managerAppId) {
            return true;
        }
        if (clientRecord != null) {
            return false;
        }

        // Keep metadata queries available to authorized legacy callers. Operations
        // with a capability requirement must use the attached client's grant.
        switch (func) {
            case "getVersion":
            case "getUid":
            case "checkPermission":
            case "getSELinuxContext":
                return checkCallingPermission() == PackageManager.PERMISSION_GRANTED;
            default:
                return false;
        }
    }

    @Override
    public void exit() {
        try {
            enforceManagerPermission("exit");
        } catch (SecurityException e) {
            if (checkCallingPermission() != PackageManager.PERMISSION_GRANTED) {
                throw e;
            }
        }
        LOGGER.i("exit");
        if (heartbeatRunnable != null) {
            mainHandler.removeCallbacks(heartbeatRunnable);
            heartbeatRunnable = null;
        }
        ErrorProtect.stop();
        System.exit(0);
    }

    @Override
    public void attachUserService(IBinder binder, Bundle options) {
        enforceManagerPermission("func");
        super.attachUserService(binder, options);
    }

    @Override
    public void attachApplication(IShizukuApplication application, Bundle args) {
        if (application == null || args == null) {
            return;
        }

        String requestPackageName = args.getString(ATTACH_APPLICATION_PACKAGE_NAME);
        if (requestPackageName == null) {
            return;
        }
        int apiVersion = args.getInt(ATTACH_APPLICATION_API_VERSION, -1);

        int callingPid = Binder.getCallingPid();
        int callingUid = Binder.getCallingUid();
        boolean isManager;
        ClientRecord clientRecord = null;

        List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid);
        try {
            ClientPackageValidator.enforcePackageOwnership(callingUid, requestPackageName, packages);
        } catch (SecurityException e) {
            LOGGER.w(e.getMessage());
            throw e;
        }

        isManager = MANAGER_APPLICATION_ID.equals(requestPackageName);

        clientRecord = clientManager.findClient(callingUid, callingPid);
        if (clientRecord == null) {
            clientRecord = clientManager.addClient(callingUid, callingPid, application, requestPackageName, apiVersion);
            if (clientRecord == null) {
                clientRecord = clientManager.findClient(callingUid, callingPid);
            }
        }
        if (clientRecord != null) {
            if (!clientRecord.packageName.equals(requestPackageName)) {
                throw new SecurityException("Client package changed during attach");
            }
            clientManager.replaceCallback(clientRecord, application);
        }
        if (clientRecord == null) {
            LOGGER.w("Add client failed");
            return;
        }

        LOGGER.d("attachApplication: %s %d %d", requestPackageName, callingUid, callingPid);

        int replyServerVersion = ShizukuApiConstants.SERVER_VERSION;
        if (apiVersion == -1) {
            replyServerVersion = 12;
        }

        Bundle reply = new Bundle();
        reply.putInt(BIND_APPLICATION_SERVER_UID, OsUtils.getUid());
        reply.putInt(BIND_APPLICATION_SERVER_VERSION, replyServerVersion);
        reply.putString(BIND_APPLICATION_SERVER_SECONTEXT, OsUtils.getSELinuxContext());
        reply.putInt(BIND_APPLICATION_SERVER_PATCH_VERSION, ShizukuApiConstants.SERVER_PATCH_VERSION);
        reply.putInt(SheveryApiConstants.BIND_APPLICATION_FEATURES, SheveryApiConstants.FEATURE_BATCH_PROPERTIES);
        reply.putInt(SheveryApiConstants.BIND_APPLICATION_SUPPORTED_CAPABILITIES, SheveryApiConstants.MASK_CAPABILITIES);
        reply.putInt(SheveryApiConstants.BIND_APPLICATION_CAPABILITIES,
                isManager ? SheveryApiConstants.MASK_CAPABILITIES : clientRecord.capabilities);
        if (!isManager) {
            reply.putBoolean(BIND_APPLICATION_PERMISSION_GRANTED, Objects.requireNonNull(clientRecord).allowed);
            reply.putBoolean(BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE, false);
        } else {
            reply.putBoolean(BIND_APPLICATION_PERMISSION_GRANTED, true);
            try {
                Android17Compat.grantRuntimePermission(MANAGER_APPLICATION_ID,
                        WRITE_SECURE_SETTINGS, UserHandleCompat.getUserId(callingUid));
            } catch (Throwable e) {
                LOGGER.w(e, "grant WRITE_SECURE_SETTINGS");
            }
        }
        try {
            application.bindApplication(reply);
        } catch (Throwable e) {
            Log.e(TAG, "Failed to call bindApplication for " + requestPackageName, e);
            LOGGER.w(e, "attachApplication");
        }
    }

    @Override
    public void showPermissionConfirmation(int requestCode, @NonNull ClientRecord clientRecord, int callingUid, int callingPid, int userId) {
        PackageInfo pi = Android17Compat.getPackageInfo(MANAGER_APPLICATION_ID, 0, userId);
        UserInfo userInfo = UserManagerApis.getUserInfo(userId);
        boolean isWorkProfileUser = BuildUtils.atLeast30() ?
                (userInfo != null && "android.os.usertype.profile.MANAGED".equals(userInfo.userType)) :
                (userInfo != null && (userInfo.flags & UserInfo.FLAG_MANAGED_PROFILE) != 0);
        if (pi == null && !isWorkProfileUser) {
            LOGGER.w("Manager package info not found for user %d via reflection, proceeding with start activity anyway", userId);
        }

        int uiUserId = ManagerUserResolver.managerUiUserId(userId, isWorkProfileUser, getProfileGroupIdNoThrow(userInfo),
                isWorkProfileUser ? isSystemUserFullNoThrow() : null, parentId -> {
                    try {
                        return Android17Compat.getPackageInfoOrThrow(MANAGER_APPLICATION_ID, 0, parentId) != null;
                    } catch (Throwable tr) {
                        LOGGER.w(tr, "getPackageInfo");
                        return null;
                    }
                });
        if (uiUserId == ManagerUserResolver.USER_NULL) {
            LOGGER.w("No parent user hosts the manager for profile %d, denying permission request", userId);
            clientRecord.dispatchRequestPermissionResult(requestCode, false, 0);
            return;
        }
        Bundle request = new Bundle();
        request.putInt("uid", callingUid);
        request.putInt("pid", callingPid);
        request.putInt("requestCode", requestCode);
        request.putString("packageName", clientRecord.packageName);
        ApplicationInfo clientInfo = Android17Compat.getApplicationInfo(clientRecord.packageName, 0, userId);
        if (clientInfo != null && clientInfo.uid == callingUid) {
            request.putParcelable("applicationInfo", clientInfo);
        }
        String token = registerPermissionRequest(uiUserId, request);
        if (token == null) {
            LOGGER.w("Unable to register permission confirmation in user %d", uiUserId);
            clientRecord.dispatchRequestPermissionResult(requestCode, false, 0);
            return;
        }

        Intent intent = new Intent(ServerConstants.REQUEST_PERMISSION_ACTION)
                .setComponent(new ComponentName(MANAGER_APPLICATION_ID, "moe.shizuku.manager.authorization.RequestPermissionActivity"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                .putExtra(ServerConstants.EXTRA_PERMISSION_REQUEST_TOKEN, token);
        ActivityManagerApis.startActivityNoThrow(intent, null, uiUserId);
    }

    private String registerPermissionRequest(int userId, Bundle request) {
        String authority = MANAGER_APPLICATION_ID + ServerConstants.SHEVERY_PROVIDER_SUFFIX;
        IContentProvider provider = null;
        Binder token = new Binder();
        try {
            provider = ActivityManagerApis.getContentProviderExternal(authority, userId, token, authority);
            if (provider == null) return null;
            Bundle response = IContentProviderUtils.callCompat(provider, null, authority,
                    ServerConstants.METHOD_REGISTER_PERMISSION_REQUEST, null, request);
            return response == null ? null : response.getString(ServerConstants.EXTRA_PERMISSION_REQUEST_TOKEN);
        } catch (Throwable e) {
            LOGGER.w(e, "registerPermissionRequest");
            return null;
        } finally {
            if (provider != null) {
                try {
                    ActivityManagerApis.removeContentProviderExternal(authority, token);
                } catch (Throwable e) {
                    LOGGER.w(e, "remove permission request provider");
                }
            }
        }
    }

    @Override
    public void dispatchPermissionConfirmationResult(int requestUid, int requestPid, int requestCode, Bundle data) throws RemoteException {
        if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
            LOGGER.w("dispatchPermissionConfirmationResult called not from the manager package");
            return;
        }

        if (data == null) {
            return;
        }

        boolean allowed = data.getBoolean(REQUEST_PERMISSION_REPLY_ALLOWED);
        boolean onetime = data.getBoolean(REQUEST_PERMISSION_REPLY_IS_ONETIME);

        LOGGER.i("dispatchPermissionConfirmationResult: uid=%d, pid=%d, requestCode=%d, allowed=%s, onetime=%s",
                requestUid, requestPid, requestCode, Boolean.toString(allowed), Boolean.toString(onetime));

        List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(requestUid);
        List<ClientRecord> records = clientManager.findClients(requestUid);
        records.removeIf(record -> !packages.contains(record.packageName) || !record.client.asBinder().pingBinder());
        if (requestPid > 0 && records.stream().noneMatch(record -> record.pid == requestPid)) {
            LOGGER.w("Ignoring permission confirmation for a client that is no longer attached");
            return;
        }

        int capabilities = 0;
        if (allowed) {
            ConfigPackageEntry entry = configManager.find(requestUid);
            capabilities = entry != null ? entry.getCapabilities() : SheveryApiConstants.DEFAULT_CAPABILITIES;
            if (capabilities == 0) {
                capabilities = SheveryApiConstants.DEFAULT_CAPABILITIES;
            }
        }

        if (records.isEmpty()) {
            LOGGER.w("dispatchPermissionConfirmationResult: no client for uid %d was found", requestUid);
        } else {
            for (ClientRecord record : records) {
                record.allowed = allowed;
                record.capabilities = capabilities;
                record.dispatchRequestPermissionResult(record.pid == requestPid ? requestCode : -1, allowed, capabilities);
            }
        }

        if (!onetime) {
            configManager.update(requestUid, packages, ConfigManager.MASK_PERMISSION, allowed ? ConfigManager.FLAG_ALLOWED : ConfigManager.FLAG_DENIED);
        }

        if (!onetime) {
            int userId = UserHandleCompat.getUserId(requestUid);
            BinderSender.invalidateUid(requestUid);

            for (String packageName : packages) {
                PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
                if (pi == null) continue;
                String targetPermission = ServerConstants.resolveClientPermission(pi.requestedPermissions);
                if (targetPermission == null) {
                    continue;
                }

                if (ServerConstants.LEGACY_SHIZUKU_PERMISSION.equals(targetPermission) && !isShizukuStubActive(userId)) {
                    continue;
                }

                if (allowed) {
                    Android17Compat.grantRuntimePermission(packageName, targetPermission, userId);
                } else {
                    Android17Compat.revokeRuntimePermission(packageName, targetPermission, userId);
                }
            }
        }
    }

    private int getFlagsForUidInternal(int uid, int mask, boolean allowRuntimePermission) {
        ShizukuConfig.PackageEntry entry = (ShizukuConfig.PackageEntry) configManager.find(uid);
        if (entry != null) {
            return entry.flags & mask;
        }

        if (allowRuntimePermission && (mask & ConfigManager.MASK_PERMISSION) != 0) {
            int userId = UserHandleCompat.getUserId(uid);
            for (String packageName : PackageManagerApis.getPackagesForUidNoThrow(uid)) {
                PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
                if (pi == null) continue;
                String targetPermission = ServerConstants.resolveClientPermission(pi.requestedPermissions);
                if (targetPermission == null) {
                    continue;
                }

                try {
                    if (Android17Compat.checkPermission(targetPermission, packageName, userId) == PackageManager.PERMISSION_GRANTED) {
                        return ConfigManager.FLAG_ALLOWED;
                    }
                } catch (Throwable e) {
                    LOGGER.w("getFlagsForUid");
                }
            }
        }
        return 0;
    }

    @Override
    public int getFlagsForUid(int uid, int mask) {
        if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
            LOGGER.w("updateFlagsForUid is allowed to be called only from the manager");
            return 0;
        }
        return getFlagsForUidInternal(uid, mask, true);
    }

    @Override
    public void updateFlagsForUid(int uid, int mask, int value) throws RemoteException {
        if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
            LOGGER.w("updateFlagsForUid is allowed to be called only from the manager");
            return;
        }

        int userId = UserHandleCompat.getUserId(uid);

        if ((mask & ConfigManager.MASK_PERMISSION) != 0) {
            boolean allowed = (value & ConfigManager.FLAG_ALLOWED) != 0;

            ConfigPackageEntry entry = configManager.find(uid);
            int grantedCapabilities = entry != null ? entry.getCapabilities() : SheveryApiConstants.DEFAULT_CAPABILITIES;
            if (grantedCapabilities == 0) {
                grantedCapabilities = SheveryApiConstants.DEFAULT_CAPABILITIES;
            }

            List<ClientRecord> records = clientManager.findClients(uid);
            for (ClientRecord record : records) {
                if (allowed) {
                    record.allowed = true;
                    record.capabilities = grantedCapabilities;
                    record.dispatchRequestPermissionResult(-1, true, grantedCapabilities);
                } else {
                    record.allowed = false;
                    record.capabilities = 0;
                    record.dispatchRequestPermissionResult(-1, false, 0);
                    ActivityManagerApis.forceStopPackageNoThrow(record.packageName, UserHandleCompat.getUserId(record.uid));
                    onPermissionRevoked(record.packageName);
                }
            }

            BinderSender.invalidateUid(uid);
            for (String packageName : PackageManagerApis.getPackagesForUidNoThrow(uid)) {
                PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
                if (pi == null) continue;
                String targetPermission = ServerConstants.resolveClientPermission(pi.requestedPermissions);
                if (targetPermission == null) {
                    continue;
                }

                if (ServerConstants.LEGACY_SHIZUKU_PERMISSION.equals(targetPermission) && !isShizukuStubActive(userId)) {
                    continue;
                }

                if (allowed) {
                    Android17Compat.grantRuntimePermission(packageName, targetPermission, userId);
                } else {
                    Android17Compat.revokeRuntimePermission(packageName, targetPermission, userId);
                }
            }
        }

        configManager.update(uid, PackageManagerApis.getPackagesForUidNoThrow(uid), mask, value);
    }

    private void onPermissionRevoked(String packageName) {
        getUserServiceManager().removeUserServicesForPackage(packageName);
    }

    private ParcelableListSlice<PackageInfo> getApplications(int userId) {
        List<PackageInfo> list = new ArrayList<>();
        List<Integer> users = new ArrayList<>();
        if (userId == -1) {
            users.addAll(getUserIdsNoThrow());
        } else {
            users.add(userId);
        }

        for (int user : users) {
            boolean stubActive = isShizukuStubActive(user);
            for (PackageInfo pi : InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_META_DATA | PackageManager.GET_PERMISSIONS, user)) {
                if (Objects.equals(MANAGER_APPLICATION_ID, pi.packageName)) continue;
                if (Objects.equals(ServerConstants.SHIZUKU_STUB_APPLICATION_ID, pi.packageName)) continue;
                if (Objects.equals("com.rosan.dhizuku", pi.packageName)) continue;
                if (pi.applicationInfo == null) continue;

                int uid = pi.applicationInfo.uid;
                int flags = 0;
                ShizukuConfig.PackageEntry entry = configManager.find(uid);
                if (entry != null) {
                    if (entry.packages != null && !entry.packages.isEmpty() && !entry.packages.contains(pi.packageName))
                        continue;
                    flags = entry.flags & ConfigManager.MASK_PERMISSION;
                }

                boolean isSheveryClient = ServerConstants.hasSheveryPermission(pi.requestedPermissions)
                        || (pi.applicationInfo.metaData != null && pi.applicationInfo.metaData.getBoolean(ServerConstants.META_DATA_SHEVERY_CLIENT, false));
                boolean isLegacyClient = ServerConstants.hasLegacyShizukuPermission(pi.requestedPermissions)
                        || (pi.applicationInfo.metaData != null && pi.applicationInfo.metaData.getBoolean(ServerConstants.META_DATA_SHIZUKU_CLIENT, false));

                if (flags != 0 || isSheveryClient || isLegacyClient) {
                    list.add(pi);
                }
            }
        }
        return new ParcelableListSlice<>(list);
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == ServerConstants.BINDER_TRANSACTION_getApplications) {
            if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId
                    && checkCallingPermission() != PackageManager.PERMISSION_GRANTED) {
                reply.writeException(new SecurityException("Permission denied"));
                return true;
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR);
            int userId = data.readInt();
            ParcelableListSlice<PackageInfo> result = getApplications(userId);
            reply.writeNoException();
            result.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            return true;
        } else if (code == ServerConstants.BINDER_TRANSACTION_setErrorProtectEnabled) {
            if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
                reply.writeException(new SecurityException("Permission denied"));
                return true;
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR);
            boolean enabled = data.readInt() != 0;
            LOGGER.i("setErrorProtectEnabled: %s", Boolean.toString(enabled));
            configManager.setErrorProtectEnabled(enabled);
            applyErrorProtectState(enabled);
            reply.writeNoException();
            return true;
        } else if (code == ServerConstants.BINDER_TRANSACTION_getErrorProtectEnabled) {
            if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
                reply.writeException(new SecurityException("Permission denied"));
                return true;
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR);
            reply.writeNoException();
            reply.writeInt(configManager.getErrorProtectEnabled() ? 1 : 0);
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    private static boolean isPackageRunning(String packageName, int userId) {
        try {
            int state = ActivityManagerApis.getPackageProcessState(packageName, userId, "shell");
            // In Android/AOSP, process states:
            // 0..19: Active / running / cached process in memory
            // 20+: PROCESS_STATE_NONEXISTENT (does not exist)
            // < 0: PROCESS_STATE_UNKNOWN
            return state >= 0 && state < 20;
        } catch (Throwable tr) {
            return false;
        }
    }

    void sendBinderToClient() {
        for (int userId : getUserIdsNoThrow()) {
            sendBinderToClient(this, userId);
        }
    }

    private static void sendBinderToClient(Binder binder, int userId) {
        try {
            for (PackageInfo pi : InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_PERMISSIONS, userId)) {
                if (pi == null || pi.requestedPermissions == null)
                    continue;

                if (Objects.equals(MANAGER_APPLICATION_ID, pi.packageName)
                        || Objects.equals(ServerConstants.SHIZUKU_STUB_APPLICATION_ID, pi.packageName))
                    continue;

                boolean isShevery = ServerConstants.hasSheveryPermission(pi.requestedPermissions);
                boolean isLegacy = ServerConstants.hasLegacyShizukuPermission(pi.requestedPermissions);
                if (!isShevery && !isLegacy) {
                    continue;
                }

                // Strictly avoid waking up inactive or stopped applications on server startup (issue #348).
                // Any application launched by the user later receives the binder on-demand via BinderSender.
                if (!isPackageRunning(pi.packageName, userId)) {
                    continue;
                }

                if (isShevery) {
                    sendBinderToUserAppAsync(binder, pi.packageName, userId, true);
                } else {
                    sendBinderToUserAppAsync(binder, pi.packageName, userId, false);
                }
            }
        } catch (Throwable tr) {
            LOGGER.e("exception when call getInstalledPackages", tr);
        }
    }

    void sendBinderToManager() {
        sendBinderToManager(this);
    }

    private static void sendBinderToManager(Binder binder) {
        for (int userId : getUserIdsNoThrow()) {
            sendBinderToManager(binder, userId);
        }
    }

    static void sendBinderToManager(Binder binder, int userId) {
        // Only the resolved manager user skips the probe (user 0 lacks the manager in HSUM).
        if (userId != managerUserId) {
            try {
                if (Android17Compat.getApplicationInfoOrThrow(MANAGER_APPLICATION_ID, 0, userId) == null) {
                    LOGGER.d("Manager app not installed in user %d, skipping binder dispatch", userId);
                    return;
                }
            } catch (Exception e) {
                LOGGER.w(e, "Manager package lookup unavailable for user %d; attempting dispatch", userId);
            }
        }
        sendBinderToUserApp(binder, MANAGER_APPLICATION_ID, userId, true, true);
    }

    @Deprecated
    static void sendBinderToManger(Binder binder, int userId) {
        sendBinderToManager(binder, userId);
    }

    static void sendBinderToUserAppAsync(Binder binder, String packageName, int userId, boolean preferSheveryProvider) {
        BINDER_DISPATCH_EXECUTOR.execute(() -> sendBinderToUserApp(binder, packageName, userId, true, preferSheveryProvider));
    }

    static void sendBinderToUserApp(Binder binder, String packageName, int userId) {
        sendBinderToUserApp(binder, packageName, userId, true, true);
    }

    static void sendBinderToUserApp(Binder binder, String packageName, int userId, boolean retry) {
        sendBinderToUserApp(binder, packageName, userId, retry, true);
    }

    private static final long[] FAST_PROVIDER_RETRY_BACKOFF_MS = {50L, 150L, 400L};

    static void sendBinderToUserApp(Binder binder, String packageName, int userId, boolean retry, boolean preferSheveryProvider) {
        if (!Objects.equals(MANAGER_APPLICATION_ID, packageName)) {
            try {
                DeviceIdleControllerApis.addPowerSaveTempWhitelistApp(packageName, 30 * 1000, userId,
                        316, "shell");
            } catch (Throwable tr) {
                LOGGER.w(tr, "Failed to add %d:%s to power save temp whitelist", userId, packageName);
            }
        }

        String primarySuffix = preferSheveryProvider
                ? ServerConstants.SHEVERY_PROVIDER_SUFFIX
                : ServerConstants.SHIZUKU_PROVIDER_SUFFIX;
        String fallbackSuffix = preferSheveryProvider
                ? ServerConstants.SHIZUKU_PROVIDER_SUFFIX
                : ServerConstants.SHEVERY_PROVIDER_SUFFIX;

        if (trySendBinderViaAuthority(binder, packageName, packageName + primarySuffix, userId, retry, false)) {
            return;
        }
        trySendBinderViaAuthority(binder, packageName, packageName + fallbackSuffix, userId, retry, true);
    }

    private static boolean trySendBinderViaAuthority(
            Binder binder,
            String packageName,
            String authority,
            int userId,
            boolean retry,
            boolean isFallback
    ) {
        IContentProvider provider = null;
        IBinder token = null;

        try {
            int maxAttempts = isFallback ? FAST_PROVIDER_RETRY_BACKOFF_MS.length : 1;
            for (int attempt = 0; ; attempt++) {
                provider = ActivityManagerApis.getContentProviderExternal(authority, userId, token, authority);
                if (provider != null) {
                    break;
                }
                if (attempt >= maxAttempts) {
                    if (isFallback) {
                        LOGGER.w("provider is null %s %d", authority, userId);
                    }
                    return false;
                }
                Thread.sleep(FAST_PROVIDER_RETRY_BACKOFF_MS[attempt]);
            }

            boolean isAlive = provider.asBinder().pingBinder();
            if (!isAlive) {
                LOGGER.e("provider is dead %s %d", authority, userId);
                return false;
            }

            BinderContainer container = new BinderContainer(binder);
            Bundle extra = new Bundle();
            extra.putParcelable(ServerConstants.EXTRA_BINDER_SHEVERY, container);
            extra.putParcelable(ServerConstants.EXTRA_BINDER_SHIZUKU, container);

            Bundle reply = IContentProviderUtils.callCompat(provider, null, authority, "sendBinder", null, extra);
            if (reply != null) {
                if (Objects.equals(MANAGER_APPLICATION_ID, packageName)) {
                    Log.i(TAG, "Dispatched server binder to manager (" + authority + ")");
                }
                LOGGER.i("send binder to %s via %s in user %d", packageName, authority, userId);
                return true;
            }
            return false;
        } catch (Throwable tr) {
            LOGGER.w(tr, "failed send binder to %s via %s in user %d", packageName, authority, userId);
            return false;
        } finally {
            if (provider != null) {
                try {
                    ActivityManagerApis.removeContentProviderExternal(authority, token);
                } catch (Throwable tr) {
                    LOGGER.w(tr, "removeContentProviderExternal");
                }
            }
        }
    }

    @Override
    public void dispatchPackageChanged(Intent intent) throws RemoteException {
    }

    @Override
    public boolean isHidden(int uid) throws RemoteException {
        return false;
    }
}

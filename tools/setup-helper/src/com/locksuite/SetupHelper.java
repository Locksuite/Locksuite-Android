package com.locksuite;

import android.os.IBinder;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Minimal ADB-invoked helper (~2-4 KB DEX) that refreshes DPMS's cached
 * mUserSetupComplete flag for the given user via the hidden
 * IDevicePolicyManager.forceUpdateUserSetupComplete(int) Binder call.
 *
 * Works from SHELL_UID (UID 2000) on Android 12+ (API 31+) where
 * Shell holds MANAGE_PROFILE_AND_DEVICE_OWNERS and the method no longer
 * requires ro.debuggable=1.
 *
 * Exit codes:
 *   0 = success (prints LOCKSUITE_SETUP_OK:<userId>)
 *   1 = reflection / Binder / security failure
 *   2 = invalid userId argument
 *   3 = device_policy service or stub unavailable
 */
public final class SetupHelper {
    private SetupHelper() {}

    public static void main(String[] args) {
        int userId = 0;
        if (args != null && args.length > 0 && args[0] != null && !args[0].trim().isEmpty()) {
            try {
                userId = Integer.parseInt(args[0].trim());
            } catch (NumberFormatException e) {
                System.err.println("LOCKSUITE_SETUP_ERR:NumberFormatException:invalid userId=" + args[0]);
                System.exit(2);
                return;
            }
            if (userId < 0) {
                System.err.println("LOCKSUITE_SETUP_ERR:IllegalArgumentException:negative userId=" + userId);
                System.exit(2);
                return;
            }
        }

        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, "device_policy");
            if (binder == null) {
                System.err.println("LOCKSUITE_SETUP_ERR:NullService:device_policy binder is null");
                System.exit(3);
                return;
            }

            Class<?> stubClass = Class.forName("android.app.admin.IDevicePolicyManager$Stub");
            Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
            Object dpm = asInterface.invoke(null, binder);
            if (dpm == null) {
                System.err.println("LOCKSUITE_SETUP_ERR:NullStub:IDevicePolicyManager proxy is null");
                System.exit(3);
                return;
            }

            Method forceUpdate = dpm.getClass().getMethod("forceUpdateUserSetupComplete", int.class);
            forceUpdate.invoke(dpm, userId);

            System.out.println("LOCKSUITE_SETUP_OK:" + userId);
        } catch (Throwable t) {
            Throwable root = t;
            if (t instanceof InvocationTargetException && t.getCause() != null) {
                root = t.getCause();
            }
            String msg = root.getMessage();
            System.err.println(
                "LOCKSUITE_SETUP_ERR:" + root.getClass().getName() + ":" + (msg == null ? "" : msg)
            );
            System.exit(1);
        }
    }
}

package com.xuyuan.lanmirror;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.provider.Settings;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Small helpers around system Settings screens used by the one-tap pairing flow.
 */
final class SettingsHelper {
    private SettingsHelper() {
    }

    static void openAppNotificationSettings(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } catch (Throwable ignored) {
            }
        }
    }

    static boolean openDeveloperOptions(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            return openFallbackSettings(ctx);
        }
    }

    private static boolean openFallbackSettings(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Best-effort direct jump to the OEM's wireless debugging screen. If the ROM
     * does not expose one, falls back to Developer options.
     *
     * @return true when a wireless-debugging specific activity was launched.
     */
    static boolean openWirelessDebugging(Context ctx) {
        Intent direct = findWirelessDebuggingIntent(ctx);
        if (direct != null) {
            try {
                direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(direct);
                return true;
            } catch (Throwable ignored) {
            }
        }
        openDeveloperOptions(ctx);
        return false;
    }

    /**
     * Intent used as a notification action target: wireless debugging screen if
     * available, otherwise Developer options.
     */
    static Intent wirelessDebuggingSettingsIntent(Context ctx) {
        Intent direct = findWirelessDebuggingIntent(ctx);
        if (direct == null) {
            try {
                direct = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            } catch (Throwable t) {
                direct = new Intent(Settings.ACTION_SETTINGS);
            }
        }
        direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return direct;
    }

    private static Intent findWirelessDebuggingIntent(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            List<String> packages = new ArrayList<>();
            try {
                Intent dev = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                ResolveInfo ri = pm.resolveActivity(dev, PackageManager.MATCH_DEFAULT_ONLY);
                if (ri != null && ri.activityInfo != null
                        && !TextUtils.isEmpty(ri.activityInfo.packageName)) {
                    packages.add(ri.activityInfo.packageName);
                }
            } catch (Throwable ignored) {
            }
            if (!packages.contains("com.android.settings")) packages.add("com.android.settings");

            for (String pkg : packages) {
                PackageInfo pi;
                try {
                    pi = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES);
                } catch (Throwable t) {
                    continue;
                }
                ActivityInfo[] activities = pi.activities;
                if (activities == null) continue;
                for (ActivityInfo ai : activities) {
                    if (ai == null || TextUtils.isEmpty(ai.name)) continue;
                    String simple = ai.name.toLowerCase(Locale.ROOT);
                    if (ai.exported && (simple.contains("wirelessdebug") || simple.contains("wireless_debug")
                            || simple.contains("wirelessdebugging"))) {
                        Intent i = new Intent().setClassName(pkg, ai.name);
                        if (pm.resolveActivity(i, 0) != null) return i;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}

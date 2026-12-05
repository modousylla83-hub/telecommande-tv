package com.chifahi.boxhelper;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Lancé sur la box par app_process (depuis la télécommande).
 * Écrit pour chaque appli : nom, icône et bannière d'origine.
 * Arguments : paquet/activité ...
 */
public class Main {

    public static void main(String[] args) {
        try { Looper.prepareMainLooper(); } catch (Throwable ignored) {}
        PackageManager pm;
        try {
            pm = systemContext().getPackageManager();
        } catch (Throwable t) {
            System.out.println("ERR\t" + t);
            return;
        }
        for (String arg : args) {
            String pkg = arg.contains("/") ? arg.substring(0, arg.indexOf('/')) : arg;
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                String label = String.valueOf(pm.getApplicationLabel(ai)).replace('\t', ' ').replace('\n', ' ').trim();
                Drawable icon = null, banner = null;
                if (arg.contains("/")) {
                    ComponentName cn = ComponentName.unflattenFromString(arg);
                    try { banner = pm.getActivityBanner(cn); } catch (Throwable ignored) {}
                    try { icon = pm.getActivityIcon(cn); } catch (Throwable ignored) {}
                }
                if (banner == null) try { banner = pm.getApplicationBanner(ai); } catch (Throwable ignored) {}
                if (icon == null) try { icon = pm.getApplicationIcon(ai); } catch (Throwable ignored) {}
                System.out.println("APP\t" + arg + "\t" + label + "\t" + img(icon, 144, 144) + "\t" + img(banner, 320, 180));
            } catch (Throwable t) {
                System.out.println("APP\t" + arg + "\t\t\t");
            }
            System.out.flush();
        }
    }

    private static String img(Drawable d, int w, int h) {
        if (d == null) return "";
        try {
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            d.setBounds(0, 0, w, h);
            d.draw(c);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, o);
            return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Même méthode que scrcpy : un faux ActivityThread pour obtenir le contexte système. */
    private static Context systemContext() throws Exception {
        Class<?> atc = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = atc.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object at = ctor.newInstance();
        Field cur = atc.getDeclaredField("sCurrentActivityThread");
        cur.setAccessible(true);
        cur.set(null, at);
        Field sys = atc.getDeclaredField("mSystemThread");
        sys.setAccessible(true);
        sys.setBoolean(at, true);
        try { // Android 12 et plus
            Class<?> cc = Class.forName("android.app.ConfigurationController");
            Class<?> ati = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> c2 = cc.getDeclaredConstructor(ati);
            c2.setAccessible(true);
            Field f = atc.getDeclaredField("mConfigurationController");
            f.setAccessible(true);
            f.set(at, c2.newInstance(at));
        } catch (Throwable ignored) {}
        Method m = atc.getDeclaredMethod("getSystemContext");
        m.setAccessible(true);
        return (Context) m.invoke(at);
    }
}

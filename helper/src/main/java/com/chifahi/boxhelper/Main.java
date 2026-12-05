package com.chifahi.boxhelper;

import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.util.Base64;
import android.util.DisplayMetrics;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Lancé sur la box par app_process (depuis la télécommande).
 * Pour chaque appli : vrai nom, icône et bannière, lus dans son propre fichier.
 * Sortie : APP \t arg \t nom \t icône(base64) \t bannière(base64) \t erreur
 */
public class Main {

    private static final int DPI = 320;

    public static void main(String[] args) {
        Object ipm;
        try {
            ipm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
        } catch (Throwable t) {
            System.out.println("ERR\t" + clean(t));
            return;
        }
        for (String arg : args) {
            String pkg = arg.contains("/") ? arg.substring(0, arg.indexOf('/')) : arg;
            String label = "", icon = "", banner = "", err = "";
            try {
                ApplicationInfo ai = appInfo(ipm, pkg);
                ActivityInfo act = null;
                if (arg.contains("/")) {
                    try { act = activityInfo(ipm, ComponentName.unflattenFromString(arg)); } catch (Throwable ignored) {}
                }
                Resources res = resources(ai);
                label = text(res, act != null ? act.labelRes : 0, act != null ? act.nonLocalizedLabel : null);
                if (label.isEmpty()) label = text(res, ai.labelRes, ai.nonLocalizedLabel);
                int b = act != null && act.banner != 0 ? act.banner : ai.banner;
                int i = act != null && act.icon != 0 ? act.icon : ai.icon;
                banner = img(res, b, 320, 180);
                icon = img(res, i, 144, 144);
            } catch (Throwable t) {
                err = clean(t);
            }
            System.out.println("APP\t" + arg + "\t" + label + "\t" + icon + "\t" + banner + "\t" + err);
            System.out.flush();
        }
    }

    private static String clean(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null) c = c.getCause();
        return (c.getClass().getSimpleName() + ": " + c.getMessage()).replace('\t', ' ').replace('\n', ' ');
    }

    /** Appelle la bonne version de getApplicationInfo selon Android. */
    private static ApplicationInfo appInfo(Object ipm, String pkg) throws Exception {
        for (Method m : ipm.getClass().getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("getApplicationInfo") && p.length == 3 && p[0] == String.class) {
                Object flags = p[1] == long.class ? (Object) 0L : (Object) 0;
                ApplicationInfo ai = (ApplicationInfo) m.invoke(ipm, pkg, flags, 0);
                if (ai != null) return ai;
            }
        }
        throw new IllegalStateException("appli introuvable");
    }

    private static ActivityInfo activityInfo(Object ipm, ComponentName cn) throws Exception {
        for (Method m : ipm.getClass().getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("getActivityInfo") && p.length == 3 && p[0] == ComponentName.class) {
                Object flags = p[1] == long.class ? (Object) 0L : (Object) 0;
                return (ActivityInfo) m.invoke(ipm, cn, flags, 0);
            }
        }
        return null;
    }

    /** Ouvre les ressources (textes, images) directement depuis le fichier de l'appli. */
    @SuppressWarnings("deprecation")
    private static Resources resources(ApplicationInfo ai) throws Exception {
        AssetManager am = AssetManager.class.getDeclaredConstructor().newInstance();
        Method add = AssetManager.class.getMethod("addAssetPath", String.class);
        add.invoke(am, ai.sourceDir);
        if (ai.splitSourceDirs != null) for (String s : ai.splitSourceDirs) add.invoke(am, s);
        DisplayMetrics dm = new DisplayMetrics();
        dm.setToDefaults();
        dm.densityDpi = DPI;
        dm.density = DPI / 160f;
        dm.scaledDensity = dm.density;
        Configuration cf = new Configuration();
        cf.setToDefaults();
        cf.densityDpi = DPI;
        cf.setLocale(Locale.FRANCE);
        cf.uiMode = Configuration.UI_MODE_TYPE_TELEVISION | Configuration.UI_MODE_NIGHT_YES;
        return new Resources(am, dm, cf);
    }

    private static String text(Resources res, int id, CharSequence fixed) {
        try {
            if (id != 0) return String.valueOf(res.getText(id)).replace('\t', ' ').replace('\n', ' ').trim();
        } catch (Throwable ignored) {}
        return fixed != null ? fixed.toString().trim() : "";
    }

    private static String img(Resources res, int id, int w, int h) {
        if (id == 0) return "";
        try {
            Drawable d = res.getDrawableForDensity(id, DPI, null);
            if (d == null) return "";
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
}

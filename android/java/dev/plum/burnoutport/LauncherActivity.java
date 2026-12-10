package dev.plum.burnoutport;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Bilingual (EN/DE) Launcher & importer for Burnout Paradise: The Ultimate Box (Clean-Room Lazy JIT).
 * Auto-extracts bundled LGPL Wine NLS tables, imports PC game data via SAF or ZIP64,
 * manages JIT & shader caches, and launches android.app.NativeActivity (libport_main.so).
 */
public class LauncherActivity extends Activity {
    private static final int PICK_FOLDER = 1, PICK_PACK = 2, PICK_DRIVER = 3, EXPORT_LOG = 4, EXPORT_SAVES = 5, IMPORT_SAVES = 6;

    private TextView status, help;
    private ProgressBar bar;
    private Button playBtn, importBtn, packBtn, clearJitBtn, clearShaderBtn, copyLogBtn, exportLogBtn;
    private Button driverBtn, importDriverBtn, removeDriverBtn, dxvkBtn, storageBtn, exportSavesBtn, importSavesBtn;
    private Button resBtn, gfxBtn, hudBtn;
    private SharedPreferences prefs;
    private VulkanDriverManager driverManager;
    private GameImporter importer;
    private ParcelFileDescriptor packFd;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private File[] externalDirs() {
        File[] dirs = getExternalFilesDirs(null);
        if (dirs == null || dirs.length == 0) {
            File f = getExternalFilesDir(null);
            return new File[] { f != null ? f : getFilesDir() };
        }
        return dirs;
    }

    private File sdCardFilesDir() {
        File[] dirs = externalDirs();
        for (int i = 1; i < dirs.length; i++) {
            File d = dirs[i];
            if (d != null && (d.isDirectory() || d.mkdirs()) && d.canWrite()) return d;
        }
        return null;
    }

    private boolean useSdStorage() {
        return "sd".equals(prefs.getString("storage", "internal")) && sdCardFilesDir() != null;
    }

    private File filesDir() {
        if (prefs != null && useSdStorage()) {
            File sd = sdCardFilesDir();
            if (sd != null) return sd;
        }
        File f = getExternalFilesDir(null);
        return f != null ? f : getFilesDir();
    }

    private File gameDir() { return new File(filesDir(), "BurnoutPR"); }
    private File nlsDir() { return new File(filesDir(), "nls"); }
    private File userDir() { return new File(getFilesDir(), "user"); }
    private File launcherLogFile() { return new File(getFilesDir(), "launcher.log"); }
    private File jitCacheDir() { return new File(userDir(), "jit_cache"); }
    private File shaderCacheDir() { return new File(userDir(), "port-shader-cache"); }
    private File gameShaderCacheDir() { return new File(userDir(), "AppData/Local/Criterion Games/Burnout Paradise/ShaderCache"); }
    private File gameConfigIniFile() { return new File(userDir(), "AppData/Local/Criterion Games/Burnout Paradise/config.ini"); }
    private File dxvkCacheDir() { return new File(userDir(), "dxvk_cache"); }
    private long totalShaderCacheSize() {
        return dirSize(shaderCacheDir()) + dirSize(gameShaderCacheDir()) + dirSize(dxvkCacheDir());
    }

    private void appendLauncherLog(String msg) {
        try {
            File f = launcherLogFile();
            if (f.isFile() && f.length() > 256 * 1024) f.delete();
            String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new java.util.Date());
            try (FileOutputStream fos = new FileOutputStream(f, true)) {
                fos.write((ts + " " + msg + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private String dxvkMode() {
        String m = prefs.getString("dxvk", "auto");
        if (!"v3".equals(m) && !"v1".equals(m)) return "auto";
        return m;
    }

    private String dxvkLibForConfig() {
        String m = dxvkMode();
        if ("v3".equals(m)) return "libdxvk_d3d9.so";
        if ("v1".equals(m)) return "libdxvk_d3d9_vk11.so";
        return null;
    }

    private String resMode() {
        String m = prefs.getString("res", "native");
        if ("540".equals(m)) return "600";
        if (!"900".equals(m) && !"720".equals(m) && !"600".equals(m)) return "native";
        return m;
    }

    private int resHeightForConfig() {
        String m = resMode();
        if ("900".equals(m)) return 900;
        if ("720".equals(m)) return 720;
        if ("600".equals(m)) return 600;
        return 0;
    }

    private String gfxMode() {
        String m = prefs.getString("gfx", "ingame");
        if (!"low".equals(m) && !"medium".equals(m) && !"high".equals(m)) return "ingame";
        return m;
    }

    private String hudMode() {
        String m = prefs.getString("hud", "off");
        if (!"fps".equals(m) && !"full".equals(m)) return "off";
        return m;
    }

    private String hudValueForConfig() {
        String m = hudMode();
        if ("fps".equals(m)) return "fps";
        if ("full".equals(m)) return "fps,frametimes,gpuload";
        return null;
    }

    private void writeRuntimeConfig() {
        driverManager.writeDriverConfig(driverMode(), dxvkLibForConfig(), filesDir().getAbsolutePath(),
                resHeightForConfig(), hudValueForConfig());
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private String versionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.2.0";
        } catch (Exception e) {
            return "0.2.0";
        }
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        File[] list = f.listFiles();
        if (list == null) return 0L;
        long s = 0L;
        for (File c : list) s += dirSize(c);
        return s;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteRecursive(c);
        f.delete();
    }

    private void extractBundledNls() {
        File dir = nlsDir();
        dir.mkdirs();
        String[] names = { "c_1252.nls", "sortdefault.nls" };
        byte[] buf = new byte[65536];
        for (String name : names) {
            File out = new File(dir, name);
            if (out.isFile() && out.length() > 0) continue;
            try (InputStream in = getAssets().open("nls/" + name);
                 OutputStream os = new FileOutputStream(out)) {
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            } catch (Exception ignored) {
            }
        }
    }

    private void updateCacheButtons() {
        long jBytes = dirSize(jitCacheDir());
        String jSz = jBytes <= 0L ? getString(R.string.status_cache_empty)
                : String.format(Locale.ROOT, "%.1f MB", jBytes / (1024.0 * 1024.0));
        clearJitBtn.setText(getString(R.string.btn_clear_jit_cache, jSz));
        clearJitBtn.setEnabled(jBytes > 0L);

        long sBytes = totalShaderCacheSize();
        String sSz = sBytes <= 0L ? getString(R.string.status_cache_empty)
                : String.format(Locale.ROOT, "%.1f MB", sBytes / (1024.0 * 1024.0));
        clearShaderBtn.setText(getString(R.string.btn_clear_shader_cache, sSz));
        clearShaderBtn.setEnabled(sBytes > 0L);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        driverManager = new VulkanDriverManager(this);
        final Thread.UncaughtExceptionHandler prevHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            appendLauncherLog("UNCAUGHT_EXCEPTION thread=" + t.getName() + " err=" + android.util.Log.getStackTraceString(e));
            if (prevHandler != null) prevHandler.uncaughtException(t, e);
        });
        // Auto-detect existing game install on SD card if internal has no data yet.
        if (!GameImporter.installed(gameDir())) {
            File sd = sdCardFilesDir();
            if (sd != null && GameImporter.installed(new File(sd, "BurnoutPR"))) {
                prefs.edit().putString("storage", "sd").apply();
            }
        }
        gameDir().mkdirs();
        userDir().mkdirs();
        extractBundledNls();
        writeRuntimeConfig();
        appendLauncherLog("onCreate v=" + versionName()
                + " device=" + Build.MANUFACTURER + " " + Build.MODEL
                + " android=" + Build.VERSION.RELEASE + "/api" + Build.VERSION.SDK_INT
                + " abis=" + java.util.Arrays.toString(Build.SUPPORTED_ABIS)
                + " storage=" + (useSdStorage() ? "sd" : "internal")
                + " filesDir=" + filesDir().getAbsolutePath()
                + " driver=" + driverMode()
                + " dxvk=" + dxvkMode()
                + " gameInstalled=" + GameImporter.installed(gameDir()));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(32), dp(28), dp(32), dp(28));
        col.setBackgroundColor(Color.rgb(18, 22, 30));

        TextView title = new TextView(this);
        title.setText("BURNOUT PARADISE");
        title.setTextColor(Color.rgb(255, 136, 34));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView sub = new TextView(this);
        sub.setText(getString(R.string.subtitle_lazy, versionName()));
        sub.setTextColor(Color.rgb(176, 188, 208));
        sub.setPadding(0, 0, 0, dp(18));
        col.addView(sub);

        status = new TextView(this);
        status.setTextColor(Color.rgb(235, 240, 248));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        status.setPadding(0, 0, 0, dp(12));
        col.addView(status);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setVisibility(View.GONE);
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, 0);

        playBtn = new Button(this);
        playBtn.setText(R.string.btn_play);
        playBtn.setOnClickListener(v -> startGame());

        importBtn = new Button(this);
        importBtn.setText(R.string.btn_import_folder);
        importBtn.setOnClickListener(v -> pickFolder());

        packBtn = new Button(this);
        packBtn.setText(R.string.btn_import_pack);
        packBtn.setOnClickListener(v -> pickPack());

        row.addView(playBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
        row.addView(importBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        row.addView(packBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        col.addView(row);

        LinearLayout cacheRow = new LinearLayout(this);
        cacheRow.setOrientation(LinearLayout.HORIZONTAL);
        cacheRow.setPadding(0, dp(10), 0, 0);

        clearJitBtn = new Button(this);
        clearJitBtn.setOnClickListener(v -> {
            deleteRecursive(jitCacheDir());
            updateCacheButtons();
            status.setText(R.string.status_jit_cache_cleared);
        });
        clearShaderBtn = new Button(this);
        clearShaderBtn.setOnClickListener(v -> {
            deleteRecursive(shaderCacheDir());
            deleteRecursive(gameShaderCacheDir());
            deleteRecursive(dxvkCacheDir());
            updateCacheButtons();
            status.setText(R.string.status_shader_cache_cleared);
        });
        cacheRow.addView(clearJitBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.leftMargin = dp(10);
        cacheRow.addView(clearShaderBtn, sp);
        copyLogBtn = new Button(this);
        copyLogBtn.setText(R.string.btn_copy_log);
        copyLogBtn.setOnClickListener(v -> copyLog());
        LinearLayout.LayoutParams sp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp2.leftMargin = dp(10);
        cacheRow.addView(copyLogBtn, sp2);
        exportLogBtn = new Button(this);
        exportLogBtn.setText(R.string.btn_export_log);
        exportLogBtn.setOnClickListener(v -> createExportLogDocument());
        LinearLayout.LayoutParams sp3 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp3.leftMargin = dp(10);
        cacheRow.addView(exportLogBtn, sp3);
        col.addView(cacheRow);

        LinearLayout driverRow = new LinearLayout(this);
        driverRow.setOrientation(LinearLayout.HORIZONTAL);
        driverRow.setPadding(0, dp(10), 0, 0);

        driverBtn = new Button(this);
        driverBtn.setOnClickListener(v -> cycleDriverMode());

        importDriverBtn = new Button(this);
        importDriverBtn.setText(R.string.btn_import_driver);
        importDriverBtn.setOnClickListener(v -> pickDriver());

        removeDriverBtn = new Button(this);
        removeDriverBtn.setOnClickListener(v -> {
            driverManager.remove();
            if ("custom".equals(driverMode())) {
                prefs.edit().putString("driver", "auto").apply();
            }
            writeRuntimeConfig();
            updateDriverButtons();
            status.setText(R.string.driver_removed);
        });

        driverRow.addView(driverBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams dsp1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dsp1.leftMargin = dp(10);
        driverRow.addView(importDriverBtn, dsp1);
        LinearLayout.LayoutParams dsp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dsp2.leftMargin = dp(10);
        driverRow.addView(removeDriverBtn, dsp2);
        col.addView(driverRow);

        LinearLayout gfxRow = new LinearLayout(this);
        gfxRow.setOrientation(LinearLayout.HORIZONTAL);
        gfxRow.setPadding(0, dp(10), 0, 0);

        resBtn = new Button(this);
        resBtn.setOnClickListener(v -> cycleResMode());
        gfxRow.addView(resBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        gfxBtn = new Button(this);
        gfxBtn.setOnClickListener(v -> cycleGfxMode());
        LinearLayout.LayoutParams gsp1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gsp1.leftMargin = dp(10);
        gfxRow.addView(gfxBtn, gsp1);

        hudBtn = new Button(this);
        hudBtn.setOnClickListener(v -> cycleHudMode());
        LinearLayout.LayoutParams gsp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gsp2.leftMargin = dp(10);
        gfxRow.addView(hudBtn, gsp2);
        col.addView(gfxRow);

        LinearLayout extraRow = new LinearLayout(this);
        extraRow.setOrientation(LinearLayout.HORIZONTAL);
        extraRow.setPadding(0, dp(10), 0, 0);

        dxvkBtn = new Button(this);
        dxvkBtn.setOnClickListener(v -> cycleDxvkMode());
        extraRow.addView(dxvkBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        storageBtn = new Button(this);
        storageBtn.setOnClickListener(v -> toggleStorageTarget());
        LinearLayout.LayoutParams esp1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        esp1.leftMargin = dp(10);
        extraRow.addView(storageBtn, esp1);

        exportSavesBtn = new Button(this);
        exportSavesBtn.setText(R.string.btn_export_saves);
        exportSavesBtn.setOnClickListener(v -> createExportSavesDocument());
        LinearLayout.LayoutParams esp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        esp2.leftMargin = dp(10);
        extraRow.addView(exportSavesBtn, esp2);

        importSavesBtn = new Button(this);
        importSavesBtn.setText(R.string.btn_import_saves);
        importSavesBtn.setOnClickListener(v -> pickImportSavesDocument());
        LinearLayout.LayoutParams esp3 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        esp3.leftMargin = dp(10);
        extraRow.addView(importSavesBtn, esp3);
        col.addView(extraRow);

        help = new TextView(this);
        help.setTextColor(Color.rgb(154, 166, 184));
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        help.setPadding(0, dp(20), 0, 0);
        help.setText(getString(R.string.help_text, gameDir().getAbsolutePath(), userDir().getAbsolutePath()));
        col.addView(help);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(Color.rgb(18, 22, 30));
        sv.addView(col);
        setContentView(sv);

        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateCacheButtons();
        if (importer == null) refresh();
    }

    private void refresh() {
        VulkanDriverManager.ImportResult dropRes = driverManager.importFromDropFolder(filesDir());
        if (dropRes != null) {
            if (dropRes.ok) {
                prefs.edit().putString("driver", "custom").apply();
                writeRuntimeConfig();
                appendLauncherLog("auto-imported drop-folder driver: " + (dropRes.info != null ? dropRes.info.name : "custom"));
            } else {
                appendLauncherLog("drop-folder driver import failed: " + dropRes.message);
            }
        }
        boolean ok = GameImporter.installed(gameDir());
        playBtn.setEnabled(ok);
        status.setText(ok ? R.string.status_data_found : R.string.status_no_data);
        updateCacheButtons();
        updateDriverButtons();
        updateExtraButtons();
        if (help != null) {
            help.setText(getString(R.string.help_text, gameDir().getAbsolutePath(), userDir().getAbsolutePath()));
        }
    }

    private void cycleDxvkMode() {
        String cur = dxvkMode();
        String next = "auto".equals(cur) ? "v1" : ("v1".equals(cur) ? "v3" : "auto");
        prefs.edit().putString("dxvk", next).apply();
        writeRuntimeConfig();
        appendLauncherLog("dxvk changed -> " + next);
        updateExtraButtons();
    }

    private void toggleStorageTarget() {
        if (sdCardFilesDir() == null) return;
        String next = useSdStorage() ? "internal" : "sd";
        prefs.edit().putString("storage", next).apply();
        gameDir().mkdirs();
        extractBundledNls();
        writeRuntimeConfig();
        appendLauncherLog("storage changed -> " + next + " (" + filesDir().getAbsolutePath() + ")");
        refresh();
    }

    private void cycleResMode() {
        String cur = resMode();
        String next = "native".equals(cur) ? "900" : ("900".equals(cur) ? "720" : ("720".equals(cur) ? "600" : "native"));
        prefs.edit().putString("res", next).apply();
        writeRuntimeConfig();
        appendLauncherLog("res changed -> " + next);
        updateExtraButtons();
    }

    private void cycleGfxMode() {
        String cur = gfxMode();
        String next = "ingame".equals(cur) ? "low" : ("low".equals(cur) ? "medium" : ("medium".equals(cur) ? "high" : "ingame"));
        prefs.edit().putString("gfx", next).apply();
        appendLauncherLog("gfx changed -> " + next);
        updateExtraButtons();
    }

    private void cycleHudMode() {
        String cur = hudMode();
        String next = "off".equals(cur) ? "fps" : ("fps".equals(cur) ? "full" : "off");
        prefs.edit().putString("hud", next).apply();
        writeRuntimeConfig();
        appendLauncherLog("hud changed -> " + next);
        updateExtraButtons();
    }

    private void updateExtraButtons() {
        String rm = resMode();
        String rLabel = "900".equals(rm) ? getString(R.string.res_opt_900p)
                : ("720".equals(rm) ? getString(R.string.res_opt_720p)
                : ("600".equals(rm) ? getString(R.string.res_opt_600p) : getString(R.string.res_opt_native)));
        resBtn.setText(getString(R.string.btn_resolution, rLabel));

        String gm = gfxMode();
        String gLabel = "low".equals(gm) ? getString(R.string.gfx_opt_low)
                : ("medium".equals(gm) ? getString(R.string.gfx_opt_medium)
                : ("high".equals(gm) ? getString(R.string.gfx_opt_high) : getString(R.string.gfx_opt_ingame)));
        gfxBtn.setText(getString(R.string.btn_graphics_preset, gLabel));

        String hm = hudMode();
        String hLabel = "fps".equals(hm) ? getString(R.string.hud_opt_fps)
                : ("full".equals(hm) ? getString(R.string.hud_opt_full) : getString(R.string.hud_opt_off));
        hudBtn.setText(getString(R.string.btn_hud, hLabel));

        String dm = dxvkMode();
        String dLabel = "v3".equals(dm) ? getString(R.string.dxvk_opt_v3)
                : ("v1".equals(dm) ? getString(R.string.dxvk_opt_v1) : getString(R.string.dxvk_opt_auto));
        dxvkBtn.setText(getString(R.string.btn_dxvk_backend, dLabel));
        if (sdCardFilesDir() != null) {
            storageBtn.setVisibility(View.VISIBLE);
            String sLabel = useSdStorage() ? getString(R.string.storage_opt_sd) : getString(R.string.storage_opt_internal);
            storageBtn.setText(getString(R.string.btn_storage_target, sLabel));
        } else {
            storageBtn.setVisibility(View.GONE);
        }
    }

    private void applyConfigIniSettings() {
        String gm = gfxMode();
        int targetH = resHeightForConfig();
        if ("ingame".equals(gm) && targetH <= 0) return;

        File ini = gameConfigIniFile();
        File parent = ini.getParentFile();
        if (parent != null) parent.mkdirs();

        // Parse existing INI preserving sections & keys
        java.util.LinkedHashMap<String, java.util.LinkedHashMap<String, String>> sections = new java.util.LinkedHashMap<>();
        if (ini.isFile()) {
            String curSec = "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(ini), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith(";") || t.startsWith("#")) continue;
                    if (t.startsWith("[") && t.endsWith("]")) {
                        curSec = t.substring(1, t.length() - 1).trim();
                        sections.computeIfAbsent(curSec, k -> new java.util.LinkedHashMap<>());
                    } else {
                        int eq = t.indexOf('=');
                        if (eq > 0) {
                            String k = t.substring(0, eq).trim();
                            String v = t.substring(eq + 1).trim();
                            sections.computeIfAbsent(curSec, s -> new java.util.LinkedHashMap<>()).put(k, v);
                        }
                    }
                }
            } catch (Exception ignored) { }
        }

        if (targetH > 0) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int rawW = Math.max(dm.widthPixels, dm.heightPixels);
            int rawH = Math.min(dm.widthPixels, dm.heightPixels);
            if (rawW <= 0 || rawH <= 0) { rawW = 1920; rawH = 1080; }
            int sh = Math.max(600, Math.min(rawH, targetH));
            sh = (sh + 1) & ~1;
            int sw = ((int) Math.round((double) rawW * sh / (double) rawH) + 3) & ~3;
            if (sw < 800) sw = 800;
            if (sh < 600) sh = 600;
            java.util.LinkedHashMap<String, String> disp = sections.computeIfAbsent("Display", k -> new java.util.LinkedHashMap<>());
            disp.put("Width", String.valueOf(sw));
            disp.put("Height", String.valueOf(sh));
            disp.putIfAbsent("AdapterIndex", "0");
        }

        if (!"ingame".equals(gm)) {
            java.util.LinkedHashMap<String, String> set = sections.computeIfAbsent("Settings", k -> new java.util.LinkedHashMap<>());
            int q = "low".equals(gm) ? 0 : ("medium".equals(gm) ? 1 : 2);
            set.put("OverallQuality", String.valueOf(q));
            set.put("Textures", String.valueOf(q));
            set.put("Shadows", String.valueOf(q));
            set.put("EnvironmentMap", String.valueOf(q));
            set.put("MotionBlur", "0");
            set.put("SSAO", "0");
            set.put("LOD", String.valueOf(q));
            set.put("AntiAliasing", "0");
            if ("low".equals(gm)) {
                java.util.LinkedHashMap<String, String> disp = sections.computeIfAbsent("Display", k -> new java.util.LinkedHashMap<>());
                disp.put("VSYNC", "0");
            }
        }

        StringBuilder out = new StringBuilder();
        for (java.util.Map.Entry<String, java.util.LinkedHashMap<String, String>> se : sections.entrySet()) {
            if (!se.getKey().isEmpty()) {
                out.append('[').append(se.getKey()).append("]\r\n");
            }
            for (java.util.Map.Entry<String, String> kv : se.getValue().entrySet()) {
                out.append(kv.getKey()).append('=').append(kv.getValue()).append("\r\n");
            }
            out.append("\r\n");
        }
        try (FileOutputStream fos = new FileOutputStream(ini)) {
            fos.write(out.toString().getBytes(StandardCharsets.UTF_8));
            appendLauncherLog("applied config.ini res=" + resMode() + " gfx=" + gm);
        } catch (Exception e) {
            appendLauncherLog("config.ini write failed: " + e.getMessage());
        }
    }

    private void createExportSavesDocument() {
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/zip");
        i.putExtra(Intent.EXTRA_TITLE, "burnout-paradise-saves-" + ts + ".zip");
        startActivityForResult(i, EXPORT_SAVES);
    }

    private void pickImportSavesDocument() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/zip");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(i, IMPORT_SAVES);
    }

    private static boolean isCacheSubdir(String relPath) {
        String low = relPath.toLowerCase(Locale.ROOT);
        return low.equals("jit_cache") || low.startsWith("jit_cache/")
                || low.equals("port-shader-cache") || low.startsWith("port-shader-cache/")
                || low.equals("dxvk_cache") || low.startsWith("dxvk_cache/")
                || low.contains("/shadercache/") || low.endsWith("/shadercache");
    }

    private int zipSavesRecursive(File root, File cur, java.util.zip.ZipOutputStream zos, byte[] buf) throws java.io.IOException {
        File[] list = cur.listFiles();
        if (list == null) return 0;
        int count = 0;
        String base = root.getAbsolutePath();
        for (File f : list) {
            String abs = f.getAbsolutePath();
            String rel = abs.startsWith(base + "/") ? abs.substring(base.length() + 1) : f.getName();
            if (isCacheSubdir(rel)) continue;
            if (f.isDirectory()) {
                count += zipSavesRecursive(root, f, zos, buf);
            } else if (f.isFile()) {
                zos.putNextEntry(new java.util.zip.ZipEntry(rel));
                try (FileInputStream fis = new FileInputStream(f)) {
                    int n;
                    while ((n = fis.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
                count++;
            }
        }
        return count;
    }

    private int exportSavesZip(Uri outUri) throws java.io.IOException {
        File root = userDir();
        if (!root.isDirectory()) return 0;
        byte[] buf = new byte[32768];
        try (OutputStream os = getContentResolver().openOutputStream(outUri, "wt");
             java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(os)) {
            if (os == null) throw new java.io.IOException("cannot open destination");
            return zipSavesRecursive(root, root, zos, buf);
        }
    }

    private int importSavesZip(Uri inUri) throws java.io.IOException {
        File root = userDir();
        root.mkdirs();
        String canonRoot = root.getCanonicalPath() + File.separator;
        int count = 0;
        byte[] buf = new byte[32768];
        try (InputStream is = getContentResolver().openInputStream(inUri);
             java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(is)) {
            if (is == null) throw new java.io.IOException("cannot open source");
            java.util.zip.ZipEntry ze;
            while ((ze = zis.getNextEntry()) != null) {
                String name = ze.getName().replace('\\', '/');
                while (name.startsWith("/")) name = name.substring(1);
                if (name.isEmpty() || name.contains("..") || isCacheSubdir(name) || ze.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                // Bare PC save files at the ZIP root (e.g. Profile.BurnoutParadiseSave) go straight
                // into the game's AppData/Local/Criterion Games/Burnout Paradise/Save/ directory.
                if (!name.contains("/") && name.toLowerCase(Locale.ROOT).endsWith(".burnoutparadisesave")) {
                    name = "AppData/Local/Criterion Games/Burnout Paradise/Save/" + name;
                }
                File dst = new File(root, name);
                String canonDst = dst.getCanonicalPath();
                if (!canonDst.startsWith(canonRoot)) {
                    zis.closeEntry();
                    continue;
                }
                File parent = dst.getParentFile();
                if (parent != null) parent.mkdirs();
                try (FileOutputStream fos = new FileOutputStream(dst)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                }
                count++;
                zis.closeEntry();
            }
        }
        return count;
    }

    private String driverMode() {
        String m = prefs.getString("driver", "auto");
        if ("custom".equals(m) && driverManager.getInstalled() == null) return "auto";
        return m;
    }

    private void cycleDriverMode() {
        VulkanDriverManager.DriverInfo custom = driverManager.getInstalled();
        String[] vals = custom != null
                ? new String[] { "auto", "turnip", "system", "custom" }
                : new String[] { "auto", "turnip", "system" };
        String cur = driverMode();
        int idx = 0;
        for (int i = 0; i < vals.length; i++) if (vals[i].equals(cur)) idx = i;
        String next = vals[(idx + 1) % vals.length];
        prefs.edit().putString("driver", next).apply();
        writeRuntimeConfig();
        appendLauncherLog("driver changed -> " + next);
        updateDriverButtons();
    }

    private void updateDriverButtons() {
        VulkanDriverManager.DriverInfo custom = driverManager.getInstalled();
        String mode = driverMode();
        String label;
        if ("turnip".equals(mode)) label = getString(R.string.driver_opt_turnip);
        else if ("system".equals(mode)) label = getString(R.string.driver_opt_system);
        else if ("custom".equals(mode) && custom != null) label = getString(R.string.driver_opt_custom, custom.name);
        else label = getString(R.string.driver_opt_auto);
        driverBtn.setText(getString(R.string.btn_vulkan_driver, label));
        if (custom != null) {
            removeDriverBtn.setText(getString(R.string.btn_remove_driver, custom.name));
            removeDriverBtn.setVisibility(View.VISIBLE);
        } else {
            removeDriverBtn.setVisibility(View.GONE);
        }
    }

    private void pickDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(i, PICK_DRIVER);
    }

    private void copyLog() {
        String text = buildDiagnosticLog(new File(filesDir(), "port-runtime.log"));
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("BurnoutPort log", text));
        status.setText(R.string.log_copied);
    }

    private void createExportLogDocument() {
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, "burnout-paradise-log-" + ts + ".txt");
        startActivityForResult(i, EXPORT_LOG);
    }

    private String queryUriDisplayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri, new String[] { android.provider.OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) { }
        String seg = uri.getLastPathSegment();
        return seg != null ? seg.substring(seg.lastIndexOf('/') + 1) : "log.txt";
    }

    private String buildDiagnosticHeader(File logFile) {
        StringBuilder hdr = new StringBuilder();
        String ver = versionName();
        long vcode = 0;
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            vcode = pi.getLongVersionCode();
        } catch (Exception ignored) { }
        VulkanDriverManager.DriverInfo custom = driverManager.getInstalled();
        hdr.append("=== Burnout Paradise Recomp Diagnostics ===\n");
        hdr.append("App: v").append(ver).append(" (code ").append(vcode).append(", Lazy JIT)\n");
        hdr.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (Android ").append(Build.VERSION.RELEASE).append(" / API ")
                .append(Build.VERSION.SDK_INT).append(")\n");
        hdr.append("Settings: driver=").append(driverMode())
                .append(" dxvk=").append(dxvkMode())
                .append(" res=").append(resMode())
                .append(" gfx=").append(gfxMode())
                .append(" hud=").append(hudMode())
                .append(" storage=").append(useSdStorage() ? "sd" : "internal");
        if (custom != null) {
            hdr.append(" [custom='").append(custom.name).append("' path='").append(custom.libraryFile.getAbsolutePath()).append("']");
        }
        hdr.append('\n');
        hdr.append("Paths: files=").append(filesDir().getAbsolutePath())
                .append(" gameInstalled=").append(GameImporter.installed(gameDir())).append('\n');
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                hdr.append("Memory: total=").append(mi.totalMem / (1024 * 1024))
                        .append("MB avail=").append(mi.availMem / (1024 * 1024))
                        .append("MB lowMem=").append(mi.lowMemory).append('\n');
            }
        } catch (Exception ignored) { }
        if (logFile.isFile()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(logFile), StandardCharsets.UTF_8))) {
                for (int i = 0; i < 40; i++) {
                    String line = br.readLine();
                    if (line == null) break;
                    if (line.contains("Vulkan driver:") || line.contains("Vulkan physical device API")) {
                        hdr.append("Startup: ").append(line).append('\n');
                    }
                }
            } catch (Exception ignored) { }
        }
        return hdr.toString();
    }

    private static String readOwnLogcatTail() {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "250").redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int kept = 0;
                while ((line = br.readLine()) != null && kept < 250) {
                    if (line.contains("burnoutport") || line.contains("AndroidRuntime")
                            || line.contains(" F DEBUG") || line.contains("Fatal signal")
                            || line.contains("libc") || line.contains("linker")
                            || line.contains("vulkan") || line.contains("Vulkan") || line.contains("dxvk")) {
                        sb.append(line).append('\n');
                        kept++;
                    }
                }
            }
            p.destroy();
        } catch (Exception e) {
            sb.append("(logcat unavailable: ").append(e.getMessage()).append(")\n");
        }
        return sb.length() > 0 ? sb.toString() : "(no matching app logcat entries)\n";
    }

    private String buildDiagnosticLog(File logFile) {
        StringBuilder sb = new StringBuilder();
        sb.append(buildDiagnosticHeader(logFile));
        sb.append("=== Launcher log ===\n").append(readLogTail100(launcherLogFile())).append('\n');
        sb.append("=== Runtime log tail ===\n").append(readLogTail100(logFile)).append('\n');
        if (!logFile.isFile() || logFile.length() == 0) {
            sb.append("=== App logcat (crash capture) ===\n").append(readOwnLogcatTail());
        }
        return sb.toString();
    }

    private String writeFullDiagnosticExport(Uri outUri) {
        File mainLog = new File(filesDir(), "port-runtime.log");
        File trapFile = new File(filesDir(), "port-last-trap.txt");
        try (OutputStream os = getContentResolver().openOutputStream(outUri, "wt");
             java.io.BufferedWriter bw = new java.io.BufferedWriter(new java.io.OutputStreamWriter(os, StandardCharsets.UTF_8))) {
            if (os == null) return "cannot open destination";
            bw.write(buildDiagnosticHeader(mainLog));
            bw.write("=== Launcher log ===\n");
            appendFilteredLog(bw, launcherLogFile(), 256 * 1024);
            bw.write('\n');
            if (trapFile.isFile() && trapFile.length() > 0) {
                bw.write("=== port-last-trap.txt ===\n");
                appendFilteredLog(bw, trapFile, 256 * 1024);
                bw.write('\n');
            }
            bw.write("=== Full port-runtime.log ===\n");
            appendFilteredLog(bw, mainLog, 4 * 1024 * 1024);
            bw.write("\n=== App logcat (recent process logs / crash) ===\n");
            bw.write(readOwnLogcatTail());
            bw.flush();
            return null;
        } catch (Exception e) {
            return e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    private static void appendFilteredLog(java.io.BufferedWriter bw, File f, long maxBytes) throws java.io.IOException {
        if (!f.isFile()) { bw.write("(no log yet)\n"); return; }
        long written = 0;
        int skippedTeardown = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains("VirtualFree(") || line.contains("DeleteCriticalSection(")) {
                    skippedTeardown++;
                    continue;
                }
                if (skippedTeardown > 0) {
                    String note = "... (" + skippedTeardown + " teardown lines collapsed)\n";
                    bw.write(note);
                    written += note.length();
                    skippedTeardown = 0;
                }
                if (written + line.length() + 1 > maxBytes) {
                    bw.write("\n... (truncated at " + (maxBytes / 1024) + " KB)\n");
                    return;
                }
                bw.write(line);
                bw.write('\n');
                written += line.length() + 1;
            }
        }
        if (skippedTeardown > 0) {
            bw.write("... (" + skippedTeardown + " teardown lines collapsed)\n");
        }
    }

    private static String readLogTail100(File f) {
        if (!f.isFile()) return "(no log yet)";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            int cap = (int) Math.min(len, 32768L);
            raf.seek(len - cap);
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            int start = Math.max(0, lines.length - 100);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < lines.length; i++) sb.append(lines[i]).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "Log read error: " + e.getMessage();
        }
    }

    private void startGame() {
        extractBundledNls();
        writeRuntimeConfig();
        applyConfigIniSettings();
        appendLauncherLog("startGame driver=" + driverMode() + " dxvk=" + dxvkMode()
                + " res=" + resMode() + " gfx=" + gfxMode() + " hud=" + hudMode()
                + " filesDir=" + filesDir().getAbsolutePath());
        startActivity(new Intent(this, GameActivity.class));
    }

    private void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(i, PICK_FOLDER);
    }

    private void pickPack() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(i, PICK_PACK);
    }

    private void setBusy(boolean busy) {
        playBtn.setEnabled(!busy && GameImporter.installed(gameDir()));
        importBtn.setEnabled(!busy);
        packBtn.setEnabled(!busy);
        clearJitBtn.setEnabled(!busy && dirSize(jitCacheDir()) > 0L);
        clearShaderBtn.setEnabled(!busy && totalShaderCacheSize() > 0L);
        driverBtn.setEnabled(!busy);
        importDriverBtn.setEnabled(!busy);
        removeDriverBtn.setEnabled(!busy);
        dxvkBtn.setEnabled(!busy);
        resBtn.setEnabled(!busy);
        gfxBtn.setEnabled(!busy);
        hudBtn.setEnabled(!busy);
        storageBtn.setEnabled(!busy);
        exportSavesBtn.setEnabled(!busy);
        importSavesBtn.setEnabled(!busy);
        copyLogBtn.setEnabled(!busy);
        exportLogBtn.setEnabled(!busy);
        bar.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (req == EXPORT_LOG) {
            new Thread(() -> {
                String err = writeFullDiagnosticExport(uri);
                String name = queryUriDisplayName(uri);
                ui.post(() -> {
                    if (err == null) status.setText(getString(R.string.log_exported, name));
                    else status.setText(getString(R.string.log_export_failed, err));
                });
            }, "log-export").start();
            return;
        }
        if (req == EXPORT_SAVES) {
            new Thread(() -> {
                try {
                    int n = exportSavesZip(uri);
                    String name = queryUriDisplayName(uri);
                    appendLauncherLog("exportSaves ok files=" + n + " name=" + name);
                    ui.post(() -> status.setText(n > 0 ? getString(R.string.saves_exported, name, n) : getString(R.string.saves_export_empty)));
                } catch (Exception e) {
                    String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                    appendLauncherLog("exportSaves fail: " + msg);
                    ui.post(() -> status.setText(getString(R.string.saves_export_failed, msg)));
                }
            }, "saves-export").start();
            return;
        }
        if (req == IMPORT_SAVES) {
            new Thread(() -> {
                try {
                    int n = importSavesZip(uri);
                    appendLauncherLog("importSaves ok files=" + n);
                    ui.post(() -> status.setText(getString(R.string.saves_imported, n)));
                } catch (Exception e) {
                    String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                    appendLauncherLog("importSaves fail: " + msg);
                    ui.post(() -> status.setText(getString(R.string.saves_import_failed, msg)));
                }
            }, "saves-import").start();
            return;
        }
        if (req == PICK_DRIVER) {
            status.setText(R.string.driver_importing);
            new Thread(() -> {
                VulkanDriverManager.ImportResult r = driverManager.importUri(uri);
                ui.post(() -> {
                    if (r.ok && r.info != null) {
                        prefs.edit().putString("driver", "custom").apply();
                        writeRuntimeConfig();
                    }
                    updateDriverButtons();
                    status.setText(r.message);
                });
            }, "driver-import").start();
            return;
        }
        if (req == PICK_FOLDER) {
            setBusy(true);
            importer = new GameImporter(this, gameDir(), (file, done, total, bps) -> ui.post(() -> {
                bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
                String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
                status.setText(getString(R.string.progress_copying, file, done / 1e9, total / 1e9, rate));
            }));
            final GameImporter imp = importer;
            new Thread(() -> {
                GameImporter.Result r = imp.importTree(uri);
                ui.post(() -> {
                    importer = null;
                    setBusy(false);
                    refresh();
                    status.setText(r.message);
                });
            }).start();
        } else if (req == PICK_PACK) {
            try {
                packFd = getContentResolver().openFileDescriptor(uri, "r");
                if (packFd == null) { status.setText(R.string.status_pack_unreadable); return; }
            } catch (Exception e) {
                status.setText(getString(R.string.status_pack_unreadable_err, e.getMessage()));
                return;
            }
            setBusy(true);
            importer = new GameImporter(this, gameDir(), (file, done, total, bps) -> ui.post(() -> {
                bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
                String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
                status.setText(getString(R.string.progress_extracting, file, done / 1e9, total / 1e9, rate));
            }));
            final GameImporter imp = importer;
            final ParcelFileDescriptor pfd = packFd;
            new Thread(() -> {
                GameImporter.Result r;
                try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                    r = imp.extractPack(fis.getChannel());
                } catch (Exception e) {
                    r = new GameImporter.Result(false, getString(R.string.imp_extract_failed, e.getMessage()));
                } finally {
                    try { pfd.close(); } catch (Exception ignored) {}
                }
                final GameImporter.Result out = r;
                ui.post(() -> {
                    packFd = null;
                    importer = null;
                    setBusy(false);
                    refresh();
                    status.setText(out.message);
                });
            }).start();
        }
    }

    @Override
    protected void onDestroy() {
        if (importer != null) importer.cancel();
        super.onDestroy();
    }
}

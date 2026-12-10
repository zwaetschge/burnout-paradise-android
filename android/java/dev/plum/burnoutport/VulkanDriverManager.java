package dev.plum.burnoutport;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Manages user-imported custom Vulkan drivers (standard Adrenotools .zip with
 * meta.json + .so, or a raw arm64-v8a .so file) inside app-private files/drivers/custom/,
 * and persists files/drivers/driver_config.txt for libport_main.so / libburnout_static.so.
 */
final class VulkanDriverManager {
    private static final String META_FILE = "driver_meta.json";
    private static final String CONFIG_FILE = "driver_config.txt";
    private static final int ELF_MACHINE_AARCH64 = 183; // 0xB7

    static final class DriverInfo {
        final String name;
        final String libraryName;
        final File dir;
        final File libraryFile;

        DriverInfo(String name, String libraryName, File dir) {
            this.name = name;
            this.libraryName = libraryName;
            this.dir = dir;
            this.libraryFile = new File(dir, libraryName);
        }
    }

    static final class ImportResult {
        final boolean ok;
        final String message;
        final DriverInfo info;

        ImportResult(boolean ok, String message, DriverInfo info) {
            this.ok = ok;
            this.message = message;
            this.info = info;
        }
    }

    private final Context ctx;
    private final File driversRoot;
    private final File customDir;

    VulkanDriverManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.driversRoot = new File(this.ctx.getFilesDir(), "drivers");
        this.customDir = new File(driversRoot, "custom");
    }

    DriverInfo getInstalled() {
        File meta = new File(customDir, META_FILE);
        if (!meta.isFile()) return null;
        try {
            JSONObject obj = new JSONObject(readUtf8(meta));
            String name = obj.optString("name", "").trim();
            String lib = obj.optString("libraryName", "").trim();
            if (lib.isEmpty() || lib.contains("/") || lib.contains("..")) return null;
            File so = new File(customDir, lib);
            if (!so.isFile() || so.length() < 64) return null;
            if (name.isEmpty()) name = lib;
            return new DriverInfo(name, lib, customDir);
        } catch (Exception ignored) {
            return null;
        }
    }

    boolean remove() {
        return deleteRecursive(customDir);
    }

    void writeDriverConfig(String mode) {
        writeDriverConfig(mode, null, null, 0, null);
    }

    void writeDriverConfig(String mode, String dxvkLib, String filesDirPath) {
        writeDriverConfig(mode, dxvkLib, filesDirPath, 0, null);
    }

    void writeDriverConfig(String mode, String dxvkLib, String filesDirPath, int resHeight, String hudValue) {
        try {
            driversRoot.mkdirs();
            DriverInfo info = getInstalled();
            String effMode = mode != null && !mode.isEmpty() ? mode : "auto";
            if ("custom".equals(effMode) && info == null) effMode = "auto";
            StringBuilder sb = new StringBuilder();
            sb.append("mode=").append(effMode).append('\n');
            if ("custom".equals(effMode) && info != null) {
                sb.append("dir=").append(info.dir.getAbsolutePath()).append('\n');
                sb.append("lib=").append(info.libraryName).append('\n');
                sb.append("name=").append(info.name.replace('\n', ' ').replace('\r', ' ')).append('\n');
            }
            if (dxvkLib != null && !dxvkLib.isEmpty()) {
                sb.append("dxvk=").append(dxvkLib.replace('\n', ' ').replace('\r', ' ')).append('\n');
            }
            if (filesDirPath != null && !filesDirPath.isEmpty()) {
                sb.append("files_dir=").append(filesDirPath.replace('\n', ' ').replace('\r', ' ')).append('\n');
            }
            if (resHeight > 0) {
                sb.append("res_height=").append(resHeight).append('\n');
            }
            if (hudValue != null && !hudValue.isEmpty()) {
                sb.append("hud=").append(hudValue.replace('\n', ' ').replace('\r', ' ')).append('\n');
            }
            try (FileOutputStream fo = new FileOutputStream(new File(driversRoot, CONFIG_FILE))) {
                fo.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    ImportResult importFromDropFolder(File externalFilesDir) {
        if (externalFilesDir == null) return null;
        File dropDir = new File(externalFilesDir, "drivers");
        if (!dropDir.isDirectory()) return null;
        File[] list = dropDir.listFiles();
        if (list == null) return null;
        File best = null;
        for (File f : list) {
            if (!f.isFile()) continue;
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (!n.endsWith(".zip") && !n.endsWith(".so")) continue;
            if (best == null || f.lastModified() > best.lastModified()) best = f;
        }
        if (best == null) return null;
        ImportResult res = importFile(best, best.getName());
        if (res.ok) {
            best.delete();
        }
        return res;
    }

    ImportResult importUri(Uri uri) {
        ContentResolver cr = ctx.getContentResolver();
        String displayName = queryDisplayName(cr, uri);
        if (displayName == null || displayName.isEmpty()) displayName = "custom_driver";
        File stage = new File(ctx.getCacheDir(), "driver_uri_" + System.currentTimeMillis());
        try {
            if (!stage.mkdirs()) {
                return new ImportResult(false, ctx.getString(R.string.driver_import_failed, "mkdir failed"), null);
            }
            File picked = new File(stage, "picked.bin");
            try (InputStream in = cr.openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(picked)) {
                if (in == null) {
                    return new ImportResult(false, ctx.getString(R.string.driver_import_failed, "unreadable URI"), null);
                }
                byte[] buf = new byte[65536];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 256L * 1024 * 1024) {
                        return new ImportResult(false, ctx.getString(R.string.driver_import_failed, "file too large"), null);
                    }
                    out.write(buf, 0, n);
                }
            }
            return importFile(picked, displayName);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            return new ImportResult(false, ctx.getString(R.string.driver_import_failed, msg), null);
        } finally {
            deleteRecursive(stage);
        }
    }

    private ImportResult importFile(File picked, String displayName) {
        File stage = new File(ctx.getCacheDir(), "driver_stage_" + System.currentTimeMillis());
        try {
            if (!stage.mkdirs()) {
                return new ImportResult(false, ctx.getString(R.string.driver_import_failed, "mkdir failed"), null);
            }

            byte[] magic = new byte[4];
            try (InputStream in = new FileInputStream(picked)) {
                if (in.read(magic) < 4) {
                    return new ImportResult(false, ctx.getString(R.string.driver_import_invalid), null);
                }
            }

            File outDir = new File(stage, "extracted");
            if (!outDir.mkdirs()) {
                return new ImportResult(false, ctx.getString(R.string.driver_import_failed, "mkdir failed"), null);
            }

            String driverName = null;
            String libraryName = null;

            boolean isZip = magic[0] == 'P' && magic[1] == 'K' && (magic[2] == 3 || magic[2] == 5 || magic[2] == 7);
            boolean isElf = magic[0] == 0x7F && magic[1] == 'E' && magic[2] == 'L' && magic[3] == 'F';

            if (isZip) {
                String metaJson = null;
                List<String> extractedSos = new ArrayList<>();
                try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(picked)))) {
                    ZipEntry ze;
                    while ((ze = zis.getNextEntry()) != null) {
                        if (ze.isDirectory()) continue;
                        String rawName = ze.getName().replace('\\', '/');
                        if (rawName.contains("..")) continue;
                        String base = rawName.substring(rawName.lastIndexOf('/') + 1);
                        if (base.isEmpty()) continue;
                        String lower = base.toLowerCase(Locale.ROOT);
                        if (lower.equals("meta.json")) {
                            metaJson = readStreamUtf8(zis, 256 * 1024);
                        } else if (lower.endsWith(".so")) {
                            File dst = new File(outDir, base);
                            copyStream(zis, dst);
                            extractedSos.add(base);
                        }
                    }
                }
                if (metaJson != null) {
                    try {
                        JSONObject meta = new JSONObject(metaJson);
                        String mLib = meta.optString("libraryName", "").trim();
                        if (!mLib.isEmpty()) {
                            mLib = mLib.replace('\\', '/');
                            mLib = mLib.substring(mLib.lastIndexOf('/') + 1);
                            libraryName = mLib;
                        }
                        String mName = meta.optString("name", "").trim();
                        String mVer = meta.optString("driverVersion", "").trim();
                        if (!mName.isEmpty()) {
                            driverName = (!mVer.isEmpty() && !mName.contains(mVer)) ? (mName + " " + mVer) : mName;
                        }
                    } catch (Exception ignored) { }
                }
                if (libraryName == null || !new File(outDir, libraryName).isFile()) {
                    for (String s : extractedSos) {
                        if (s.toLowerCase(Locale.ROOT).startsWith("libvulkan")) { libraryName = s; break; }
                    }
                    if (libraryName == null && !extractedSos.isEmpty()) libraryName = extractedSos.get(0);
                }
                if (libraryName == null || !new File(outDir, libraryName).isFile()) {
                    return new ImportResult(false, ctx.getString(R.string.driver_import_no_so), null);
                }
                if (!isArm64Elf(new File(outDir, libraryName))) {
                    return new ImportResult(false, ctx.getString(R.string.driver_import_not_arm64), null);
                }
                if (driverName == null || driverName.isEmpty()) {
                    driverName = stripExtension(displayName);
                }
            } else if (isElf) {
                if (!isArm64Elf(picked)) {
                    return new ImportResult(false, ctx.getString(R.string.driver_import_not_arm64), null);
                }
                String safeName = displayName.replaceAll("[^A-Za-z0-9._-]", "_");
                if (!safeName.toLowerCase(Locale.ROOT).endsWith(".so")) safeName = safeName + ".so";
                if (!safeName.startsWith("lib")) safeName = "lib" + safeName;
                libraryName = safeName;
                driverName = stripExtension(displayName);
                File dst = new File(outDir, libraryName);
                try (InputStream in = new FileInputStream(picked)) { copyStream(in, dst); }
            } else {
                return new ImportResult(false, ctx.getString(R.string.driver_import_invalid), null);
            }

            JSONObject metaOut = new JSONObject();
            metaOut.put("name", driverName);
            metaOut.put("libraryName", libraryName);
            try (FileOutputStream fo = new FileOutputStream(new File(outDir, META_FILE))) {
                fo.write(metaOut.toString().getBytes(StandardCharsets.UTF_8));
            }

            deleteRecursive(customDir);
            driversRoot.mkdirs();
            if (!outDir.renameTo(customDir)) {
                copyDir(outDir, customDir);
            }
            File[] files = customDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.getName().endsWith(".so")) {
                        f.setReadable(true, false);
                        f.setExecutable(true, false);
                    }
                }
            }
            DriverInfo info = getInstalled();
            if (info == null) {
                return new ImportResult(false, ctx.getString(R.string.driver_import_failed, "verification failed"), null);
            }
            return new ImportResult(true, ctx.getString(R.string.driver_import_ok, info.name), info);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            return new ImportResult(false, ctx.getString(R.string.driver_import_failed, msg), null);
        } finally {
            deleteRecursive(stage);
        }
    }

    private static boolean isArm64Elf(File f) throws IOException {
        byte[] hdr = new byte[20];
        try (InputStream in = new FileInputStream(f)) {
            if (in.read(hdr) < 20) return false;
        }
        if (hdr[0] != 0x7F || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return false;
        if (hdr[4] != 2 || hdr[5] != 1) return false; // ELF64, little-endian
        int eMachine = (hdr[18] & 0xFF) | ((hdr[19] & 0xFF) << 8);
        return eMachine == ELF_MACHINE_AARCH64;
    }

    private static String queryDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        String seg = uri.getLastPathSegment();
        return seg != null ? seg.substring(seg.lastIndexOf('/') + 1) : null;
    }

    private static String stripExtension(String s) {
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(0, dot) : s;
    }

    private static void copyStream(InputStream in, File dst) throws IOException {
        try (FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String readStreamUtf8(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n, total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) break;
            bos.write(buf, 0, n);
        }
        return bos.toString("UTF-8");
    }

    private static String readUtf8(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readStreamUtf8(in, 256 * 1024);
        }
    }

    private static void copyDir(File src, File dst) throws IOException {
        dst.mkdirs();
        File[] list = src.listFiles();
        if (list == null) return;
        for (File f : list) {
            File target = new File(dst, f.getName());
            if (f.isDirectory()) copyDir(f, target);
            else try (InputStream in = new FileInputStream(f)) { copyStream(in, target); }
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursive(c);
        }
        return f.delete();
    }
}

package com.qqvault.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private WebView web;
    private LocalServer server;
    private String pendingExportUin, pendingExportGid, pendingExportName;
    private boolean pendingImport = false;
    private static final int REQ_EXPORT = 7101, REQ_IMPORT = 7102, REQ_DEBUG = 7103, REQ_HTML = 7104;
    private boolean pendingDebug = false;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        final Thread.UncaughtExceptionHandler prevCrash = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                if (SyncEngine.debugEnabled(MainActivity.this)) {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
                    SyncEngine.appendDebugLog(MainActivity.this, "debug/crash.log", ts + " thread=" + t.getName() + "\n" + sw + "\n");
                }
            } catch (Exception ignored) {}
            if (prevCrash != null) prevCrash.uncaughtException(t, e);
        });
        ensureVault();
        FrameLayout root = new FrameLayout(this);
        JSONObject initSt = SyncEngine.readJson(SyncEngine.settingsFile(this));
        boolean initDark = initSt != null && initSt.optBoolean("darkMode", false);
        root.setBackgroundColor(initDark ? Color.parseColor("#111318") : Color.parseColor("#f2f2f5"));
        web = new WebView(this);
        web.setBackgroundColor(initDark ? Color.parseColor("#111318") : Color.parseColor("#f2f2f5"));
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        applySystemBars(initDark ? "#111318" : "#f2f2f5", !initDark);
        WebView.setWebContentsDebuggingEnabled(true);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                Uri u = request.getUrl();
                String h = u == null ? null : u.getHost();
                if (h == null || (!"127.0.0.1".equals(h) && !"localhost".equals(h))) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }
        });
        web.addJavascriptInterface(new Bridge(), "QQVaultBridge");
        try {
            server = new LocalServer(this);
            web.loadUrl(server.url());
            JSONObject st = SyncEngine.readJson(SyncEngine.settingsFile(this));
            if (st != null) SyncScheduler.apply(this, st);
            if (getIntent() != null && getIntent().getBooleanExtra("sync", false)) {
                new Thread(() -> {
                    SyncEngine.run(MainActivity.this);
                    runOnUiThread(() -> { if (web != null) web.evaluateJavascript("window.qqvaultReload && window.qqvaultReload()", null); });
                }, "qqv-ifsync").start();
            }
        } catch (Exception e) { Toast.makeText(this, "本地服务启动失败: " + e.getMessage(), Toast.LENGTH_LONG).show(); }
    }

    private void ensureVault() {
        try {
            File v = SyncEngine.vault(this); v.mkdirs();
            File pf = SyncEngine.profilesFile(this);
            if (!pf.exists()) { JSONObject o = new JSONObject(); o.put("schema", 1); o.put("active", ""); o.put("profiles", new JSONArray()); SyncEngine.writeText(pf, o.toString()); }
            File sf = SyncEngine.settingsFile(this);
            if (!sf.exists()) { JSONObject o = new JSONObject(); o.put("theme", "qq"); o.put("view", "chat"); o.put("autoSync", false); o.put("autoSyncIntervalMin", 30); o.put("syncRetractions", false); SyncEngine.writeText(sf, o.toString()); }
        } catch (Exception ignored) {}
    }

    private final class Bridge {
        @JavascriptInterface public void exportGroup(String uin, String gid) {
            runOnUiThread(() -> {
                if (SyncEngine.TASK_RUNNING.get()) { toast("已有导入/导出任务正在进行"); return; }
                try {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/zip");
                    String name = "qqvault-" + gid + "-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(new java.util.Date()) + ".zip";
                    i.putExtra(Intent.EXTRA_TITLE, name);
                    pendingExportUin = uin; pendingExportGid = gid; pendingExportName = name;
                    startActivityForResult(i, REQ_EXPORT);
                } catch (Exception e) { toast("无法打开保存对话框"); }
            });
        }
        @JavascriptInterface public void exportHtml(String uin, String gid) {
            runOnUiThread(() -> {
                if (SyncEngine.TASK_RUNNING.get()) { toast("已有导入/导出任务正在进行"); return; }
                try {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("text/html");
                    String name = "qqvault-" + gid + "-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(new java.util.Date()) + ".html";
                    i.putExtra(Intent.EXTRA_TITLE, name);
                    pendingExportUin = uin; pendingExportGid = gid; pendingExportName = name;
                    startActivityForResult(i, REQ_HTML);
                } catch (Exception e) { toast("无法打开保存对话框"); }
            });
        }
        @JavascriptInterface public void saveImage(String uin, String file) {
            runOnUiThread(() -> new Thread(() -> {
                try {
                    File src = SyncEngine.resolveMediaFile(MainActivity.this, uin, file);
                    String msg = MediaSaver.saveImage(MainActivity.this, src, src == null ? null : src.getName());
                    runOnUiThread(() -> toast(msg));
                } catch (Exception e) { runOnUiThread(() -> toast("保存失败: " + e.getMessage())); }
            }, "qqv-save").start());
        }

        @JavascriptInterface public void mediaAction(String uin, String gid, String md5, String file, String action) {
            runOnUiThread(() -> new Thread(() -> {
                try {
                    if ("save".equals(action)) {
                        File src = (file != null && !file.isEmpty()) ? SyncEngine.resolveMediaFile(MainActivity.this, uin, file) : SyncEngine.findMediaFileAny(MainActivity.this, uin, md5);
                        String msg = MediaSaver.saveImage(MainActivity.this, src, src == null ? null : src.getName());
                        runOnUiThread(() -> toast(msg));
                    } else if ("delete".equals(action) || "purge".equals(action)) {
                        ArchiveOps.deleteMedia(MainActivity.this, uin, gid, md5, "purge".equals(action));
                        final String act = "purge".equals(action) ? "purge" : "delete";
                        final String safeMd5 = md5 == null ? "" : md5.replaceAll("[^a-fA-F0-9_]", "");
                        runOnUiThread(() -> {
                            toast("purge".equals(action) ? "已永久删除，之后同步不再同步这张图" : "已从本机归档删除（下次同步可能恢复）");
                            if (web != null) web.evaluateJavascript("window.qqvaultMediaChanged && window.qqvaultMediaChanged('" + act + "','" + safeMd5 + "')", null);
                        });
                    }
                } catch (Exception e) { runOnUiThread(() -> toast("操作失败: " + e.getMessage())); }
            }, "qqv-action").start());
        }

        @JavascriptInterface public void openExternal(String url) {
            runOnUiThread(() -> { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception e) { toast("无法打开链接"); } });
        }

        @JavascriptInterface public void openExternalVideo(String uin, String file) {
            runOnUiThread(() -> {
                try {
                    if (uin == null || file == null || uin.isEmpty() || file.isEmpty()) { toast("视频路径无效"); return; }
                    String name = file.startsWith("media/") ? file.substring("media/".length()) : file;
                    File f = SyncEngine.resolveMediaFile(MainActivity.this, uin, file);
                    if (f == null || !f.isFile()) { toast("找不到已归档的视频文件"); return; }
                    Uri uri = Uri.parse("content://" + VaultFileProvider.AUTHORITY + "/media/" + Uri.encode(uin) + "/" + Uri.encode(name));
                    Intent vi = new Intent(Intent.ACTION_VIEW);
                    vi.setDataAndType(uri, "video/mp4");
                    vi.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(vi, "选择播放器观看视频"));
                } catch (Exception e) { toast("无法调用外部播放器: " + e.getMessage()); }
            });
        }

        @JavascriptInterface public void installUpdateApk() {
            runOnUiThread(() -> {
                try {
                    File apk = AppUpdater.updateApkFile(MainActivity.this);
                    if (!apk.isFile()) { toast("安装包未就绪"); return; }
                    Uri uri = Uri.parse("content://" + VaultFileProvider.AUTHORITY + "/update.apk");
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "application/vnd.android.package-archive");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception e) { toast("无法拉起安装器: " + e.getMessage()); }
            });
        }

        @JavascriptInterface public void copyText(String text) {
            runOnUiThread(() -> {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("QQVault", text == null ? "" : text));
                        toast("已复制");
                    }
                } catch (Exception e) { toast("复制失败"); }
            });
        }

        @JavascriptInterface public void setSystemBars(String bgHex, boolean lightIcons) {
            runOnUiThread(() -> applySystemBars(bgHex, lightIcons));
        }

        @JavascriptInterface public void exportDebugLog() {
            runOnUiThread(() -> {
                if (SyncEngine.TASK_RUNNING.get()) { toast("已有导入/导出任务正在进行"); return; }
                try {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/zip");
                    String name = "qqvault-debug-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(new java.util.Date()) + ".zip";
                    i.putExtra(Intent.EXTRA_TITLE, name);
                    pendingDebug = true;
                    startActivityForResult(i, REQ_DEBUG);
                } catch (Exception e) { toast("无法打开保存对话框"); }
            });
        }

        @JavascriptInterface public void importArchive() {
            runOnUiThread(() -> {
                if (SyncEngine.TASK_RUNNING.get()) { toast("已有导入/导出任务正在进行"); return; }
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    pendingImport = true;
                    startActivityForResult(i, REQ_IMPORT);
                } catch (Exception e) { toast("无法打开文件选择器"); }
            });
        }
    }

    private void applySystemBars(String bgHex, boolean lightIcons) {
        try {
            int color = Color.parseColor(bgHex);
            android.view.Window w = getWindow();
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(color);
            w.setNavigationBarColor(color);
            View decor = w.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (lightIcons) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
            decor.setSystemUiVisibility(flags);
        } catch (Exception ignored) {}
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private void notifyWatchTask() {
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript("window.qqvaultWatchTask && window.qqvaultWatchTask()", null);
        });
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (req == REQ_DEBUG) {
            pendingDebug = false;
            SyncEngine.beginTask("debug", "导出调试日志", "正在收集环境与日志…");
            notifyWatchTask();
            new Thread(() -> {
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new RuntimeException("无法写入");
                    DebugReport.write(MainActivity.this, os, SyncEngine::updateTask);
                    SyncEngine.endTask(MainActivity.this, "调试日志已导出", null);
                } catch (Exception e) {
                    String err = e.getMessage() == null ? e.toString() : e.getMessage();
                    SyncEngine.endTask(MainActivity.this, "", "导出调试日志失败: " + err);
                }
            }, "qqv-debug").start();
        } else if (req == REQ_EXPORT) {
            final String uin = pendingExportUin, gid = pendingExportGid;
            SyncEngine.beginTask("export", "导出归档包 (.zip)", "正在准备导出清单…");
            notifyWatchTask();
            new Thread(() -> {
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new RuntimeException("无法写入");
                    ArchiveZip.export(MainActivity.this, uin, gid, os, SyncEngine::updateTask);
                    SyncEngine.endTask(MainActivity.this, "归档包导出完成", null);
                } catch (Exception e) {
                    String err = e.getMessage() == null ? e.toString() : e.getMessage();
                    SyncEngine.endTask(MainActivity.this, "", "导出失败: " + err);
                }
            }, "qqv-export").start();
        } else if (req == REQ_HTML) {
            final String uin = pendingExportUin, gid = pendingExportGid;
            SyncEngine.beginTask("html", "导出离线阅读包 (.html)", "正在读取会话消息…");
            notifyWatchTask();
            new Thread(() -> {
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new RuntimeException("无法写入");
                    HtmlExporter.export(MainActivity.this, uin, gid, os, SyncEngine::updateTask);
                    SyncEngine.endTask(MainActivity.this, "离线 HTML 导出完成", null);
                } catch (Exception e) {
                    String err = e.getMessage() == null ? e.toString() : e.getMessage();
                    SyncEngine.endTask(MainActivity.this, "", "导出 HTML 失败: " + err);
                }
            }, "qqv-html").start();
        } else if (req == REQ_IMPORT) {
            pendingImport = false;
            SyncEngine.beginTask("import", "导入归档包 (.zip)", "正在解压归档包…");
            notifyWatchTask();
            new Thread(() -> {
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is == null) throw new RuntimeException("无法读取");
                    JSONObject m = ArchiveZip.importFrom(MainActivity.this, is, SyncEngine::updateTask);
                    int mc = m == null ? 0 : m.optInt("messageCount", 0);
                    String mergedInto = m == null ? "" : m.optString("mergedIntoUin", "");
                    String doneMsg = !mergedInto.isEmpty()
                            ? ("已合并到现有账号的同群归档（" + mc + " 条消息）")
                            : (mc > 0 ? ("导入完成（" + mc + " 条消息）") : "导入完成");
                    SyncEngine.endTask(MainActivity.this, doneMsg, null);
                    runOnUiThread(() -> {
                        if (web != null) web.evaluateJavascript("window.qqvaultReload && window.qqvaultReload()", null);
                    });
                } catch (Exception e) {
                    String err = e.getMessage() == null ? e.toString() : e.getMessage();
                    SyncEngine.endTask(MainActivity.this, "", "导入失败: " + err);
                }
            }, "qqv-import").start();
        }
    }

    @Override public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("(window.qqvaultBack && window.qqvaultBack()) ? true : false", value -> {
            if ("true".equals(value)) return;
            if (web.canGoBack()) web.goBack(); else MainActivity.super.onBackPressed();
        });
    }

    @Override protected void onDestroy() {
        SyncEngine.clearPlainCache(this);
        if (server != null) server.stop();
        super.onDestroy();
    }
}

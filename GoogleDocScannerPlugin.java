package de.ricklefs.railtime;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanner;
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

@CapacitorPlugin(name = "GoogleDocScanner")
public class GoogleDocScannerPlugin extends Plugin {
    private static volatile GoogleDocScannerPlugin activeInstance;
    private ActivityResultLauncher<IntentSenderRequest> scannerLauncher;
    private PluginCall pendingCall;

    @Override
    public void load() {
        activeInstance = this;
        scannerLauncher = getBridge().registerForActivityResult(
            new ActivityResultContracts.StartIntentSenderForResult(),
            result -> handleScanResult(result.getResultCode(), result.getData())
        );
    }

    @PluginMethod
    public void scanDocument(PluginCall call) {
        if (pendingCall != null) {
            call.reject("Ein Scan läuft bereits.");
            return;
        }
        Activity activity = getActivity();
        if (activity == null || scannerLauncher == null) {
            call.reject("Android Activity nicht bereit.");
            return;
        }

        int pageLimit = call.getInt("pageLimit", 20);
        boolean galleryAllowed = call.getBoolean("galleryImportAllowed", true);

        GmsDocumentScannerOptions options = new GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(galleryAllowed)
            .setPageLimit(Math.max(1, Math.min(30, pageLimit)))
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF
            )
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build();

        GmsDocumentScanner scanner = GmsDocumentScanning.getClient(options);
        pendingCall = call;

        activity.runOnUiThread(() ->
            scanner.getStartScanIntent(activity)
                .addOnSuccessListener(intentSender -> {
                    try {
                        IntentSenderRequest req = new IntentSenderRequest.Builder(intentSender).build();
                        scannerLauncher.launch(req);
                    } catch (Exception ex) {
                        PluginCall c = pendingCall;
                        pendingCall = null;
                        if (c != null) c.reject("Startfehler Google-Scanner: " + ex.getMessage());
                    }
                })
                .addOnFailureListener(e -> {
                    PluginCall c = pendingCall;
                    pendingCall = null;
                    if (c != null) c.reject("Google ML Kit Scanner nicht verfügbar: " + e.getMessage());
                })
        );
    }

    private void handleScanResult(int resultCode, Intent data) {
        PluginCall call = pendingCall;
        pendingCall = null;
        if (call == null) return;

        if (resultCode != Activity.RESULT_OK || data == null) {
            JSObject ret = new JSObject();
            ret.put("cancelled", true);
            call.resolve(ret);
            return;
        }

        new Thread(() -> {
            TextRecognizer recognizer = null;
            try {
                GmsDocumentScanningResult scanResult = GmsDocumentScanningResult.fromActivityResultIntent(data);
                if (scanResult == null) {
                    call.reject("Kein Scan-Ergebnis empfangen.");
                    return;
                }

                JSObject ret = new JSObject();
                ret.put("cancelled", false);

                GmsDocumentScanningResult.Pdf pdf = scanResult.getPdf();
                int pageCount = 0;
                if (pdf != null && pdf.getUri() != null) {
                    String pdfB64 = readUriToBase64(pdf.getUri());
                    if (pdfB64 != null && !pdfB64.isEmpty()) {
                        ret.put("pdfBase64", "data:application/pdf;base64," + pdfB64);
                    }
                    pageCount = pdf.getPageCount();
                }

                List<GmsDocumentScanningResult.Page> pages = scanResult.getPages();
                JSArray pageImages = new JSArray();
                StringBuilder ocrBuilder = new StringBuilder();
                try {
                    recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
                } catch (Exception ignored) {
                    recognizer = null;
                }

                if (pages != null && !pages.isEmpty()) {
                    if (pageCount <= 0) pageCount = pages.size();
                    int maxOcrPages = Math.min(pages.size(), 10);
                    int maxAiImages = Math.min(pages.size(), 6);
                    for (int i = 0; i < maxOcrPages; i++) {
                        Uri imgUri = pages.get(i).getImageUri();
                        if (imgUri != null) {
                            if (i < maxAiImages) {
                                int targetDim = (i == 0) ? 1400 : 1300;
                                String imgB64 = readScaledJpegBase64(imgUri, targetDim, 78);
                                if (imgB64 != null && !imgB64.isEmpty()) {
                                    String dataUri = "data:image/jpeg;base64," + imgB64;
                                    if (i == 0) ret.put("previewBase64", dataUri);
                                    pageImages.put(dataUri);
                                }
                            }
                            if (recognizer != null) {
                                try {
                                    InputImage inputImg = InputImage.fromFilePath(getContext(), imgUri);
                                    Text visionText = Tasks.await(recognizer.process(inputImg));
                                    if (visionText != null && visionText.getText() != null) {
                                        if (ocrBuilder.length() > 0) ocrBuilder.append("\n");
                                        ocrBuilder.append("--- SEITE ").append(i + 1).append(" ---\n");
                                        ocrBuilder.append(visionText.getText());
                                    }
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                }

                ret.put("pageCount", Math.max(1, pageCount));
                ret.put("pageImages", pageImages);
                ret.put("ocrText", ocrBuilder.toString().trim());
                call.resolve(ret);
            } catch (Exception ex) {
                call.reject("Fehler beim Lesen des Google-Scans: " + ex.getMessage());
            } finally {
                if (recognizer != null) {
                    try { recognizer.close(); } catch (Exception ignored) {}
                }
            }
        }).start();
    }

    @PluginMethod
    public void saveAndShareFile(PluginCall call) {
        String rawFilename = call.getString("filename", "RED_RailTime_Dokument.pdf");
        String mimeType = call.getString("mimeType", "application/pdf");
        String base64Input = call.getString("base64", "");
        String openMode = call.getString("openMode", "download");

        if (base64Input == null || base64Input.isEmpty()) {
            call.reject("Kein Dateiinhalt übergeben.");
            return;
        }

        final String safeName = rawFilename.replaceAll("[^a-zA-Z0-9ÄÖÜäöüß._-]", "_");
        final String cleanB64 = base64Input.contains(",")
            ? base64Input.substring(base64Input.indexOf(",") + 1)
            : base64Input;

        new Thread(() -> {
            try {
                byte[] bytes = Base64.decode(cleanB64, Base64.DEFAULT);
                if (bytes == null || bytes.length == 0) {
                    call.reject("Leere Datei.");
                    return;
                }

                Uri downloadsUri = null;
                String savedLocation = "Downloads/RED_RailTime/" + safeName;

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                    values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RED_RailTime");
                    ContentResolver resolver = getContext().getContentResolver();
                    downloadsUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (downloadsUri != null) {
                        try (OutputStream os = resolver.openOutputStream(downloadsUri)) {
                            if (os != null) {
                                os.write(bytes);
                                os.flush();
                            }
                        }
                    }
                } else {
                    File dlDir = new File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "RED_RailTime"
                    );
                    if (!dlDir.exists()) dlDir.mkdirs();
                    File outFile = new File(dlDir, safeName);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                        fos.flush();
                    }
                }

                File exportDir = new File(getContext().getCacheDir(), "exports");
                if (!exportDir.exists()) exportDir.mkdirs();
                File cacheFile = new File(exportDir, safeName);
                try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
                    fos.write(bytes);
                    fos.flush();
                }

                Uri shareUri = null;
                try {
                    shareUri = FileProvider.getUriForFile(
                        getContext(),
                        getContext().getPackageName() + ".fileprovider",
                        cacheFile
                    );
                } catch (Exception ignored) {
                    shareUri = downloadsUri;
                }
                if (shareUri == null) shareUri = downloadsUri;

                final Uri finalUri = shareUri;
                final Activity activity = getActivity();
                if (activity != null && finalUri != null) {
                    activity.runOnUiThread(() -> {
                        try {
                            boolean preferView = "view".equalsIgnoreCase(openMode)
                                || ("download".equalsIgnoreCase(openMode) && "application/pdf".equalsIgnoreCase(mimeType));
                            if (preferView) {
                                Intent viewIntent = new Intent(Intent.ACTION_VIEW);
                                viewIntent.setDataAndType(finalUri, mimeType);
                                viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                                try {
                                    activity.startActivity(viewIntent);
                                    return;
                                } catch (ActivityNotFoundException ignored) {}
                            }
                            Intent sendIntent = new Intent(Intent.ACTION_SEND);
                            sendIntent.setType(mimeType);
                            sendIntent.putExtra(Intent.EXTRA_STREAM, finalUri);
                            sendIntent.putExtra(Intent.EXTRA_SUBJECT, safeName);
                            sendIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            Intent chooser = Intent.createChooser(sendIntent, safeName);
                            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            activity.startActivity(chooser);
                        } catch (Exception ignored) {}
                    });
                }

                JSObject ret = new JSObject();
                ret.put("saved", true);
                ret.put("filename", safeName);
                ret.put("location", savedLocation);
                call.resolve(ret);
            } catch (Exception ex) {
                call.reject("Fehler beim Speichern der Datei: " + ex.getMessage());
            }
        }).start();
    }

    private String readScaledJpegBase64(Uri uri, int maxDim, int quality) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream is1 = getContext().getContentResolver().openInputStream(uri)) {
                if (is1 != null) BitmapFactory.decodeStream(is1, null, bounds);
            }
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            if (w <= 0 || h <= 0) return readUriToBase64(uri);

            int sample = 1;
            int longest = Math.max(w, h);
            while ((longest / sample) > maxDim * 2) sample *= 2;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp;
            try (InputStream is2 = getContext().getContentResolver().openInputStream(uri)) {
                if (is2 == null) return "";
                bmp = BitmapFactory.decodeStream(is2, null, opts);
            }
            if (bmp == null) return readUriToBase64(uri);

            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            int maxCur = Math.max(bw, bh);
            Bitmap target = bmp;
            if (maxCur > maxDim) {
                float scale = (float) maxDim / (float) maxCur;
                int nw = Math.max(1, Math.round(bw * scale));
                int nh = Math.max(1, Math.round(bh * scale));
                target = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                if (target != bmp) bmp.recycle();
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            target.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            target.recycle();
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception ex) {
            try { return readUriToBase64(uri); } catch (Exception ignored) { return ""; }
        }
    }


    public static void notifySharedFilesAvailable() {
        try {
            if (activeInstance != null) {
                activeInstance.notifyListeners("sharedFilesReceived", new JSObject());
            }
        } catch (Exception ignored) {}
    }

    @PluginMethod
    public void consumeSharedFiles(PluginCall call) {
        new Thread(() -> {
            JSArray outArr = new JSArray();
            try {
                File dir = new File(getContext().getCacheDir(), "incoming_share");
                if (dir.exists() && dir.isDirectory()) {
                    File[] files = dir.listFiles((d, name) -> name.endsWith(".bin"));
                    if (files != null) {
                        java.util.Arrays.sort(files);
                        for (File bin : files) {
                            String metaPath = bin.getAbsolutePath().replaceAll("\\.bin$", ".meta");
                            File metaFile = new File(metaPath);
                            String origName = bin.getName();
                            String mime = "application/pdf";
                            try {
                                if (metaFile.exists()) {
                                    byte[] mb = readFileBytes(metaFile);
                                    String mtxt = new String(mb, java.nio.charset.StandardCharsets.UTF_8);
                                    String[] lines = mtxt.split("\\n");
                                    if (lines.length >= 1 && !lines[0].trim().isEmpty()) origName = lines[0].trim();
                                    if (lines.length >= 2 && !lines[1].trim().isEmpty()) mime = lines[1].trim();
                                }
                                byte[] data = readFileBytes(bin);
                                if (data.length > 0) {
                                    JSObject item = new JSObject();
                                    item.put("filename", origName);
                                    item.put("mimeType", mime);
                                    item.put("size", data.length);
                                    item.put("base64", Base64.encodeToString(data, Base64.NO_WRAP));
                                    outArr.put(item);
                                }
                            } catch (Exception ignored) {
                            } finally {
                                try { bin.delete(); } catch (Exception ignored) {}
                                try { metaFile.delete(); } catch (Exception ignored) {}
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
            JSObject ret = new JSObject();
            ret.put("files", outArr);
            call.resolve(ret);
        }).start();
    }


    private static final String NATIVE_AUTH_PREFS = "red_railtime_native_prefs";

    @PluginMethod
    public void savePersistentAuth(PluginCall call) {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(NATIVE_AUTH_PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = prefs.edit();
            if (call.getData() != null && call.getData().has("sessionJson")) {
                String s = call.getString("sessionJson", "");
                if (s != null && !s.isEmpty()) ed.putString("session_json", s);
                else ed.remove("session_json");
            }
            if (call.getData() != null && call.getData().has("cloudSyncJson")) {
                String c = call.getString("cloudSyncJson", "");
                if (c != null && !c.isEmpty()) ed.putString("cloud_sync_json", c);
                else ed.remove("cloud_sync_json");
            }
            ed.commit();
            JSObject ret = new JSObject();
            ret.put("ok", true);
            call.resolve(ret);
        } catch (Exception ex) {
            call.reject("Fehler beim Speichern der Sitzung: " + ex.getMessage());
        }
    }

    @PluginMethod
    public void loadPersistentAuth(PluginCall call) {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(NATIVE_AUTH_PREFS, Context.MODE_PRIVATE);
            JSObject ret = new JSObject();
            ret.put("sessionJson", prefs.getString("session_json", ""));
            ret.put("cloudSyncJson", prefs.getString("cloud_sync_json", ""));
            call.resolve(ret);
        } catch (Exception ex) {
            JSObject ret = new JSObject();
            ret.put("sessionJson", "");
            ret.put("cloudSyncJson", "");
            call.resolve(ret);
        }
    }

    @PluginMethod
    public void clearPersistentSession(PluginCall call) {
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(NATIVE_AUTH_PREFS, Context.MODE_PRIVATE);
            prefs.edit().remove("session_json").commit();
            JSObject ret = new JSObject();
            ret.put("ok", true);
            call.resolve(ret);
        } catch (Exception ex) {
            JSObject ret = new JSObject();
            ret.put("ok", false);
            call.resolve(ret);
        }
    }

    private byte[] readFileBytes(File f) throws Exception {
        try (InputStream is = new java.io.FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private String readUriToBase64(Uri uri) throws Exception {
        try (InputStream is = getContext().getContentResolver().openInputStream(uri);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            if (is == null) return "";
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) != -1) {
                baos.write(buf, 0, len);
            }
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        }
    }

    @PluginMethod
    public void getBatteryOptimizationStatus(PluginCall call) {
        JSObject res = new JSObject();
        boolean ignored = true;
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && getContext() != null) {
                android.os.PowerManager pm = (android.os.PowerManager) getContext().getSystemService(android.content.Context.POWER_SERVICE);
                ignored = (pm != null && pm.isIgnoringBatteryOptimizations(getContext().getPackageName()));
            }
        } catch (Exception ignoredEx) {}
        res.put("batteryOptIgnored", ignored);
        call.resolve(res);
    }

    private static int batOptPromptAttempts = 0;
    private static int bgLocPromptAttempts = 0;

    private void launchSettingsIntentSafe(Intent primary, Intent fallback1, Intent fallback2) {
        final android.app.Activity act = getActivity();
        final android.content.Context ctx = getContext();
        Runnable task = () -> {
            Intent[] candidates = new Intent[]{ primary, fallback1, fallback2 };
            for (Intent cand : candidates) {
                if (cand == null) continue;
                try {
                    if (act != null && !act.isFinishing()) {
                        act.startActivity(cand);
                        return;
                    } else if (ctx != null) {
                        cand.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(cand);
                        return;
                    }
                } catch (Throwable ignored) {}
            }
        };
        if (act != null) {
            act.runOnUiThread(task);
        } else {
            task.run();
        }
    }

    @PluginMethod
    public void requestIgnoreBatteryOptimization(PluginCall call) {
        JSObject res = new JSObject();
        try {
            android.content.Context ctx = getContext();
            boolean preferSettings = Boolean.TRUE.equals(call.getBoolean("preferSettings", false));
            boolean ignored = true;
            String openedMode = "already_ok";
            if (ctx != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(android.content.Context.POWER_SERVICE);
                ignored = (pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName()));
                if (!ignored) {
                    String pkgUri = "package:" + ctx.getPackageName();
                    Intent directPrompt = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    directPrompt.setData(Uri.parse(pkgUri));

                    Intent appDetails = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    appDetails.setData(Uri.parse(pkgUri));

                    Intent batList = new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);

                    // Auf Samsung OneUI / Pixel / Xiaomi blockt Android einen wiederholten Direkt-Popup oft stillschweigend -> ab 2. Aufruf direkt App-Info öffnen!
                    boolean useAppDetailsFirst = preferSettings || (batOptPromptAttempts >= 1);
                    batOptPromptAttempts++;
                    if (useAppDetailsFirst) {
                        openedMode = "app_details";
                        launchSettingsIntentSafe(appDetails, batList, directPrompt);
                    } else {
                        openedMode = "direct_dialog";
                        launchSettingsIntentSafe(directPrompt, appDetails, batList);
                    }
                }
            }
            res.put("batteryOptIgnored", ignored);
            res.put("opened", !ignored);
            res.put("mode", openedMode);
            call.resolve(res);
        } catch (Exception e) {
            res.put("batteryOptIgnored", false);
            res.put("opened", false);
            res.put("mode", "error");
            call.resolve(res);
        }
    }

    @PluginMethod
    public void ensureAlwaysLocationPermission(PluginCall call) {
        JSObject res = new JSObject();
        try {
            android.content.Context ctx = getContext();
            boolean preferSettings = Boolean.TRUE.equals(call.getBoolean("preferSettings", false));
            if (ctx == null) {
                res.put("granted", false);
                res.put("opened", false);
                call.resolve(res);
                return;
            }
            boolean fine = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                boolean bg = androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                res.put("fine", fine);
                res.put("background", bg);
                res.put("granted", fine && bg);
                final android.app.Activity act = getActivity();
                if (!fine) {
                    if (preferSettings || bgLocPromptAttempts >= 2) {
                        Intent appDetails = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        appDetails.setData(Uri.parse("package:" + ctx.getPackageName()));
                        launchSettingsIntentSafe(appDetails, null, null);
                        res.put("opened", true);
                        res.put("mode", "app_details");
                    } else if (act != null) {
                        bgLocPromptAttempts++;
                        act.runOnUiThread(() -> {
                            try {
                                androidx.core.app.ActivityCompat.requestPermissions(
                                    act,
                                    new String[]{
                                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                                        android.Manifest.permission.ACCESS_COARSE_LOCATION
                                    },
                                    44801
                                );
                            } catch (Throwable ignored) {}
                        });
                        res.put("opened", true);
                        res.put("mode", "fine_dialog");
                    }
                } else if (!bg) {
                    // Android 11+ ignoriert wiederholtes requestPermissions(ACCESS_BACKGROUND_LOCATION) stillschweigend -> direkt App-Info öffnen!
                    if (preferSettings || bgLocPromptAttempts >= 1) {
                        Intent appDetails = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        appDetails.setData(Uri.parse("package:" + ctx.getPackageName()));
                        launchSettingsIntentSafe(appDetails, null, null);
                        res.put("opened", true);
                        res.put("mode", "app_details");
                    } else if (act != null) {
                        bgLocPromptAttempts++;
                        act.runOnUiThread(() -> {
                            try {
                                androidx.core.app.ActivityCompat.requestPermissions(
                                    act,
                                    new String[]{ android.Manifest.permission.ACCESS_BACKGROUND_LOCATION },
                                    44802
                                );
                            } catch (Throwable ignored) {}
                        });
                        res.put("opened", true);
                        res.put("mode", "bg_dialog");
                    }
                } else {
                    res.put("opened", false);
                    res.put("mode", "already_ok");
                }
            } else {
                res.put("fine", fine);
                res.put("background", fine);
                res.put("granted", fine);
                res.put("opened", false);
                res.put("mode", "already_ok");
            }
            call.resolve(res);
        } catch (Exception e) {
            res.put("granted", false);
            res.put("opened", false);
            call.resolve(res);
        }
    }

    @PluginMethod
    public void getAlwaysLocationStatus(PluginCall call) {
        JSObject res = new JSObject();
        try {
            android.content.Context ctx = getContext();
            if (ctx == null) {
                res.put("fine", false);
                res.put("background", false);
                res.put("granted", false);
                res.put("batteryOptIgnored", false);
                call.resolve(res);
                return;
            }
            boolean fine = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean bg = fine;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                bg = androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            }
            boolean batOk = true;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(android.content.Context.POWER_SERVICE);
                batOk = (pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName()));
            }
            res.put("fine", fine);
            res.put("background", bg);
            res.put("granted", fine && bg);
            res.put("batteryOptIgnored", batOk);
            call.resolve(res);
        } catch (Exception e) {
            res.put("fine", false);
            res.put("background", false);
            res.put("granted", false);
            res.put("batteryOptIgnored", false);
            call.resolve(res);
        }
    }


    // =========================================================================
    // NATIVER ANDROID LOGIN-SPEICHER (SHAREDPREFERENCES – ÜBERLEBT UPDATES & WEBVIEW-RESETS)
    // =========================================================================
    private static final String AUTH_PREFS_NAME = "red_railtime_native_auth_v1";

    @PluginMethod
    public void saveNativeAuthSession(PluginCall call) {
        try {
            Context ctx = getContext();
            if (ctx == null) { call.resolve(new JSObject().put("saved", false)); return; }
            SharedPreferences sp = ctx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = sp.edit();
            String id = call.getString("id", "");
            if (id != null && !id.trim().isEmpty()) {
                ed.putString("session_id", id.trim());
                ed.putString("session_name", call.getString("name", ""));
                ed.putString("session_email", call.getString("email", ""));
                ed.putString("session_role", call.getString("role", "employee"));
            }
            String csUrl = call.getString("cloudUrl", null);
            if (csUrl != null && !csUrl.trim().isEmpty()) {
                ed.putString("cloud_url", csUrl.trim());
                ed.putString("cloud_secret", call.getString("cloudSecret", ""));
                ed.putBoolean("cloud_enabled", call.getBoolean("cloudEnabled", true));
            }
            ed.apply();
            call.resolve(new JSObject().put("saved", true));
        } catch (Exception e) {
            call.resolve(new JSObject().put("saved", false));
        }
    }

    @PluginMethod
    public void loadNativeAuthSession(PluginCall call) {
        JSObject res = new JSObject();
        try {
            Context ctx = getContext();
            if (ctx == null) { call.resolve(res); return; }
            SharedPreferences sp = ctx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
            String id = sp.getString("session_id", "");
            if (id != null && !id.isEmpty()) {
                res.put("id", id);
                res.put("name", sp.getString("session_name", ""));
                res.put("email", sp.getString("session_email", ""));
                res.put("role", sp.getString("session_role", "employee"));
            }
            String csUrl = sp.getString("cloud_url", "");
            if (csUrl != null && !csUrl.isEmpty()) {
                res.put("cloudUrl", csUrl);
                res.put("cloudSecret", sp.getString("cloud_secret", ""));
                res.put("cloudEnabled", sp.getBoolean("cloud_enabled", true));
            }
            call.resolve(res);
        } catch (Exception e) {
            call.resolve(res);
        }
    }

    @PluginMethod
    public void clearNativeAuthSession(PluginCall call) {
        try {
            Context ctx = getContext();
            if (ctx != null) {
                SharedPreferences sp = ctx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
                sp.edit().remove("session_id").remove("session_name").remove("session_email").remove("session_role").apply();
            }
            call.resolve(new JSObject().put("cleared", true));
        } catch (Exception e) {
            call.resolve(new JSObject().put("cleared", false));
        }
    }

    // =========================================================================
    // PERMANENTER HINTERGRUND-STANDORTDIENST (FOREGROUND SERVICE + STATUSLEISTE)
    // =========================================================================
    private static volatile BgLocationService activeBgService = null;
    private static final java.util.List<JSObject> bgLocationBuffer = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private static final int MAX_BG_BUFFER = 600;
    private static volatile boolean bgServiceRunning = false;
    private static volatile String lastKnownStatusText = "Standort wird permanent erfasst";
    private static volatile long lastJsBridgeDispatchMs = 0L;
    private static volatile double lastJsDispatchLat = Double.NaN;
    private static volatile double lastJsDispatchLng = Double.NaN;
    private static final java.util.concurrent.ExecutorService bgWakeupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();

    public static void dispatchBgLocationFix(double lat, double lng, float acc, float speed, long ts, String provider) {
        long nowMs = System.currentTimeMillis();
        double moved = (!Double.isNaN(lastJsDispatchLat) && !Double.isNaN(lastJsDispatchLng))
            ? bgHaversineMeters(lastJsDispatchLat, lastJsDispatchLng, lat, lng)
            : 99999.0;
        if ((nowMs - lastJsBridgeDispatchMs) < 3000L && moved < 25.0) {
            return;
        }
        lastJsBridgeDispatchMs = nowMs;
        lastJsDispatchLat = lat;
        lastJsDispatchLng = lng;

        JSObject obj = new JSObject();
        obj.put("lat", lat);
        obj.put("lng", lng);
        obj.put("accuracy", acc);
        obj.put("speed", speed);
        obj.put("timestamp", ts);
        obj.put("provider", provider != null ? provider : "gps");

        synchronized (bgLocationBuffer) {
            bgLocationBuffer.add(obj);
            while (bgLocationBuffer.size() > MAX_BG_BUFFER) {
                bgLocationBuffer.remove(0);
            }
        }
        GoogleDocScannerPlugin inst = activeInstance;
        if (inst != null) {
            try {
                inst.notifyListeners("bgLocationFix", obj);
            } catch (Throwable ignored) {}
        }
    }

    private boolean hasLocationPermission(Context ctx) {
        if (ctx == null) return false;
        boolean fine = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        boolean coarse = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        return fine || coarse;
    }

    private boolean hasNotificationPermission(Context ctx) {
        if (ctx == null) return true;
        if (Build.VERSION.SDK_INT >= 33) {
            return androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, "android.permission.POST_NOTIFICATIONS"
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestMissingRuntimePermissions(Context ctx) {
        Activity act = getActivity();
        if (ctx == null || act == null) return;
        java.util.List<String> req = new java.util.ArrayList<>();
        if (!hasLocationPermission(ctx)) {
            req.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
            req.add(android.Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission(ctx)) {
            req.add("android.permission.POST_NOTIFICATIONS");
        }
        if (!req.isEmpty()) {
            final String[] permsArr = req.toArray(new String[0]);
            try {
                act.runOnUiThread(() -> {
                    try {
                        if (!act.isFinishing()) {
                            androidx.core.app.ActivityCompat.requestPermissions(act, permsArr, 44805);
                        }
                    } catch (Throwable ignored) {}
                });
            } catch (Throwable ignored) {}
        }
    }

    @PluginMethod
    public void requestLocationAndNotificationPermissions(PluginCall call) {
        Context ctx = getContext();
        requestMissingRuntimePermissions(ctx);
        JSObject res = new JSObject();
        res.put("location", hasLocationPermission(ctx));
        res.put("notifications", hasNotificationPermission(ctx));
        call.resolve(res);
    }

    @PluginMethod
    public void startBackgroundLocation(PluginCall call) {
        activeInstance = this;
        Context ctx = getContext();
        int intervalSec = call.getInt("intervalSec", 30);
        if (intervalSec < 5) intervalSec = 5;
        if (intervalSec > 300) intervalSec = 300;
        try {
            ctx.getApplicationContext()
                .getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean("user_exited_cleanly", false)
                .putBoolean("standby_disabled_by_admin", false)
                .commit();
        } catch (Exception ignored) {}
        String initialLabel = call.getString("label", "");
        if (initialLabel != null && !initialLabel.trim().isEmpty()) {
            lastKnownStatusText = initialLabel.trim();
        }
        String cRoot = call.getString("cloudBaseRoot", null);
        String cSecret = call.getString("cloudSecret", null);
        String cEmpId = call.getString("empId", null);
        String cEmpName = call.getString("empName", null);
        if (cRoot != null || cEmpId != null) {
            saveBgCloudConfig(ctx, cRoot, cSecret, cEmpId, cEmpName);
        }

        boolean hasLoc = hasLocationPermission(ctx);
        boolean hasNotif = hasNotificationPermission(ctx);
        if (!hasLoc || !hasNotif) {
            requestMissingRuntimePermissions(ctx);
        }
        if (!hasLoc) {
            JSObject res = new JSObject();
            res.put("started", false);
            res.put("running", false);
            res.put("needsPermission", true);
            res.put("location", false);
            res.put("notifications", hasNotif);
            call.resolve(res);
            return;
        }

        try {
            Intent svc = new Intent(ctx, BgLocationService.class);
            svc.putExtra("intervalSec", intervalSec);
            svc.putExtra("label", lastKnownStatusText);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
            JSObject res = new JSObject();
            res.put("started", true);
            res.put("running", true);
            res.put("needsPermission", !hasNotif);
            res.put("location", true);
            res.put("notifications", hasNotif);
            call.resolve(res);
        } catch (Throwable e) {
            // Absturzschutz (Android 14/15 ForegroundServiceStartNotAllowedException): Doze-Wecker als Fallback planen
            scheduleBgDozeAlarm(ctx, Math.max(35000L, intervalSec * 1000L));
            JSObject res = new JSObject();
            res.put("started", false);
            res.put("running", false);
            res.put("location", hasLoc);
            res.put("notifications", hasNotif);
            res.put("error", e.getMessage());
            call.resolve(res);
        }
    }

    @PluginMethod
    public void updateBackgroundLocationNotification(PluginCall call) {
        String text = call.getString("text", "");
        if (text != null && !text.trim().isEmpty()) {
            lastKnownStatusText = text.trim();
            BgLocationService svc = activeBgService;
            if (svc != null) {
                svc.updateNotificationText(lastKnownStatusText);
            }
        }
        JSObject res = new JSObject();
        res.put("updated", true);
        call.resolve(res);
    }

    private static final String BG_GPS_QUEUE_PREFS = "red_railtime_bg_gps_queue_v1";
    private static final String BG_GPS_QUEUE_KEY = "fixes_json";
    private static final String BG_CLOUD_PREFS = "red_railtime_bg_gps_cloud_v1";
    private static final String DEFAULT_FIREBASE_ROOT = "https://red-rail-time-default-rtdb.europe-west1.firebasedatabase.app";
    private static final Object BG_QUEUE_LOCK = new Object();
    private static final java.util.concurrent.ExecutorService bgCloudExecutor = java.util.concurrent.Executors.newFixedThreadPool(2);
    private static final java.util.concurrent.ExecutorService bgPingCheckExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.ExecutorService bgQueueExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static volatile long bgCloudLastPushTs = 0L;
    private static volatile long bgCloudLastAttemptTs = 0L;
    private static volatile double bgCloudLastLat = Double.NaN;
    private static volatile double bgCloudLastLng = Double.NaN;
    private static volatile float bgCloudLastSpeedKmh = -1f;
    private static volatile long bgLastHandledPingTs = 0L;
    private static volatile long bgLastHandledShiftAlertTs = 0L;
    private static final Object SHIFT_ALERT_LOCK = new Object();
    private static final String SHIFT_ALERT_CHANNEL_ID = "red_railtime_shift_alerts_v1";
    private static final int SHIFT_ALERT_NOTIF_ID_BASE = 44950;
    private static volatile int bgCloudLastHttpCode = 0;
    private static volatile long bgCloudLastOkTs = 0L;

    private static final String ACTION_FUSED_BG_LOCATION = "de.ricklefs.railtime.ACTION_FUSED_BG_LOCATION";
    private static final int BG_FUSED_PI_REQ_CODE = 49118;

    private static void saveBgCloudConfig(Context ctx, String cloudBaseRoot, String cloudSecret, String empId, String empName) {
        if (ctx == null) return;
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = sp.edit();
            if (cloudBaseRoot != null && !cloudBaseRoot.trim().isEmpty()) ed.putString("cloud_base_root", cloudBaseRoot.trim());
            if (cloudSecret != null) ed.putString("cloud_secret", cloudSecret.trim());
            if (empId != null && !empId.trim().isEmpty()) {
                ed.putString("emp_id", empId.trim());
                ed.putBoolean("user_exited_cleanly", false);
            }
            if (empName != null && !empName.trim().isEmpty()) ed.putString("emp_name", empName.trim());
            ed.commit();
        } catch (Throwable ignored) {}
    }

    private static android.app.PendingIntent buildFusedBgPendingIntent(Context ctx, boolean noCreate) {
        Context appCtx = ctx.getApplicationContext();
        Intent intent = new Intent(appCtx, BgWakeupReceiver.class);
        intent.setAction(ACTION_FUSED_BG_LOCATION);
        int flags = noCreate ? android.app.PendingIntent.FLAG_NO_CREATE : android.app.PendingIntent.FLAG_UPDATE_CURRENT;
        // FusedLocationProviderClient.requestLocationUpdates(..., PendingIntent) benötigt FLAG_MUTABLE ab Android 12!
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= android.app.PendingIntent.FLAG_MUTABLE;
        }
        return android.app.PendingIntent.getBroadcast(appCtx, BG_FUSED_PI_REQ_CODE, intent, flags);
    }

    private static void registerFusedPendingIntentUpdates(Context ctx, long intervalMs) {
        if (ctx == null) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            boolean hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                appCtx, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                appCtx, android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!hasFine && !hasCoarse) return;
            long iv = Math.max(15000L, Math.min(300000L, intervalMs));
            com.google.android.gms.location.FusedLocationProviderClient client =
                com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(appCtx);
            com.google.android.gms.location.LocationRequest req =
                new com.google.android.gms.location.LocationRequest.Builder(
                    hasFine ? com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY
                            : com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                    iv
                )
                .setMinUpdateIntervalMillis(Math.max(10000L, iv / 2L))
                .setMaxUpdateDelayMillis(iv)
                .setWaitForAccurateLocation(false)
                .build();
            android.app.PendingIntent pi = buildFusedBgPendingIntent(appCtx, false);
            if (pi != null) {
                client.requestLocationUpdates(req, pi);
            }
        } catch (Throwable ignored) {}
    }

    private static void unregisterFusedPendingIntentUpdates(Context ctx) {
        if (ctx == null) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            android.app.PendingIntent pi = buildFusedBgPendingIntent(appCtx, true);
            if (pi != null) {
                com.google.android.gms.location.LocationServices
                    .getFusedLocationProviderClient(appCtx)
                    .removeLocationUpdates(pi);
                pi.cancel();
            }
        } catch (Throwable ignored) {}
    }

    private static android.location.Location fetchFreshFusedLocationSync(Context ctx, long timeoutMs) {
        if (ctx == null) return null;
        try {
            Context appCtx = ctx.getApplicationContext();
            boolean hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                appCtx, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                appCtx, android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!hasFine && !hasCoarse) return null;
            com.google.android.gms.location.FusedLocationProviderClient client =
                com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(appCtx);
            com.google.android.gms.location.CurrentLocationRequest clr =
                new com.google.android.gms.location.CurrentLocationRequest.Builder()
                    .setPriority(hasFine ? com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY
                                         : com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                    .setMaxUpdateAgeMillis(30000L)
                    .setDurationMillis(Math.max(3000L, timeoutMs))
                    .build();
            com.google.android.gms.tasks.CancellationTokenSource cts = new com.google.android.gms.tasks.CancellationTokenSource();
            try {
                android.location.Location loc = Tasks.await(
                    client.getCurrentLocation(clr, cts.getToken()),
                    Math.max(3500L, timeoutMs + 500L),
                    java.util.concurrent.TimeUnit.MILLISECONDS
                );
                if (loc != null) return loc;
            } catch (Throwable ignored) {
                try { cts.cancel(); } catch (Throwable ignored2) {}
            }
            try {
                return Tasks.await(client.getLastLocation(), 2500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return null;
    }

    @PluginMethod
    public void configureBackgroundLocationCloud(PluginCall call) {
        Context ctx = getContext();
        String baseRoot = call.getString("cloudBaseRoot", null);
        String secret = call.getString("cloudSecret", null);
        String empId = call.getString("empId", null);
        String empName = call.getString("empName", null);
        saveBgCloudConfig(ctx, baseRoot, secret, empId, empName);
        JSObject res = new JSObject();
        res.put("saved", true);
        call.resolve(res);
    }

    @PluginMethod
    public void getBackgroundCloudPushStatus(PluginCall call) {
        JSObject res = new JSObject();
        res.put("running", bgServiceRunning);
        res.put("lastHttpCode", bgCloudLastHttpCode);
        res.put("lastOkTs", bgCloudLastOkTs);
        res.put("lastPushTs", bgCloudLastPushTs);
        call.resolve(res);
    }

    private static double bgHaversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
            * Math.sin(dLng / 2.0) * Math.sin(dLng / 2.0);
        return r * 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
    }

    private static void pushNativeStandbyLocationToCloud(Context ctx, double lat, double lng, float acc, float speedMps, long ts, String provider, boolean forceHeartbeat) {
        pushNativeStandbyLocationToCloud(ctx, lat, lng, acc, speedMps, ts, provider, forceHeartbeat, false, 0L);
    }

    private static void pushNativeStandbyLocationToCloud(Context ctx, double lat, double lng, float acc, float speedMps, long ts, String provider, boolean forceHeartbeat, boolean forceImmediate, long pingAckTs) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext();
        final float speedKmh = (speedMps >= 0f && !Float.isNaN(speedMps)) ? Math.round(speedMps * 3.6f) : 0f;
        final long nowMs = System.currentTimeMillis();
        final long elapsed = nowMs - bgCloudLastPushTs;
        final double movedM = (!Double.isNaN(bgCloudLastLat) && !Double.isNaN(bgCloudLastLng))
            ? bgHaversineMeters(bgCloudLastLat, bgCloudLastLng, lat, lng)
            : 99999.0;
        final boolean speedJump = (bgCloudLastSpeedKmh >= 0f) && (Math.abs(speedKmh - bgCloudLastSpeedKmh) >= 18f);

        // Akkuschonend drosseln, aber echte Bewegung (>= 35m) oder nach Funkloch niemals blockieren!
        final long sinceAttempt = nowMs - bgCloudLastAttemptTs;
        final boolean significantMove = movedM >= 35.0;
        if (!forceImmediate) {
            if (sinceAttempt < (significantMove ? 4000L : 8000L)) return;
            if (bgCloudLastOkTs > 0L && bgCloudLastOkTs >= bgCloudLastPushTs) {
                if (!forceHeartbeat && elapsed < 12000L && !significantMove && !speedJump) return;
                if (forceHeartbeat && elapsed < 20000L) return;
            }
        }
        bgCloudLastAttemptTs = nowMs;

        bgCloudExecutor.execute(() -> {
            android.os.PowerManager.WakeLock pushWl = null;
            try {
                android.os.PowerManager pmPush = (android.os.PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                if (pmPush != null) {
                    pushWl = pmPush.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "REDRailTime::CloudPush");
                    pushWl.setReferenceCounted(false);
                    pushWl.acquire(15000L);
                }
            } catch (Exception ignored) {}
            try {
                SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                String baseRoot = sp.getString("cloud_base_root", "");
                String secret = sp.getString("cloud_secret", "");
                String empId = sp.getString("emp_id", "");
                String empName = sp.getString("emp_name", "");

                SharedPreferences authSp = appCtx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
                if (baseRoot == null || baseRoot.trim().isEmpty()) {
                    String csUrl = authSp.getString("cloud_url", "");
                    if (csUrl != null && (csUrl.contains("firebaseio.com") || csUrl.contains("firebasedatabase.app"))) {
                        String clean = csUrl.split("\\?")[0].replaceAll("/+$", "");
                        baseRoot = clean.endsWith(".json") ? clean.substring(0, clean.lastIndexOf('/')) : clean;
                        if (secret == null || secret.isEmpty()) secret = authSp.getString("cloud_secret", "");
                    }
                }
                if (empId == null || empId.trim().isEmpty()) {
                    empId = authSp.getString("session_id", "");
                }
                if (empName == null || empName.trim().isEmpty()) {
                    empName = authSp.getString("session_name", "");
                }
                if (baseRoot == null || baseRoot.trim().isEmpty()) {
                    baseRoot = DEFAULT_FIREBASE_ROOT;
                }
                if (empId == null || empId.trim().isEmpty()) return;
                String cleanRoot = baseRoot.trim().replaceAll("/+$", "");
                if (!cleanRoot.contains("firebaseio.com") && !cleanRoot.contains("firebasedatabase.app")) return;

                String encEmp = java.net.URLEncoder.encode(empId.trim(), "UTF-8");
                String authSuffix = (secret != null && !secret.trim().isEmpty())
                    ? ("?auth=" + java.net.URLEncoder.encode(secret.trim(), "UTF-8"))
                    : "";

                org.json.JSONObject livePos = new org.json.JSONObject();
                livePos.put("lat", Math.round(lat * 100000.0) / 100000.0);
                livePos.put("lng", Math.round(lng * 100000.0) / 100000.0);
                livePos.put("accuracy", Math.round(acc));
                livePos.put("speedKmh", Math.round(speedKmh));
                livePos.put("provider", provider != null ? provider : "gps");
                livePos.put("standby", true);
                livePos.put("ts", ts > 0 ? ts : nowMs);

                org.json.JSONObject diag = new org.json.JSONObject();
                try {
                    boolean dFine = androidx.core.content.ContextCompat.checkSelfPermission(
                        appCtx, android.Manifest.permission.ACCESS_FINE_LOCATION
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    boolean dBg = dFine;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        dBg = androidx.core.content.ContextCompat.checkSelfPermission(
                            appCtx, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    }
                    boolean dBat = true;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        android.os.PowerManager pmD = (android.os.PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                        dBat = (pmD != null && pmD.isIgnoringBatteryOptimizations(appCtx.getPackageName()));
                    }
                    diag.put("permFine", dFine);
                    diag.put("permBg", dBg);
                    diag.put("batOk", dBat);
                    diag.put("bgSvc", bgServiceRunning);
                    diag.put("ver", "2.58.45");
                } catch (Exception ignored) {}

                org.json.JSONObject patchBody = new org.json.JSONObject();
                patchBody.put("employeeId", empId.trim());
                if (empName != null && !empName.trim().isEmpty()) patchBody.put("employeeName", empName.trim());
                patchBody.put("livePos", livePos);
                patchBody.put("lastBgPushAt", nowMs);
                patchBody.put("deviceDiag", diag);
                if (pingAckTs > 0L) {
                    patchBody.put("locPingAck", pingAckTs);
                }

                // Primär: Firebase PATCH via X-HTTP-Method-Override (überschreibt NUR livePos/Meta, niemals active oder shift!)
                String patchUrl = cleanRoot + "/red_railtime_live/" + encEmp + ".json" + authSuffix;
                int code = sendNativeJsonRequest(patchUrl, "POST", "PATCH", patchBody.toString());
                if (code < 200 || code >= 300) {
                    // Fallback: Direktes PUT nur auf /livePos.json
                    String putUrl = cleanRoot + "/red_railtime_live/" + encEmp + "/livePos.json" + authSuffix;
                    code = sendNativeJsonRequest(putUrl, "PUT", null, livePos.toString());
                }
                bgCloudLastHttpCode = code;
                if (code >= 200 && code < 300) {
                    long okNow = System.currentTimeMillis();
                    bgCloudLastOkTs = okNow;
                    bgCloudLastPushTs = okNow;
                    bgCloudLastLat = lat;
                    bgCloudLastLng = lng;
                    bgCloudLastSpeedKmh = speedKmh;
                }
            } catch (Throwable ignored) {
            } finally {
                try { if (pushWl != null && pushWl.isHeld()) pushWl.release(); } catch (Throwable ignored) {}
            }
        });
    }

    private static int sendNativeJsonRequest(String urlStr, String httpMethod, String methodOverride, String jsonPayload) {
        int code = sendNativeJsonRequestOnce(urlStr, httpMethod, methodOverride, jsonPayload);
        if (code < 0) {
            // Nach Pixel/Android-Doze braucht Mobilfunk oft 1-2 Sek. zum Aufwachen -> 1 sauberer Retry
            try { Thread.sleep(1500L); } catch (InterruptedException ignored) {}
            code = sendNativeJsonRequestOnce(urlStr, httpMethod, methodOverride, jsonPayload);
        }
        return code;
    }

    private static int sendNativeJsonRequestOnce(String urlStr, String httpMethod, String methodOverride, String jsonPayload) {
        java.net.HttpURLConnection conn = null;
        try {
            java.net.URL url = new java.net.URL(urlStr);
            conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(12000);
            conn.setRequestMethod(httpMethod);
            if (methodOverride != null && !methodOverride.isEmpty()) {
                conn.setRequestProperty("X-HTTP-Method-Override", methodOverride);
            }
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setDoOutput(true);
            byte[] bytes = jsonPayload.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (java.io.OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            return conn.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static String sendNativeGetRequest(String urlStr) {
        java.net.HttpURLConnection conn = null;
        try {
            java.net.URL url = new java.net.URL(urlStr);
            conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (java.io.InputStream is = conn.getInputStream();
                 java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[512];
                int n;
                while ((n = is.read(buf)) > 0) {
                    baos.write(buf, 0, n);
                    if (baos.size() > 2048) break;
                }
                return baos.toString("UTF-8").trim();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static void checkChefLocationPingInStandby(Context ctx, BgLocationService svc) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext();
        bgPingCheckExecutor.execute(() -> {
            try {
                SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                String baseRoot = sp.getString("cloud_base_root", "");
                String secret = sp.getString("cloud_secret", "");
                String empId = sp.getString("emp_id", "");
                SharedPreferences authSp = appCtx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
                if (baseRoot == null || baseRoot.trim().isEmpty()) {
                    String csUrl = authSp.getString("cloud_url", "");
                    if (csUrl != null && (csUrl.contains("firebaseio.com") || csUrl.contains("firebasedatabase.app"))) {
                        String clean = csUrl.split("\\?")[0].replaceAll("/+$", "");
                        baseRoot = clean.endsWith(".json") ? clean.substring(0, clean.lastIndexOf('/')) : clean;
                        if (secret == null || secret.isEmpty()) secret = authSp.getString("cloud_secret", "");
                    }
                }
                if (empId == null || empId.trim().isEmpty()) {
                    empId = authSp.getString("session_id", "");
                }
                if (baseRoot == null || baseRoot.trim().isEmpty()) {
                    baseRoot = DEFAULT_FIREBASE_ROOT;
                }
                if (empId == null || empId.trim().isEmpty()) return;
                String cleanRoot = baseRoot.trim().replaceAll("/+$", "");
                if (!cleanRoot.contains("firebaseio.com") && !cleanRoot.contains("firebasedatabase.app")) return;

                String encEmp = java.net.URLEncoder.encode(empId.trim(), "UTF-8");
                String authSuffix = (secret != null && !secret.trim().isEmpty())
                    ? ("?auth=" + java.net.URLEncoder.encode(secret.trim(), "UTF-8"))
                    : "";
                String pingUrl = cleanRoot + "/red_railtime_live/" + encEmp + "/locPingReq.json" + authSuffix;
                String raw = sendNativeGetRequest(pingUrl);
                if (raw == null || raw.isEmpty() || "null".equals(raw)) return;
                long pingTs = 0L;
                try {
                    pingTs = Long.parseLong(raw.replaceAll("[^0-9]", ""));
                } catch (Exception ignored) {}
                if (pingTs <= 0L || pingTs <= bgLastHandledPingTs) return;
                // Nur aktuelle Pings der letzten 10 Minuten bedienen
                if (System.currentTimeMillis() - pingTs > 10L * 60L * 1000L) {
                    bgLastHandledPingTs = pingTs;
                    return;
                }
                bgLastHandledPingTs = pingTs;
                if (svc != null) {
                    svc.respondToChefLocationPing(pingTs);
                } else {
                    try {
                        final long ackTs = pingTs;
                        android.location.LocationManager lm = (android.location.LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
                        if (lm != null) {
                            if (Build.VERSION.SDK_INT >= 30) {
                                String prov = (Build.VERSION.SDK_INT >= 31 && lm.hasProvider(android.location.LocationManager.FUSED_PROVIDER))
                                    ? android.location.LocationManager.FUSED_PROVIDER
                                    : (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                                        ? android.location.LocationManager.GPS_PROVIDER
                                        : android.location.LocationManager.NETWORK_PROVIDER);
                                try {
                                    lm.getCurrentLocation(prov, null, androidx.core.content.ContextCompat.getMainExecutor(appCtx), loc -> {
                                        if (loc != null) {
                                            long fixT = System.currentTimeMillis();
                                            pushNativeStandbyLocationToCloud(appCtx, loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, fixT, "native_doze_ping", false, true, ackTs);
                                            enqueueNativeBgFix(appCtx, loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, fixT, "native_doze_ping");
                                        }
                                    });
                                } catch (Exception ignored2) {}
                            }
                            android.location.Location bestPing = null;
                            for (String p : new String[]{android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER}) {
                                try {
                                    android.location.Location c = lm.getLastKnownLocation(p);
                                    if (c != null && (bestPing == null || c.getTime() > bestPing.getTime())) bestPing = c;
                                } catch (Exception ignored2) {}
                            }
                            if (bestPing != null) {
                                long fixT = System.currentTimeMillis();
                                pushNativeStandbyLocationToCloud(appCtx, bestPing.getLatitude(), bestPing.getLongitude(), bestPing.getAccuracy(), bestPing.hasSpeed() ? bestPing.getSpeed() : 0f, fixT, "last_doze_ping", false, true, ackTs);
                                enqueueNativeBgFix(appCtx, bestPing.getLatitude(), bestPing.getLongitude(), bestPing.getAccuracy(), bestPing.hasSpeed() ? bestPing.getSpeed() : 0f, fixT, "last_doze_ping");
                            }
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        });
    }

    private static void ensureShiftAlertChannel(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                SHIFT_ALERT_CHANNEL_ID,
                "RED RailTime Schicht-Zuweisungen",
                android.app.NotificationManager.IMPORTANCE_HIGH
            );
            ch.setDescription("Sofortige Pop-up- und Sperrbildschirm-Benachrichtigungen bei neu zugewiesenen Schichten");
            ch.enableVibration(true);
            ch.setVibrationPattern(new long[]{0L, 260L, 140L, 260L});
            ch.enableLights(true);
            ch.setShowBadge(true);
            ch.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
            try {
                android.net.Uri soundUri = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION);
                android.media.AudioAttributes aa = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                ch.setSound(soundUri, aa);
            } catch (Exception ignored) {}
            nm.createNotificationChannel(ch);
        } catch (Exception ignored) {}
    }

    private static void showNativeShiftAlertNotification(Context ctx, String title, String body) {
        if (ctx == null) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            if (Build.VERSION.SDK_INT >= 33) {
                if (androidx.core.content.ContextCompat.checkSelfPermission(appCtx, android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    return;
                }
            }
            ensureShiftAlertChannel(appCtx);
            Intent openIntent = new Intent(appCtx, MainActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
            int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? (android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE)
                : android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(appCtx, 44951, openIntent, piFlags);

            String safeTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : "Neue Schicht zugewiesen";
            String safeBody = (body != null && !body.trim().isEmpty()) ? body.trim() : "Dir wurde eine neue Schicht in RED RailTime zugewiesen.";

            android.app.Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new android.app.Notification.Builder(appCtx, SHIFT_ALERT_CHANNEL_ID)
                : new android.app.Notification.Builder(appCtx);
            b.setContentTitle(safeTitle)
                .setContentText(safeBody)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(safeBody))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setCategory(android.app.Notification.CATEGORY_MESSAGE)
                .setVisibility(android.app.Notification.VISIBILITY_PUBLIC)
                .setContentIntent(pi);
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                b.setPriority(android.app.Notification.PRIORITY_HIGH);
                b.setDefaults(android.app.Notification.DEFAULT_ALL);
                b.setVibrate(new long[]{0L, 260L, 140L, 260L});
            }
            android.app.NotificationManager nm = (android.app.NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                int nid = SHIFT_ALERT_NOTIF_ID_BASE + (int) ((System.currentTimeMillis() / 1000L) % 40);
                nm.notify(nid, b.build());
            }
        } catch (Exception ignored) {}
    }

    private static void handleIncomingShiftAlertJson(Context appCtx, org.json.JSONObject obj) {
        if (appCtx == null || obj == null) return;
        synchronized (SHIFT_ALERT_LOCK) {
            try {
                SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                long alertTs = obj.optLong("ts", 0L);
                long savedTs = Math.max(bgLastHandledShiftAlertTs, sp.getLong("last_shift_alert_ts", 0L));
                if (alertTs <= 0L || alertTs <= savedTs) return;
                // Nur Benachrichtigungen der letzten 48 Stunden anzeigen
                if (System.currentTimeMillis() - alertTs > 48L * 60L * 60L * 1000L) {
                    bgLastHandledShiftAlertTs = alertTs;
                    sp.edit().putLong("last_shift_alert_ts", alertTs).apply();
                    return;
                }
                bgLastHandledShiftAlertTs = alertTs;
                sp.edit().putLong("last_shift_alert_ts", alertTs).commit();
                String title = obj.optString("title", "Neue Schicht zugewiesen");
                String body = obj.optString("body", "Dir wurde eine neue Schicht zugewiesen.");
                showNativeShiftAlertNotification(appCtx, title, body);
            } catch (Exception ignored) {}
        }
    }

    private static void checkChefShiftAlertInStandby(Context ctx) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext();
        bgPingCheckExecutor.execute(() -> {
            try {
                SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                String baseRoot = sp.getString("cloud_base_root", "");
                String secret = sp.getString("cloud_secret", "");
                String empId = sp.getString("emp_id", "");
                SharedPreferences authSp = appCtx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
                if (baseRoot == null || baseRoot.trim().isEmpty()) {
                    String csUrl = authSp.getString("cloud_url", "");
                    if (csUrl != null && (csUrl.contains("firebaseio.com") || csUrl.contains("firebasedatabase.app"))) {
                        String clean = csUrl.split("\\?")[0].replaceAll("/+$", "");
                        baseRoot = clean.endsWith(".json") ? clean.substring(0, clean.lastIndexOf('/')) : clean;
                        if (secret == null || secret.isEmpty()) secret = authSp.getString("cloud_secret", "");
                    }
                }
                if (empId == null || empId.trim().isEmpty()) {
                    empId = authSp.getString("session_id", "");
                }
                if (baseRoot == null || baseRoot.trim().isEmpty()) {
                    baseRoot = DEFAULT_FIREBASE_ROOT;
                }
                if (empId == null || empId.trim().isEmpty()) return;
                String cleanRoot = baseRoot.trim().replaceAll("/+$", "");
                if (!cleanRoot.contains("firebaseio.com") && !cleanRoot.contains("firebasedatabase.app")) return;

                String encEmp = java.net.URLEncoder.encode(empId.trim(), "UTF-8");
                String authSuffix = (secret != null && !secret.trim().isEmpty())
                    ? ("?auth=" + java.net.URLEncoder.encode(secret.trim(), "UTF-8"))
                    : "";
                String alertUrl = cleanRoot + "/red_railtime_live/" + encEmp + "/shiftAlert.json" + authSuffix;
                String raw = sendNativeGetRequest(alertUrl);
                if (raw == null || raw.isEmpty() || "null".equals(raw)) return;
                handleIncomingShiftAlertJson(appCtx, new org.json.JSONObject(raw));
            } catch (Exception ignored) {}
        });
    }

    @PluginMethod
    public void showShiftAssignedNotification(PluginCall call) {
        String title = call.getString("title", "Neue Schicht zugewiesen");
        String body = call.getString("body", "Dir wurde eine neue Schicht in RED RailTime zugewiesen.");
        showNativeShiftAlertNotification(getContext(), title, body);
        JSObject res = new JSObject();
        res.put("shown", true);
        call.resolve(res);
    }

    private static void enqueueNativeBgFix(Context ctx, final double lat, final double lng, final float acc, final float speed, final long ts, final String provider) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext();
        bgQueueExecutor.execute(() -> {
            synchronized (BG_QUEUE_LOCK) {
                try {
                    SharedPreferences sp = appCtx.getSharedPreferences(BG_GPS_QUEUE_PREFS, Context.MODE_PRIVATE);
                    String raw = sp.getString(BG_GPS_QUEUE_KEY, "[]");
                    org.json.JSONArray arr = new org.json.JSONArray(raw != null ? raw : "[]");
                    if (arr.length() > 0) {
                        org.json.JSONObject prev = arr.optJSONObject(arr.length() - 1);
                        if (prev != null) {
                            long prevTs = prev.optLong("timestamp", 0L);
                            if (ts > 0L && prevTs > 0L && Math.abs(ts - prevTs) < 4000L) {
                                double pLat = prev.optDouble("lat", 0);
                                double pLng = prev.optDouble("lng", 0);
                                if (bgHaversineMeters(pLat, pLng, lat, lng) < 12.0) return;
                            }
                        }
                    }
                    org.json.JSONObject obj = new org.json.JSONObject();
                    obj.put("lat", lat);
                    obj.put("lng", lng);
                    obj.put("accuracy", acc);
                    obj.put("speed", speed);
                    obj.put("timestamp", ts);
                    obj.put("provider", provider != null ? provider : "gps");
                    arr.put(obj);
                    // Bis zu 1.800 Standby-Punkte speichern (= 15 Stunden bei 30-Sek.-Intervall!)
                    if (arr.length() > 1800) {
                        org.json.JSONArray trimmed = new org.json.JSONArray();
                        for (int i = arr.length() - 1800; i < arr.length(); i++) {
                            trimmed.put(arr.get(i));
                        }
                        arr = trimmed;
                    }
                    sp.edit().putString(BG_GPS_QUEUE_KEY, arr.toString()).commit();
                } catch (Exception ignored) {}
            }
        });
    }

    @PluginMethod
    public void drainPendingBackgroundFixes(PluginCall call) {
        JSObject res = new JSObject();
        JSArray out = new JSArray();
        try {
            Context ctx = getContext();
            if (ctx != null) {
                synchronized (BG_QUEUE_LOCK) {
                    SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(BG_GPS_QUEUE_PREFS, Context.MODE_PRIVATE);
                    String raw = sp.getString(BG_GPS_QUEUE_KEY, "[]");
                    org.json.JSONArray arr = new org.json.JSONArray(raw != null ? raw : "[]");
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject o = arr.optJSONObject(i);
                        if (o != null) {
                            JSObject jo = new JSObject();
                            jo.put("lat", o.optDouble("lat", 0));
                            jo.put("lng", o.optDouble("lng", 0));
                            jo.put("accuracy", o.optDouble("accuracy", 50));
                            jo.put("speed", o.optDouble("speed", 0));
                            jo.put("timestamp", o.optLong("timestamp", System.currentTimeMillis()));
                            jo.put("provider", o.optString("provider", "gps"));
                            out.put(jo);
                        }
                    }
                    sp.edit().putString(BG_GPS_QUEUE_KEY, "[]").commit();
                    synchronized (bgLocationBuffer) { bgLocationBuffer.clear(); }
                }
            }
        } catch (Exception ignored) {}
        res.put("fixes", out);
        call.resolve(res);
    }

    @PluginMethod
    public void stopBackgroundLocation(PluginCall call) {
        Context ctx = getContext();
        boolean adminDisabled = false;
        try { adminDisabled = Boolean.TRUE.equals(call.getBoolean("adminDisabled", false)); } catch (Exception ignored) {}
        if (ctx != null && adminDisabled) {
            try {
                ctx.getApplicationContext()
                    .getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("standby_disabled_by_admin", true)
                    .commit();
            } catch (Exception ignored) {}
        }
        cancelBgDozeAlarm(ctx);
        unregisterFusedPendingIntentUpdates(ctx);
        try {
            if (ctx != null) ctx.stopService(new Intent(ctx, BgLocationService.class));
        } catch (Throwable ignored) {}
        bgServiceRunning = false;
        JSObject res = new JSObject();
        res.put("stopped", true);
        res.put("adminDisabled", adminDisabled);
        call.resolve(res);
    }

    @PluginMethod
    public void isBackgroundLocationRunning(PluginCall call) {
        activeInstance = this;
        JSObject res = new JSObject();
        res.put("running", bgServiceRunning);
        res.put("bufferedCount", bgLocationBuffer.size());
        call.resolve(res);
    }

    @PluginMethod
    public void getBufferedBackgroundLocations(PluginCall call) {
        activeInstance = this;
        boolean clear = call.getBoolean("clear", true);
        JSArray arr = new JSArray();
        synchronized (bgLocationBuffer) {
            for (JSObject item : bgLocationBuffer) {
                arr.put(item);
            }
            if (clear) bgLocationBuffer.clear();
        }
        JSObject res = new JSObject();
        res.put("fixes", arr);
        res.put("running", bgServiceRunning);
        call.resolve(res);
    }

    private static final String LIVE_BACKUP_PREFS = "red_railtime_live_backup_prefs";

    @PluginMethod
    public void saveNativeLiveShiftBackup(PluginCall call) {
        Context ctx = getContext();
        String empId = call.getString("empId", "");
        String shiftJson = call.getString("shiftJson", "");
        long ts = 0L;
        try {
            Double d = call.getDouble("ts");
            if (d != null) ts = d.longValue();
        } catch (Exception ignored) {}
        if (ts <= 0L) ts = System.currentTimeMillis();
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(LIVE_BACKUP_PREFS, Context.MODE_PRIVATE);
            sp.edit()
                .putString("emp_id", empId != null ? empId : "")
                .putString("shift_json", shiftJson != null ? shiftJson : "")
                .putLong("ts", ts)
                .commit();
        } catch (Exception ignored) {}
        JSObject res = new JSObject();
        res.put("saved", true);
        call.resolve(res);
    }

    @PluginMethod
    public void loadNativeLiveShiftBackup(PluginCall call) {
        Context ctx = getContext();
        JSObject res = new JSObject();
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(LIVE_BACKUP_PREFS, Context.MODE_PRIVATE);
            res.put("empId", sp.getString("emp_id", ""));
            res.put("shiftJson", sp.getString("shift_json", ""));
            res.put("ts", sp.getLong("ts", 0L));
        } catch (Exception e) {
            res.put("empId", "");
            res.put("shiftJson", "");
            res.put("ts", 0L);
        }
        call.resolve(res);
    }

    @PluginMethod
    public void clearNativeLiveShiftBackup(PluginCall call) {
        Context ctx = getContext();
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(LIVE_BACKUP_PREFS, Context.MODE_PRIVATE);
            sp.edit().clear().commit();
        } catch (Exception ignored) {}
        JSObject res = new JSObject();
        res.put("cleared", true);
        call.resolve(res);
    }

    @PluginMethod
    public void exitAppCleanly(PluginCall call) {
        Context ctx = getContext();
        try {
            ctx.getApplicationContext()
                .getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean("user_exited_cleanly", true)
                .commit();
        } catch (Exception ignored) {}
        cancelBgDozeAlarm(ctx);
        unregisterFusedPendingIntentUpdates(ctx);
        bgServiceRunning = false;
        try {
            ctx.stopService(new Intent(ctx, BgLocationService.class));
        } catch (Exception ignored) {}
        JSObject res = new JSObject();
        res.put("exiting", true);
        call.resolve(res);

        final Activity act = getActivity();
        if (act != null) {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        act.finishAndRemoveTask();
                    } else {
                        act.finishAffinity();
                    }
                } catch (Exception e) {
                    try { act.finish(); } catch (Exception ignored) {}
                }
            }, 180L);
        }
    }

    @PluginMethod
    public void triggerImmediateNativeLocationPush(PluginCall call) {
        long pingTs = 0L;
        try {
            Double d = call.getDouble("pingTs");
            if (d != null) pingTs = d.longValue();
        } catch (Exception ignored) {}
        final long effPingTs = pingTs > 0L ? pingTs : System.currentTimeMillis();
        BgLocationService svc = activeBgService;
        if (svc != null) {
            svc.respondToChefLocationPing(effPingTs);
            JSObject res = new JSObject();
            res.put("triggered", true);
            call.resolve(res);
            return;
        }
        final Context appCtx = getContext() != null ? getContext().getApplicationContext() : null;
        if (appCtx != null) {
            bgCloudExecutor.execute(() -> {
                try {
                    android.location.Location loc = fetchFreshFusedLocationSync(appCtx, 5500L);
                    if (loc != null) {
                        long nowT = System.currentTimeMillis();
                        pushNativeStandbyLocationToCloud(appCtx, loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, nowT, "fused_imm", false, true, effPingTs);
                        enqueueNativeBgFix(appCtx, loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, nowT, "fused_imm");
                    }
                } catch (Throwable ignored) {}
            });
        }
        JSObject res = new JSObject();
        res.put("triggered", appCtx != null);
        call.resolve(res);
    }

    private static final int BG_DOZE_ALARM_REQ_CODE = 49117;

    private static void scheduleBgDozeAlarm(Context ctx, long delayMs) {
        if (ctx == null) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
            if (sp.getBoolean("user_exited_cleanly", false) || sp.getBoolean("standby_disabled_by_admin", false)) return;
            android.app.AlarmManager am = (android.app.AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent intent = new Intent(appCtx, BgWakeupReceiver.class);
            intent.setAction("de.ricklefs.railtime.ACTION_BG_DOZE_WAKEUP");
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? (android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE)
                : android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(appCtx, BG_DOZE_ALARM_REQ_CODE, intent, flags);
            long triggerAt = android.os.SystemClock.elapsedRealtime() + Math.max(30000L, Math.min(180000L, delayMs));
            boolean scheduledExact = false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    boolean canExact = (Build.VERSION.SDK_INT < 31) || am.canScheduleExactAlarms();
                    if (canExact) {
                        am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                        scheduledExact = true;
                    }
                } catch (Throwable ignoredExact) {
                    scheduledExact = false;
                }
                if (!scheduledExact) {
                    am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                }
            } else {
                am.setExact(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Exception ignored) {}
    }

    private static void cancelBgDozeAlarm(Context ctx) {
        if (ctx == null) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            android.app.AlarmManager am = (android.app.AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent intent = new Intent(appCtx, BgWakeupReceiver.class);
            intent.setAction("de.ricklefs.railtime.ACTION_BG_DOZE_WAKEUP");
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? (android.app.PendingIntent.FLAG_NO_CREATE | android.app.PendingIntent.FLAG_IMMUTABLE)
                : android.app.PendingIntent.FLAG_NO_CREATE;
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(appCtx, BG_DOZE_ALARM_REQ_CODE, intent, flags);
            if (pi != null) {
                am.cancel(pi);
                pi.cancel();
            }
        } catch (Exception ignored) {}
    }

    public static class BgWakeupReceiver extends android.content.BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (context == null) return;
            final Context appCtx = context.getApplicationContext();
            final PendingResult pendingResult = goAsync();
            final Intent rxIntent = intent;
            try {
                bgWakeupExecutor.execute(() -> {
                    android.os.PowerManager.WakeLock tempWl = null;
                    try {
                        SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                        if (sp.getBoolean("user_exited_cleanly", false) || sp.getBoolean("standby_disabled_by_admin", false)) {
                            cancelBgDozeAlarm(appCtx);
                            unregisterFusedPendingIntentUpdates(appCtx);
                            return;
                        }
                        int sec = sp.getInt("interval_sec", 30);
                        long nextDelayMs = Math.max(45000L, Math.min(120000L, sec * 1000L));
                        scheduleBgDozeAlarm(appCtx, nextDelayMs);

                        android.os.PowerManager pm = (android.os.PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                        if (pm != null) {
                            tempWl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "REDRailTime::DozeWakeTick");
                            tempWl.setReferenceCounted(false);
                            tempWl.acquire(10000L);
                        }

                        // 1) Direkt von Google Play Services FusedLocationProviderClient per PendingIntent geweckt!
                        // Strikte Laufzeit < 2s -> 100 % ANR-sicher (Android Broadcast-Limit: 10s)
                        try {
                            if (rxIntent != null && com.google.android.gms.location.LocationResult.hasResult(rxIntent)) {
                                com.google.android.gms.location.LocationResult lr = com.google.android.gms.location.LocationResult.extractResult(rxIntent);
                                android.location.Location fusedLoc = (lr != null) ? lr.getLastLocation() : null;
                                if (fusedLoc != null) {
                                    long nowT = System.currentTimeMillis();
                                    long rawT = fusedLoc.getTime();
                                    long ts = (rawT > 0L && Math.abs(nowT - rawT) <= 60000L) ? rawT : nowT;
                                    pushNativeStandbyLocationToCloud(appCtx, fusedLoc.getLatitude(), fusedLoc.getLongitude(), fusedLoc.getAccuracy(), fusedLoc.hasSpeed() ? fusedLoc.getSpeed() : 0f, ts, "fused_bg", false, true, 0L);
                                    enqueueNativeBgFix(appCtx, fusedLoc.getLatitude(), fusedLoc.getLongitude(), fusedLoc.getAccuracy(), fusedLoc.hasSpeed() ? fusedLoc.getSpeed() : 0f, ts, "fused_bg");
                                    dispatchBgLocationFix(fusedLoc.getLatitude(), fusedLoc.getLongitude(), fusedLoc.getAccuracy(), fusedLoc.hasSpeed() ? fusedLoc.getSpeed() : 0f, ts, "fused_bg");
                                    checkChefLocationPingInStandby(appCtx, activeBgService);
                                    try { Thread.sleep(1500L); } catch (InterruptedException ignoredSleep) {}
                                    return;
                                }
                            }
                        } catch (Throwable ignored) {}

                        // 2) Falls der laufende Foreground-Service aktiv ist -> nur kurz anstoßen (er hat eigenen WakeLock!)
                        BgLocationService svc = activeBgService;
                        if (svc != null && bgServiceRunning) {
                            svc.runStandbyHeartbeatTick();
                            try { Thread.sleep(1500L); } catch (InterruptedException ignoredSleep) {}
                            return;
                        }

                        // 3) Nach Neustart/Doze ohne laufenden Service -> wenn erlaubt wiederbeleben + schnellen Fix (< 3,5s) holen!
                        boolean hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                            appCtx, android.Manifest.permission.ACCESS_FINE_LOCATION
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                        boolean hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                            appCtx, android.Manifest.permission.ACCESS_COARSE_LOCATION
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                        boolean hasBg = (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) || (androidx.core.content.ContextCompat.checkSelfPermission(
                            appCtx, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED);

                        if (hasFine && hasBg) {
                            try {
                                Intent revSvc = new Intent(appCtx, BgLocationService.class);
                                revSvc.putExtra("intervalSec", sec);
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    appCtx.startForegroundService(revSvc);
                                } else {
                                    appCtx.startService(revSvc);
                                }
                            } catch (Throwable ignoredRevive) {}
                        }
                        if (hasFine || hasCoarse) {
                            registerFusedPendingIntentUpdates(appCtx, Math.max(60000L, sec * 1000L));
                            android.location.Location chosen = fetchFreshFusedLocationSync(appCtx, 3500L);
                            String srcTag = "fused_doze";
                            if (chosen == null) {
                                srcTag = "last_doze";
                                try {
                                    android.location.LocationManager lm = (android.location.LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
                                    if (lm != null) {
                                        String[] fbProvs = Build.VERSION.SDK_INT >= 31
                                            ? new String[]{android.location.LocationManager.FUSED_PROVIDER, android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER}
                                            : new String[]{android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER};
                                        for (String p : fbProvs) {
                                            try {
                                                android.location.Location cand = lm.getLastKnownLocation(p);
                                                if (cand != null && (chosen == null || cand.getTime() > chosen.getTime())) chosen = cand;
                                            } catch (Throwable ignored2) {}
                                        }
                                    }
                                } catch (Throwable ignoredLm) {}
                            }
                            if (chosen != null) {
                                long t = System.currentTimeMillis();
                                pushNativeStandbyLocationToCloud(appCtx, chosen.getLatitude(), chosen.getLongitude(), chosen.getAccuracy(), chosen.hasSpeed() ? chosen.getSpeed() : 0f, t, srcTag, true, true, 0L);
                                enqueueNativeBgFix(appCtx, chosen.getLatitude(), chosen.getLongitude(), chosen.getAccuracy(), chosen.hasSpeed() ? chosen.getSpeed() : 0f, t, srcTag);
                            }
                        }
                        checkChefLocationPingInStandby(appCtx, null);
                        checkChefShiftAlertInStandby(appCtx);
                        try { Thread.sleep(1800L); } catch (InterruptedException ignoredSleep) {}
                    } catch (Throwable ignored) {
                    } finally {
                        try { if (tempWl != null && tempWl.isHeld()) tempWl.release(); } catch (Throwable ignored) {}
                        try { pendingResult.finish(); } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable outerErr) {
                try { pendingResult.finish(); } catch (Throwable ignored) {}
            }
        }
    }

    @PluginMethod
    public void downloadAndInstallApk(PluginCall call) {
        String rawUrl = call.getString("url", "");
        String fileName = call.getString("fileName", "RED-RailTime-Update.apk");
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            call.reject("Kein gültiger Update-Link vorhanden.");
            return;
        }
        final String downloadUrl = rawUrl.trim();
        final String safeFileName = (fileName != null && fileName.trim().toLowerCase(java.util.Locale.ROOT).endsWith(".apk"))
            ? fileName.trim().replaceAll("[^a-zA-Z0-9._-]", "_")
            : "RED-RailTime-Update.apk";

        final Context appCtx = getContext().getApplicationContext();
        final Activity act = getActivity();

        // Android 8+: Prüfen, ob Apps aus dieser Quelle installiert werden dürfen
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                if (!appCtx.getPackageManager().canRequestPackageInstalls()) {
                    if (act != null) {
                        act.runOnUiThread(() -> {
                            try {
                                Intent permIntent = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                                permIntent.setData(Uri.parse("package:" + appCtx.getPackageName()));
                                permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                act.startActivity(permIntent);
                            } catch (Exception ignored) {}
                        });
                    }
                    JSObject res = new JSObject();
                    res.put("installed", false);
                    res.put("needsPermission", true);
                    res.put("message", "Bitte einmalig „Aus dieser Quelle zulassen“ für RED RailTime aktivieren und danach erneut auf „Jetzt installieren“ tippen.");
                    call.resolve(res);
                    return;
                }
            } catch (Exception ignored) {}
        }

        new Thread(() -> {
            try {
                File updateDir = new File(appCtx.getCacheDir(), "updates");
                if (!updateDir.exists()) updateDir.mkdirs();
                File apkFile = new File(updateDir, safeFileName);
                File tmpFile = new File(updateDir, safeFileName + ".part");
                if (tmpFile.exists()) tmpFile.delete();

                String curUrl = downloadUrl;
                String cookies = "";
                java.net.HttpURLConnection conn = null;
                int redirects = 0;

                while (redirects < 10) {
                    java.net.URL u = new java.net.URL(curUrl);
                    conn = (java.net.HttpURLConnection) u.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(60000);
                    conn.setRequestProperty("User-Agent", "RED-RailTime-Android-Updater/2.58");
                    if (!cookies.isEmpty()) conn.setRequestProperty("Cookie", cookies);

                    int code = conn.getResponseCode();
                    java.util.List<String> setCookies = conn.getHeaderFields().get("Set-Cookie");
                    if (setCookies != null && !setCookies.isEmpty()) {
                        StringBuilder sbC = new StringBuilder(cookies);
                        for (String sc : setCookies) {
                            if (sc == null) continue;
                            String kv = sc.split(";", 2)[0].trim();
                            if (!kv.isEmpty()) {
                                if (sbC.length() > 0) sbC.append("; ");
                                sbC.append(kv);
                            }
                        }
                        cookies = sbC.toString();
                    }

                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null || loc.trim().isEmpty()) break;
                        curUrl = new java.net.URL(u, loc.trim()).toString();
                        redirects++;
                        continue;
                    }

                    String ctype = String.valueOf(conn.getContentType()).toLowerCase(java.util.Locale.ROOT);
                    if (code == 200 && ctype.contains("text/html") && (curUrl.contains("drive.google.com") || curUrl.contains("drive.usercontent.google.com"))) {
                        InputStream his = conn.getInputStream();
                        ByteArrayOutputStream hbos = new ByteArrayOutputStream();
                        byte[] hb = new byte[4096];
                        int hr;
                        while ((hr = his.read(hb)) != -1 && hbos.size() < 128000) hbos.write(hb, 0, hr);
                        his.close();
                        conn.disconnect();
                        String htmlBody = hbos.toString("UTF-8");
                        java.util.regex.Matcher mId = java.util.regex.Pattern.compile("name=\"id\"\\s+value=\"([^\"]+)\"").matcher(htmlBody);
                        java.util.regex.Matcher mUuid = java.util.regex.Pattern.compile("name=\"uuid\"\\s+value=\"([^\"]+)\"").matcher(htmlBody);
                        java.util.regex.Matcher mConf = java.util.regex.Pattern.compile("name=\"confirm\"\\s+value=\"([^\"]+)\"").matcher(htmlBody);
                        if (mId.find()) {
                            String gid = mId.group(1);
                            String conf = mConf.find() ? mConf.group(1) : "t";
                            String uuid = mUuid.find() ? mUuid.group(1) : "";
                            curUrl = "https://drive.usercontent.google.com/download?id=" + gid + "&export=download&confirm=" + conf + (uuid.isEmpty() ? "" : "&uuid=" + uuid);
                            redirects++;
                            continue;
                        }
                        call.reject("Google Drive verlangt eine Freigabe („Jeder mit dem Link“). Bitte Datei im Drive-Ordner freigeben oder über Browser laden.");
                        return;
                    }
                    break;
                }

                if (conn == null) {
                    call.reject("Verbindung zum Update-Server fehlgeschlagen.");
                    return;
                }
                int finalCode = conn.getResponseCode();
                if (finalCode < 200 || finalCode >= 300) {
                    conn.disconnect();
                    call.reject("Update-Download fehlgeschlagen (HTTP " + finalCode + ").");
                    return;
                }

                long totalBytes = conn.getContentLengthLong();
                long downloaded = 0L;
                int lastPct = -1;
                byte[] magic = new byte[2];
                int magicRead = 0;

                try (InputStream is = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(tmpFile)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        if (magicRead < 2) {
                            for (int i = 0; i < n && magicRead < 2; i++) {
                                magic[magicRead++] = buf[i];
                            }
                        }
                        fos.write(buf, 0, n);
                        downloaded += n;
                        if (totalBytes > 0) {
                            int pct = (int) Math.min(99, (downloaded * 100L) / totalBytes);
                            if (pct != lastPct && (pct % 4 == 0 || pct >= 95)) {
                                lastPct = pct;
                                JSObject prog = new JSObject();
                                prog.put("percent", pct);
                                prog.put("downloadedMb", Math.round((downloaded / (1024.0 * 1024.0)) * 10.0) / 10.0);
                                prog.put("totalMb", Math.round((totalBytes / (1024.0 * 1024.0)) * 10.0) / 10.0);
                                notifyListeners("apkDownloadProgress", prog);
                            }
                        }
                    }
                    fos.flush();
                } finally {
                    conn.disconnect();
                }

                if (downloaded < 100000 || magicRead < 2 || magic[0] != 'P' || magic[1] != 'K') {
                    tmpFile.delete();
                    call.reject("Die heruntergeladene Datei ist keine gültige Android-APK (evtl. Google-Drive-Link nicht freigegeben).");
                    return;
                }

                if (apkFile.exists()) apkFile.delete();
                if (!tmpFile.renameTo(apkFile)) {
                    try (InputStream fis = new java.io.FileInputStream(tmpFile);
                         FileOutputStream fos = new FileOutputStream(apkFile)) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
                    }
                    tmpFile.delete();
                }

                JSObject doneProg = new JSObject();
                doneProg.put("percent", 100);
                doneProg.put("downloadedMb", Math.round((downloaded / (1024.0 * 1024.0)) * 10.0) / 10.0);
                doneProg.put("totalMb", Math.round((totalBytes / (1024.0 * 1024.0)) * 10.0) / 10.0);
                notifyListeners("apkDownloadProgress", doneProg);

                final Uri apkUri = FileProvider.getUriForFile(
                    appCtx,
                    appCtx.getPackageName() + ".fileprovider",
                    apkFile
                );
                final Intent installIntent = new Intent(Intent.ACTION_VIEW);
                installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
                installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

                if (act != null) {
                    act.runOnUiThread(() -> {
                        try {
                            act.startActivity(installIntent);
                        } catch (Exception e) {
                            try { appCtx.startActivity(installIntent); } catch (Exception ignored) {}
                        }
                    });
                } else {
                    appCtx.startActivity(installIntent);
                }

                JSObject res = new JSObject();
                res.put("installed", true);
                res.put("launched", true);
                res.put("sizeMb", Math.round((downloaded / (1024.0 * 1024.0)) * 10.0) / 10.0);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("APK-Update fehlgeschlagen: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }).start();
    }

    public static class BgLocationService extends android.app.Service implements android.location.LocationListener {
        private static final String CHANNEL_ID = "red_railtime_bg_gps_v2";
        private static final int NOTIF_ID = 49100;
        private android.location.LocationManager locMgr;
        // Dual-Engine: Google Play Services FusedLocationProviderClient + PendingIntent UND nativer Android LocationManager!
        private com.google.android.gms.location.FusedLocationProviderClient fusedClient;
        private com.google.android.gms.location.LocationCallback fusedCallback;
        private android.os.HandlerThread fusedLocThread;
        private android.os.PowerManager.WakeLock wakeLock;
        private long minTimeMs = 15000L;
        private final android.os.Handler heartbeatHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        private java.util.concurrent.ScheduledExecutorService bgScheduler = null;
        private volatile Thread pingSseThread = null;
        private volatile boolean pingSseStop = false;
        private volatile java.net.HttpURLConnection pingSseConn = null;
        private volatile Thread shiftAlertSseThread = null;
        private volatile boolean shiftAlertSseStop = false;
        private volatile java.net.HttpURLConnection shiftAlertSseConn = null;
        private long lastFixReceivedMs = 0L;

        private android.location.Location getBestLastKnownLocation() {
            if (locMgr == null) {
                try { locMgr = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE); } catch (Exception ignored) {}
            }
            if (locMgr == null) return null;
            android.location.Location best = null;
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    if (locMgr.hasProvider(android.location.LocationManager.FUSED_PROVIDER)) {
                        android.location.Location fl = locMgr.getLastKnownLocation(android.location.LocationManager.FUSED_PROVIDER);
                        if (fl != null) best = fl;
                    }
                } catch (Exception ignored) {}
            }
            try {
                android.location.Location gl = locMgr.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER);
                if (gl != null && (best == null || gl.getTime() > best.getTime())) best = gl;
            } catch (Exception ignored) {}
            try {
                android.location.Location nl = locMgr.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER);
                if (nl != null && (best == null || nl.getTime() > best.getTime())) best = nl;
            } catch (Exception ignored) {}
            return best;
        }

        private void startNativePingSseListener() {
            stopNativePingSseListener();
            pingSseStop = false;
            Thread t = new Thread(() -> {
                while (!pingSseStop && bgServiceRunning) {
                    java.net.HttpURLConnection conn = null;
                    try {
                        Context appCtx = getApplicationContext();
                        SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                        String baseRoot = sp.getString("cloud_base_root", "");
                        String secret = sp.getString("cloud_secret", "");
                        String empId = sp.getString("emp_id", "");
                        SharedPreferences authSp = appCtx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
                        if (baseRoot == null || baseRoot.trim().isEmpty()) {
                            String csUrl = authSp.getString("cloud_url", "");
                            if (csUrl != null && (csUrl.contains("firebaseio.com") || csUrl.contains("firebasedatabase.app"))) {
                                String clean = csUrl.split("\\?")[0].replaceAll("/+$", "");
                                baseRoot = clean.endsWith(".json") ? clean.substring(0, clean.lastIndexOf('/')) : clean;
                                if (secret == null || secret.isEmpty()) secret = authSp.getString("cloud_secret", "");
                            }
                        }
                        if (empId == null || empId.trim().isEmpty()) {
                            empId = authSp.getString("session_id", "");
                        }
                        if (baseRoot == null || baseRoot.trim().isEmpty()) {
                            baseRoot = DEFAULT_FIREBASE_ROOT;
                        }
                        if (empId == null || empId.trim().isEmpty()) {
                            Thread.sleep(6000L);
                            continue;
                        }
                        String cleanRoot = baseRoot.trim().replaceAll("/+$", "");
                        if (!cleanRoot.contains("firebaseio.com") && !cleanRoot.contains("firebasedatabase.app")) {
                            Thread.sleep(15000L);
                            continue;
                        }
                        String encEmp = java.net.URLEncoder.encode(empId.trim(), "UTF-8");
                        String authSuffix = (secret != null && !secret.trim().isEmpty())
                            ? ("?auth=" + java.net.URLEncoder.encode(secret.trim(), "UTF-8"))
                            : "";
                        String sseUrl = cleanRoot + "/red_railtime_live/" + encEmp + "/locPingReq.json" + authSuffix;
                        java.net.URL url = new java.net.URL(sseUrl);
                        conn = (java.net.HttpURLConnection) url.openConnection();
                        pingSseConn = conn;
                        conn.setRequestMethod("GET");
                        conn.setRequestProperty("Accept", "text/event-stream");
                        conn.setRequestProperty("Cache-Control", "no-cache");
                        conn.setConnectTimeout(10000);
                        conn.setReadTimeout(75000);
                        int code = conn.getResponseCode();
                        if (code >= 200 && code < 300) {
                            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                                String line;
                                while (!pingSseStop && bgServiceRunning && (line = br.readLine()) != null) {
                                    if (line.startsWith("data:")) {
                                        String payload = line.substring(5).trim();
                                        if (payload.isEmpty() || "null".equals(payload)) continue;
                                        try {
                                            org.json.JSONObject obj = new org.json.JSONObject(payload);
                                            long pingTs = obj.optLong("data", 0L);
                                            if (pingTs > bgLastHandledPingTs && (System.currentTimeMillis() - pingTs) <= 10L * 60L * 1000L) {
                                                bgLastHandledPingTs = pingTs;
                                                respondToChefLocationPing(pingTs);
                                            }
                                        } catch (Exception ignored) {}
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (conn != null) {
                            try { conn.disconnect(); } catch (Exception ignored) {}
                        }
                        pingSseConn = null;
                    }
                    if (!pingSseStop && bgServiceRunning) {
                        try { Thread.sleep(5000L); } catch (InterruptedException ie) { break; }
                    }
                }
            }, "REDRailTime-PingSSE");
            t.setDaemon(true);
            pingSseThread = t;
            t.start();
        }

        private void stopNativePingSseListener() {
            pingSseStop = true;
            try { if (pingSseConn != null) pingSseConn.disconnect(); } catch (Exception ignored) {}
            pingSseConn = null;
            try { if (pingSseThread != null) pingSseThread.interrupt(); } catch (Exception ignored) {}
            pingSseThread = null;
        }

        private void startNativeShiftAlertSseListener() {
            stopNativeShiftAlertSseListener();
            shiftAlertSseStop = false;
            Thread t = new Thread(() -> {
                while (!shiftAlertSseStop && bgServiceRunning) {
                    java.net.HttpURLConnection conn = null;
                    try {
                        Context appCtx = getApplicationContext();
                        SharedPreferences sp = appCtx.getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                        String baseRoot = sp.getString("cloud_base_root", "");
                        String secret = sp.getString("cloud_secret", "");
                        String empId = sp.getString("emp_id", "");
                        SharedPreferences authSp = appCtx.getSharedPreferences(AUTH_PREFS_NAME, Context.MODE_PRIVATE);
                        if (baseRoot == null || baseRoot.trim().isEmpty()) {
                            String csUrl = authSp.getString("cloud_url", "");
                            if (csUrl != null && (csUrl.contains("firebaseio.com") || csUrl.contains("firebasedatabase.app"))) {
                                String clean = csUrl.split("\\?")[0].replaceAll("/+$", "");
                                baseRoot = clean.endsWith(".json") ? clean.substring(0, clean.lastIndexOf('/')) : clean;
                                if (secret == null || secret.isEmpty()) secret = authSp.getString("cloud_secret", "");
                            }
                        }
                        if (empId == null || empId.trim().isEmpty()) {
                            empId = authSp.getString("session_id", "");
                        }
                        if (baseRoot == null || baseRoot.trim().isEmpty()) {
                            baseRoot = DEFAULT_FIREBASE_ROOT;
                        }
                        if (empId == null || empId.trim().isEmpty()) {
                            Thread.sleep(6000L);
                            continue;
                        }
                        String cleanRoot = baseRoot.trim().replaceAll("/+$", "");
                        if (!cleanRoot.contains("firebaseio.com") && !cleanRoot.contains("firebasedatabase.app")) {
                            Thread.sleep(15000L);
                            continue;
                        }
                        String encEmp = java.net.URLEncoder.encode(empId.trim(), "UTF-8");
                        String authSuffix = (secret != null && !secret.trim().isEmpty())
                            ? ("?auth=" + java.net.URLEncoder.encode(secret.trim(), "UTF-8"))
                            : "";
                        String sseUrl = cleanRoot + "/red_railtime_live/" + encEmp + "/shiftAlert.json" + authSuffix;
                        java.net.URL url = new java.net.URL(sseUrl);
                        conn = (java.net.HttpURLConnection) url.openConnection();
                        shiftAlertSseConn = conn;
                        conn.setRequestMethod("GET");
                        conn.setRequestProperty("Accept", "text/event-stream");
                        conn.setRequestProperty("Cache-Control", "no-cache");
                        conn.setConnectTimeout(10000);
                        conn.setReadTimeout(75000);
                        int code = conn.getResponseCode();
                        if (code >= 200 && code < 300) {
                            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                                String line;
                                while (!shiftAlertSseStop && bgServiceRunning && (line = br.readLine()) != null) {
                                    if (line.startsWith("data:")) {
                                        String payload = line.substring(5).trim();
                                        if (payload.isEmpty() || "null".equals(payload)) continue;
                                        try {
                                            org.json.JSONObject evt = new org.json.JSONObject(payload);
                                            org.json.JSONObject dataObj = evt.optJSONObject("data");
                                            if (dataObj != null) {
                                                handleIncomingShiftAlertJson(appCtx, dataObj);
                                            }
                                        } catch (Exception ignored) {}
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (conn != null) {
                            try { conn.disconnect(); } catch (Exception ignored) {}
                        }
                        shiftAlertSseConn = null;
                    }
                    if (!shiftAlertSseStop && bgServiceRunning) {
                        try { Thread.sleep(5000L); } catch (InterruptedException ie) { break; }
                    }
                }
            }, "REDRailTime-ShiftAlertSSE");
            t.setDaemon(true);
            shiftAlertSseThread = t;
            t.start();
        }

        private void stopNativeShiftAlertSseListener() {
            shiftAlertSseStop = true;
            try { if (shiftAlertSseConn != null) shiftAlertSseConn.disconnect(); } catch (Exception ignored) {}
            shiftAlertSseConn = null;
            try { if (shiftAlertSseThread != null) shiftAlertSseThread.interrupt(); } catch (Exception ignored) {}
            shiftAlertSseThread = null;
        }

        public void runStandbyHeartbeatTick() {
            if (!bgServiceRunning) return;
            try {
                acquireWakeLock();
                long now = System.currentTimeMillis();
                long hbIv = Math.max(minTimeMs, 25000L);
                boolean needsFreshPush = (now - bgCloudLastOkTs >= hbIv) || (now - lastFixReceivedMs >= hbIv);
                if (needsFreshPush) {
                    boolean hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                        BgLocationService.this, android.Manifest.permission.ACCESS_FINE_LOCATION
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    boolean hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                        BgLocationService.this, android.Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    if (hasFine || hasCoarse) {
                        final java.util.concurrent.atomic.AtomicBoolean freshArrived = new java.util.concurrent.atomic.AtomicBoolean(false);
                        // 1) Google Play Services FusedLocationProviderClient (funktioniert auch in Gebäuden, Tasche & Doze!)
                        try {
                            if (fusedClient == null) {
                                fusedClient = com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(BgLocationService.this);
                            }
                            com.google.android.gms.location.CurrentLocationRequest clr =
                                new com.google.android.gms.location.CurrentLocationRequest.Builder()
                                    .setPriority(hasFine ? com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY
                                                         : com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                                    .setMaxUpdateAgeMillis(25000L)
                                    .setDurationMillis(4500L)
                                    .build();
                            fusedClient.getCurrentLocation(clr, null).addOnSuccessListener(loc -> {
                                if (loc != null && freshArrived.compareAndSet(false, true)) {
                                    onLocationChanged(loc);
                                }
                            });
                        } catch (Throwable ignoredFused) {}

                        // 2) Parallel nativer Android LocationManager (FUSED + NETWORK + GPS)
                        if (Build.VERSION.SDK_INT >= 30 && locMgr != null) {
                            java.util.List<String> provs = new java.util.ArrayList<>();
                            if (Build.VERSION.SDK_INT >= 31 && locMgr.hasProvider(android.location.LocationManager.FUSED_PROVIDER)) {
                                provs.add(android.location.LocationManager.FUSED_PROVIDER);
                            }
                            if (locMgr.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)) {
                                provs.add(android.location.LocationManager.NETWORK_PROVIDER);
                            }
                            if (hasFine && locMgr.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) {
                                provs.add(android.location.LocationManager.GPS_PROVIDER);
                            }
                            for (String prov : provs) {
                                try {
                                    locMgr.getCurrentLocation(prov, null, getMainExecutor(), loc -> {
                                        if (loc != null && freshArrived.compareAndSet(false, true)) {
                                            onLocationChanged(loc);
                                        }
                                    });
                                } catch (Throwable ignored) {}
                            }
                        }

                        // 3) Zuverlässiger Standby-Heartbeat-Fallback: nach 4,5 s ungedrosselt melden, damit Handy online sichtbar bleibt!
                        heartbeatHandler.postDelayed(() -> {
                            if (!freshArrived.get() && bgServiceRunning) {
                                android.location.Location best = getBestLastKnownLocation();
                                if (best != null) {
                                    pushNativeStandbyLocationToCloud(
                                        BgLocationService.this,
                                        best.getLatitude(),
                                        best.getLongitude(),
                                        best.getAccuracy(),
                                        best.hasSpeed() ? best.getSpeed() : 0f,
                                        System.currentTimeMillis(),
                                        best.getProvider(),
                                        true,
                                        true,
                                        0L
                                    );
                                } else if (fusedClient != null) {
                                    try {
                                        fusedClient.getLastLocation().addOnSuccessListener(fl -> {
                                            if (fl != null) {
                                                pushNativeStandbyLocationToCloud(
                                                    BgLocationService.this,
                                                    fl.getLatitude(),
                                                    fl.getLongitude(),
                                                    fl.getAccuracy(),
                                                    fl.hasSpeed() ? fl.getSpeed() : 0f,
                                                    System.currentTimeMillis(),
                                                    "fused_last",
                                                    true,
                                                    true,
                                                    0L
                                                );
                                            }
                                        });
                                    } catch (Throwable ignoredLast) {}
                                }
                            }
                        }, 4500L);
                    }
                }
                // Doze-Wecker nachstellen & Chef-Abruf / Schicht-Benachrichtigungen prüfen
                scheduleBgDozeAlarm(BgLocationService.this, Math.max(45000L, minTimeMs * 2L));
                checkChefLocationPingInStandby(BgLocationService.this, BgLocationService.this);
                checkChefShiftAlertInStandby(BgLocationService.this);
            } catch (Throwable ignored) {}
        }

        private final Runnable heartbeatRunnable = new Runnable() {
            @Override
            public void run() {
                runStandbyHeartbeatTick();
                if (bgServiceRunning) {
                    heartbeatHandler.postDelayed(this, 20000L);
                }
            }
        };

        public void respondToChefLocationPing(final long pingTs) {
            heartbeatHandler.post(() -> {
                try {
                    if (locMgr == null) {
                        locMgr = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
                    }
                    if (locMgr == null) return;
                    boolean hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                        BgLocationService.this, android.Manifest.permission.ACCESS_FINE_LOCATION
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    boolean hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                        BgLocationService.this, android.Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    if (!hasFine && !hasCoarse) return;

                    // 1) Sofort bestbekannte Position (FUSED + GPS + NETWORK) ungedrosselt schicken -> Antwort in < 2 Sek.!
                    android.location.Location best = getBestLastKnownLocation();
                    if (best != null) {
                        pushNativeStandbyLocationToCloud(
                            BgLocationService.this,
                            best.getLatitude(),
                            best.getLongitude(),
                            best.getAccuracy(),
                            best.hasSpeed() ? best.getSpeed() : 0f,
                            System.currentTimeMillis(),
                            best.getProvider(),
                            false,
                            true,
                            pingTs
                        );
                    }

                    // 1b) Parallel Google Play Services FusedLocationProviderClient (schnellster Indoor-/Standby-Fix!)
                    try {
                        if (fusedClient == null) {
                            fusedClient = com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(BgLocationService.this);
                        }
                        com.google.android.gms.location.CurrentLocationRequest clr =
                            new com.google.android.gms.location.CurrentLocationRequest.Builder()
                                .setPriority(hasFine ? com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY
                                                     : com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                                .setMaxUpdateAgeMillis(15000L)
                                .setDurationMillis(6000L)
                                .build();
                        fusedClient.getCurrentLocation(clr, null).addOnSuccessListener(loc -> {
                            if (loc != null) {
                                long fixT = System.currentTimeMillis();
                                lastFixReceivedMs = fixT;
                                pushNativeStandbyLocationToCloud(BgLocationService.this, loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, fixT, "fused_ping", false, true, pingTs);
                                enqueueNativeBgFix(BgLocationService.this, loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, fixT, "fused_ping");
                                dispatchBgLocationFix(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, fixT, "fused_ping");
                            }
                        });
                    } catch (Throwable ignoredFusedPing) {}

                    // 2) Parallel frischen Fix von FUSED (Android 12+), GPS UND NETWORK anfordern (klappt auch drinnen/im Zug!)
                    if (Build.VERSION.SDK_INT >= 30) {
                        java.util.List<String> providersToTry = new java.util.ArrayList<>();
                        if (Build.VERSION.SDK_INT >= 31 && locMgr.hasProvider(android.location.LocationManager.FUSED_PROVIDER)) {
                            providersToTry.add(android.location.LocationManager.FUSED_PROVIDER);
                        }
                        if (hasFine && locMgr.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) {
                            providersToTry.add(android.location.LocationManager.GPS_PROVIDER);
                        }
                        if (locMgr.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)) {
                            providersToTry.add(android.location.LocationManager.NETWORK_PROVIDER);
                        }
                        for (String prov : providersToTry) {
                            try {
                                locMgr.getCurrentLocation(prov, null, getMainExecutor(), loc -> {
                                    if (loc != null) {
                                        long fixT = System.currentTimeMillis();
                                        lastFixReceivedMs = fixT;
                                        pushNativeStandbyLocationToCloud(
                                            BgLocationService.this,
                                            loc.getLatitude(),
                                            loc.getLongitude(),
                                            loc.getAccuracy(),
                                            loc.hasSpeed() ? loc.getSpeed() : 0f,
                                            fixT,
                                            loc.getProvider(),
                                            false,
                                            true,
                                            pingTs
                                        );
                                        enqueueNativeBgFix(BgLocationService.this, loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, fixT, loc.getProvider());
                                        dispatchBgLocationFix(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), loc.hasSpeed() ? loc.getSpeed() : 0f, fixT, loc.getProvider());
                                    }
                                });
                            } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception ignored) {}
            });
        }

        @Override
        public void onCreate() {
            super.onCreate();
            activeBgService = this;
            bgServiceRunning = true;
            createNotificationChannel();
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            activeBgService = this;
            bgServiceRunning = true;
            SharedPreferences sp = getApplicationContext().getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
            if (intent != null) {
                int sec = intent.getIntExtra("intervalSec", sp.getInt("interval_sec", 30));
                minTimeMs = Math.max(5000L, Math.min(300000L, sec * 1000L));
                String lbl = intent.getStringExtra("label");
                if (lbl != null && !lbl.trim().isEmpty()) {
                    lastKnownStatusText = lbl.trim();
                }
                sp.edit().putInt("interval_sec", sec).putString("last_status_text", lastKnownStatusText).apply();
            } else {
                if (sp.getBoolean("user_exited_cleanly", false) || sp.getBoolean("standby_disabled_by_admin", false)) {
                    bgServiceRunning = false;
                    activeBgService = null;
                    try { stopSelf(); } catch (Throwable ignored) {}
                    return START_NOT_STICKY;
                }
                // Nach OS-Neustart (START_STICKY): gespeichertes Intervall & Status sauber wiederherstellen!
                int savedSec = sp.getInt("interval_sec", 30);
                minTimeMs = Math.max(5000L, Math.min(300000L, savedSec * 1000L));
                String savedLbl = sp.getString("last_status_text", "");
                if (savedLbl != null && !savedLbl.trim().isEmpty()) lastKnownStatusText = savedLbl.trim();
            }
            boolean permFine = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean permCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!permFine && !permCoarse) {
                bgServiceRunning = false;
                activeBgService = null;
                try { stopSelf(); } catch (Exception ignored) {}
                return START_NOT_STICKY;
            }
            try {
                android.app.Notification notif = buildNotification(lastKnownStatusText);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                } else {
                    startForeground(NOTIF_ID, notif);
                }
            } catch (Throwable fgErr) {
                // Android 14/15: Falls OS-Restart im Hintergrund keinen FGS erlaubt -> absturzfrei Doze-Wecker nutzen!
                bgServiceRunning = false;
                scheduleBgDozeAlarm(this, 60000L);
                try { stopSelf(); } catch (Exception ignored) {}
                return START_NOT_STICKY;
            }
            acquireWakeLock();
            startLocationUpdates();
            startNativePingSseListener();
            startNativeShiftAlertSseListener();
            scheduleBgDozeAlarm(this, Math.max(45000L, minTimeMs * 2L));
            if (bgCloudLastOkTs == 0L || (System.currentTimeMillis() - bgCloudLastOkTs) > 20000L) {
                try {
                    android.location.Location initLoc = getBestLastKnownLocation();
                    if (initLoc != null) {
                        pushNativeStandbyLocationToCloud(this, initLoc.getLatitude(), initLoc.getLongitude(), initLoc.getAccuracy(), initLoc.hasSpeed() ? initLoc.getSpeed() : 0f, System.currentTimeMillis(), initLoc.getProvider(), false, true, 0L);
                    }
                } catch (Throwable ignored) {}
            }
            heartbeatHandler.removeCallbacks(heartbeatRunnable);
            heartbeatHandler.postDelayed(heartbeatRunnable, 15000L);
            try {
                if (bgScheduler != null) bgScheduler.shutdownNow();
                bgScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
                bgScheduler.scheduleWithFixedDelay(this::runStandbyHeartbeatTick, 15L, 20L, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {}
            return START_STICKY;
        }

        private volatile long lastNotifNotifyMs = 0L;
        private volatile String lastNotifSentText = "";

        public void updateNotificationText(String text) {
            try {
                String safe = (text != null) ? text.trim() : "";
                long now = System.currentTimeMillis();
                if (safe.equals(lastNotifSentText) && (now - lastNotifNotifyMs) < 30000L) return;
                if ((now - lastNotifNotifyMs) < 12000L && lastNotifSentText.length() > 0 && safe.startsWith(lastNotifSentText.replaceAll("\\s*·\\s*\\d{2}:\\d{2}$", ""))) {
                    return;
                }
                android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.notify(NOTIF_ID, buildNotification(safe));
                    lastNotifSentText = safe;
                    lastNotifNotifyMs = now;
                }
            } catch (Throwable ignored) {}
        }

        private void createNotificationChannel() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    CHANNEL_ID,
                    "RED RailTime Live-Standort",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT
                );
                ch.setDescription("Zeigt deinen aktuellen Standort (Ril 100) permanent in der Statusleiste für die Hintergrund-Streckenkunde");
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.enableLights(false);
                ch.setShowBadge(false);
                ch.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
                android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.createNotificationChannel(ch);
            }
        }

        private android.app.Notification buildNotification(String text) {
            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? (android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE)
                : android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0, openIntent, piFlags);

            android.app.Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new android.app.Notification.Builder(this, CHANNEL_ID)
                : new android.app.Notification.Builder(this);

            String safeText = (text != null && !text.trim().isEmpty()) ? text.trim() : "Standort wird permanent erfasst";
            b.setContentTitle("RED RailTime · Standort wird erfasst")
                .setContentText(safeText)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(safeText))
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(android.app.Notification.CATEGORY_SERVICE)
                .setVisibility(android.app.Notification.VISIBILITY_PUBLIC)
                .setContentIntent(pi);
            if (Build.VERSION.SDK_INT >= 31) {
                b.setForegroundServiceBehavior(android.app.Notification.FOREGROUND_SERVICE_IMMEDIATE);
            }
            return b.build();
        }

        private void acquireWakeLock() {
            try {
                if (wakeLock == null) {
                    android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "REDRailTime::BgGpsWakeLock");
                        wakeLock.setReferenceCounted(false);
                    }
                }
                if (wakeLock != null && !wakeLock.isHeld()) {
                    wakeLock.acquire(14L * 60L * 60L * 1000L);
                }
            } catch (Exception ignored) {}
        }

        private void startLocationUpdates() {
            try {
                if (locMgr == null) {
                    locMgr = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
                }
                if (locMgr == null) return;
                locMgr.removeUpdates(this);
                boolean hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.ACCESS_FINE_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                boolean hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.ACCESS_COARSE_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                if (!hasFine && !hasCoarse) return;

                // 1) Google Play Services FusedLocationProviderClient (Callback auf eigenem HandlerThread + PendingIntent für Deep-Doze!)
                boolean fusedStarted = false;
                try {
                    if (fusedClient == null) {
                        fusedClient = com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(this);
                    }
                    if (fusedCallback != null) {
                        try { fusedClient.removeLocationUpdates(fusedCallback); } catch (Throwable ignoredRm) {}
                    }
                    if (fusedLocThread == null || !fusedLocThread.isAlive()) {
                        fusedLocThread = new android.os.HandlerThread("REDRailTime-FusedLoc");
                        fusedLocThread.start();
                    }
                    com.google.android.gms.location.LocationRequest fusedReq =
                        new com.google.android.gms.location.LocationRequest.Builder(
                            hasFine ? com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY
                                    : com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                            minTimeMs
                        )
                        .setMinUpdateIntervalMillis(Math.max(8000L, minTimeMs / 2L))
                        .setMaxUpdateDelayMillis(minTimeMs)
                        .setWaitForAccurateLocation(false)
                        .build();
                    fusedCallback = new com.google.android.gms.location.LocationCallback() {
                        @Override
                        public void onLocationResult(com.google.android.gms.location.LocationResult res) {
                            if (res == null) return;
                            android.location.Location fl = res.getLastLocation();
                            if (fl != null) {
                                onLocationChanged(fl);
                            }
                        }
                    };
                    fusedClient.requestLocationUpdates(fusedReq, fusedCallback, fusedLocThread.getLooper());
                    // Ruhiger Deep-Doze-Wächter (>= 60 s): kein Callback-Gewitter bei laufendem Service, aber sicheres Aufwachen im Tiefschlaf
                    registerFusedPendingIntentUpdates(this, Math.max(minTimeMs * 2L, 60000L));
                    fusedClient.getLastLocation().addOnSuccessListener(fl -> {
                        if (fl != null && bgCloudLastOkTs == 0L) {
                            onLocationChanged(fl);
                        }
                    });
                    fusedStarted = true;
                } catch (Throwable ignoredFusedStart) {}

                // 2) Nativer Android-Standortdienst: wenn Fused aktiv läuft nur stromsparender PASSIVE_PROVIDER (60 FPS, kein Doppel-Spam);
                //    nur falls Google Play Services nicht verfügbar sind als vollwertiger Fallback!
                android.location.Location bestInit = getBestLastKnownLocation();
                if (!fusedStarted) {
                    if (Build.VERSION.SDK_INT >= 31) {
                        try {
                            if (locMgr.hasProvider(android.location.LocationManager.FUSED_PROVIDER)) {
                                locMgr.requestLocationUpdates(android.location.LocationManager.FUSED_PROVIDER, minTimeMs, 0f, this, android.os.Looper.getMainLooper());
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (hasFine && locMgr.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) {
                        try {
                            locMgr.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, minTimeMs, 0f, this, android.os.Looper.getMainLooper());
                        } catch (Throwable ignored) {}
                    }
                    if (locMgr.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)) {
                        try {
                            locMgr.requestLocationUpdates(android.location.LocationManager.NETWORK_PROVIDER, Math.max(minTimeMs, 25000L), 0f, this, android.os.Looper.getMainLooper());
                        } catch (Throwable ignored) {}
                    }
                }
                if (hasFine && locMgr.isProviderEnabled(android.location.LocationManager.PASSIVE_PROVIDER)) {
                    try {
                        locMgr.requestLocationUpdates(android.location.LocationManager.PASSIVE_PROVIDER, Math.max(minTimeMs, 30000L), 35f, this, android.os.Looper.getMainLooper());
                    } catch (Throwable ignored) {}
                }
                if (bestInit != null) {
                    onLocationChanged(bestInit);
                    // Nach initialem Cache-Fix sofortigen frischen Live-Fix nicht blockieren
                    bgCloudLastPushTs = 0L;
                }
            } catch (Throwable ignored) {}
        }

        @Override
        public void onLocationChanged(android.location.Location loc) {
            if (loc == null) return;
            try {
            long nowMs = System.currentTimeMillis();
            long rawFixTs = loc.getTime();
            // Wenn das Handy im Standby ruhig liegt, liefert Android oft eine validierte Position mit älterem Fix-Zeitstempel -> frische Empfangszeit nutzen!
            long ts = (rawFixTs > 0L && Math.abs(nowMs - rawFixTs) <= 60000L) ? rawFixTs : nowMs;
            lastFixReceivedMs = nowMs;
            pushNativeStandbyLocationToCloud(
                this,
                loc.getLatitude(),
                loc.getLongitude(),
                loc.getAccuracy(),
                loc.hasSpeed() ? loc.getSpeed() : 0f,
                ts,
                loc.getProvider(),
                false
            );
            enqueueNativeBgFix(
                this,
                loc.getLatitude(),
                loc.getLongitude(),
                loc.getAccuracy(),
                loc.hasSpeed() ? loc.getSpeed() : 0f,
                ts,
                loc.getProvider()
            );
            dispatchBgLocationFix(
                loc.getLatitude(),
                loc.getLongitude(),
                loc.getAccuracy(),
                loc.hasSpeed() ? loc.getSpeed() : 0f,
                ts,
                loc.getProvider()
            );
            // Auch im Tiefschlaf Uhrzeit in der Statusleiste aktuell halten
            try {
                java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.GERMANY);
                String tStr = sdf.format(new java.util.Date(ts));
                String base = lastKnownStatusText.replaceAll("\\s*·\\s*\\d{2}:\\d{2}$", "");
                updateNotificationText(base + " · " + tStr);
            } catch (Exception ignored) {}
            } catch (Throwable ignored) {}
        }

        @Override public void onStatusChanged(String provider, int status, android.os.Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}

        @Override
        public void onTaskRemoved(Intent rootIntent) {
            try {
                SharedPreferences sp = getApplicationContext().getSharedPreferences(BG_CLOUD_PREFS, Context.MODE_PRIVATE);
                if (!sp.getBoolean("user_exited_cleanly", false) && !sp.getBoolean("standby_disabled_by_admin", false)) {
                    scheduleBgDozeAlarm(getApplicationContext(), 30000L);
                    runStandbyHeartbeatTick();
                }
            } catch (Throwable ignored) {}
            super.onTaskRemoved(rootIntent);
        }

        @Override
        public void onDestroy() {
            bgServiceRunning = false;
            activeBgService = null;
            stopNativePingSseListener();
            stopNativeShiftAlertSseListener();
            try { if (bgScheduler != null) { bgScheduler.shutdownNow(); bgScheduler = null; } } catch (Exception ignored) {}
            try { heartbeatHandler.removeCallbacks(heartbeatRunnable); } catch (Exception ignored) {}

            try { if (fusedClient != null && fusedCallback != null) fusedClient.removeLocationUpdates(fusedCallback); } catch (Throwable ignored) {}
            try { if (fusedLocThread != null) { fusedLocThread.quitSafely(); fusedLocThread = null; } } catch (Throwable ignored) {}
            try { if (locMgr != null) locMgr.removeUpdates(this); } catch (Throwable ignored) {}
            try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
            try { stopForeground(true); } catch (Throwable ignored) {}
            super.onDestroy();
        }

        @Override
        public android.os.IBinder onBind(Intent intent) {
            return null;
        }
    }
}

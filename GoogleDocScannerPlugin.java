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
    private static GoogleDocScannerPlugin activeInstance;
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

    @PluginMethod
    public void requestIgnoreBatteryOptimization(PluginCall call) {
        try {
            android.content.Context ctx = getContext();
            if (ctx != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(android.content.Context.POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(ctx.getPackageName())) {
                    Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(Uri.parse("package:" + ctx.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                }
            }
            getBatteryOptimizationStatus(call);
        } catch (Exception e) {
            JSObject res = new JSObject();
            res.put("batteryOptIgnored", false);
            call.resolve(res);
        }
    }

    @PluginMethod
    public void ensureAlwaysLocationPermission(PluginCall call) {
        JSObject res = new JSObject();
        try {
            android.content.Context ctx = getContext();
            if (ctx == null) {
                res.put("granted", false);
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
                if (fine && !bg && getActivity() != null) {
                    androidx.core.app.ActivityCompat.requestPermissions(
                        getActivity(),
                        new String[]{ android.Manifest.permission.ACCESS_BACKGROUND_LOCATION },
                        44802
                    );
                } else if (!fine && getActivity() != null) {
                    androidx.core.app.ActivityCompat.requestPermissions(
                        getActivity(),
                        new String[]{
                            android.Manifest.permission.ACCESS_FINE_LOCATION,
                            android.Manifest.permission.ACCESS_COARSE_LOCATION
                        },
                        44801
                    );
                }
            } else {
                res.put("fine", fine);
                res.put("background", fine);
                res.put("granted", fine);
            }
            call.resolve(res);
        } catch (Exception e) {
            res.put("granted", false);
            call.resolve(res);
        }
    }
}



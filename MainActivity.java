package de.ricklefs.railtime;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;

import com.getcapacitor.BridgeActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BridgeActivity {
    private static final long MAX_SHARED_FILE_BYTES = 18L * 1024L * 1024L;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(GoogleDocScannerPlugin.class);
        super.onCreate(savedInstanceState);
        handleIncomingShareIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingShareIntent(intent);
    }

    private void handleIncomingShareIntent(Intent intent) {
        try {
            handleIncomingShareIntentInternal(intent);
        } catch (Throwable ignored) {}
    }

    private void handleIncomingShareIntentInternal(Intent intent) {
        if (intent == null || intent.getBooleanExtra("rt_share_consumed", false)) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;

        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri single;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                single = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            } else {
                single = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            }
            if (single != null) uris.add(single);
        } else {
            ArrayList<Uri> multi;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                multi = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            } else {
                multi = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            }
            if (multi != null) uris.addAll(multi);
        }

        if (uris.isEmpty() && intent.getClipData() != null) {
            ClipData clip = intent.getClipData();
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri cu = clip.getItemAt(i).getUri();
                if (cu != null) uris.add(cu);
            }
        }
        if (uris.isEmpty()) return;

        intent.putExtra("rt_share_consumed", true);
        final String fallbackType = intent.getType() != null ? intent.getType() : "application/pdf";
        final List<Uri> finalUris = new ArrayList<>(uris);

        new Thread(() -> {
            File dir = new File(getCacheDir(), "incoming_share");
            if (!dir.exists()) dir.mkdirs();
            ContentResolver cr = getContentResolver();
            boolean savedAny = false;
            long baseTs = System.currentTimeMillis();

            for (int i = 0; i < finalUris.size(); i++) {
                Uri u = finalUris.get(i);
                try {
                    String mime = cr.getType(u);
                    if (mime == null || mime.isEmpty() || "*/*".equals(mime)) mime = fallbackType;
                    String origName = resolveDisplayName(cr, u, mime, i);
                    if (!mime.startsWith("image/") && !"application/pdf".equalsIgnoreCase(mime)) {
                        if (origName.toLowerCase().endsWith(".pdf")) mime = "application/pdf";
                        else if (origName.toLowerCase().matches(".*\\.(jpg|jpeg|png|webp)$")) mime = "image/jpeg";
                        else continue;
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    long total = 0;
                    try (InputStream is = cr.openInputStream(u)) {
                        if (is == null) continue;
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) != -1) {
                            total += n;
                            if (total > MAX_SHARED_FILE_BYTES) break;
                            baos.write(buf, 0, n);
                        }
                    }
                    if (total == 0 || total > MAX_SHARED_FILE_BYTES) continue;

                    String safeBase = baseTs + "_" + i + "_" + origName.replaceAll("[^a-zA-Z0-9ÄÖÜäöüß._-]", "_");
                    File outData = new File(dir, safeBase + ".bin");
                    try (FileOutputStream fos = new FileOutputStream(outData)) {
                        fos.write(baos.toByteArray());
                        fos.flush();
                    }
                    File outMeta = new File(dir, safeBase + ".meta");
                    String meta = origName.replace("\n", " ") + "\n" + mime;
                    try (FileOutputStream fosM = new FileOutputStream(outMeta)) {
                        fosM.write(meta.getBytes(StandardCharsets.UTF_8));
                        fosM.flush();
                    }
                    savedAny = true;
                } catch (Exception ignored) {}
            }
            if (savedAny) {
                GoogleDocScannerPlugin.notifySharedFilesAvailable();
            }
        }).start();
    }

    private String resolveDisplayName(ContentResolver cr, Uri uri, String mime, int idx) {
        String name = null;
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (col >= 0) name = c.getString(col);
            }
        } catch (Exception ignored) {}
        if (name == null || name.trim().isEmpty()) {
            String ext = (mime != null && mime.startsWith("image/")) ? ".jpg" : ".pdf";
            name = "Geteilter_Beleg_" + (idx + 1) + ext;
        }
        return name;
    }
}

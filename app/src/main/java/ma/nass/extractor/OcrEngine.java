package ma.nass.extractor;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;

import com.googlecode.tesseract.android.TessBaseAPI;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Wraps Tesseract. Language files ship inside the app (assets/tessdata and,
 * when the build added it, assets/tessdata_best for more accurate Arabic) and
 * are copied to internal storage on first use, so everything works offline.
 * Call only from one background thread.
 */
final class OcrEngine {

    private static final String FAST_DIR = "tessdata";
    private static final String BEST_DIR = "tessdata_best";

    private final Context context;
    private TessBaseAPI tess;
    private String loadedKey;

    OcrEngine(Context context) {
        this.context = context.getApplicationContext();
    }

    /** True when the build bundled the slower, more accurate Arabic model. */
    static boolean hasBestArabic(Context context) {
        try {
            String[] names = context.getAssets().list(BEST_DIR);
            if (names != null) {
                for (String n : names) {
                    if ("ara.traineddata".equals(n)) return true;
                }
            }
        } catch (IOException ignored) {
            // treated as missing
        }
        return false;
    }

    /** Loads the given languages (for example "ara+fra"); does nothing if already loaded. */
    synchronized void prepare(String languages, boolean best) throws IOException {
        String key = languages + (best ? "|best" : "|fast");
        if (tess != null && key.equals(loadedKey)) return;
        release();

        File root = new File(context.getFilesDir(), best ? "ocr_best" : "ocr_fast");
        File dataDir = new File(root, "tessdata");
        if (!dataDir.isDirectory() && !dataDir.mkdirs()) {
            throw new IOException("Cannot create " + dataDir);
        }
        for (String code : languages.split("\\+")) {
            installModel(dataDir, code, best);
        }

        TessBaseAPI api = new TessBaseAPI();
        if (!api.init(root.getAbsolutePath(), languages, TessBaseAPI.OEM_LSTM_ONLY)) {
            api.recycle();
            throw new IOException("Tesseract init failed for " + languages);
        }
        api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO);
        tess = api;
        loadedKey = key;
    }

    /** Returns the text found in the image (may be empty). */
    synchronized String recognize(Bitmap bitmap) throws IOException {
        if (tess == null) throw new IOException("OCR engine not ready");
        tess.setImage(bitmap);
        String text = tess.getUTF8Text();
        tess.clear();
        return text == null ? "" : text;
    }

    synchronized void release() {
        if (tess != null) {
            tess.recycle();
            tess = null;
        }
        loadedKey = null;
    }

    private void installModel(File dataDir, String code, boolean best) throws IOException {
        String fileName = code + ".traineddata";
        String asset = FAST_DIR + "/" + fileName;
        if (best && assetExists(BEST_DIR, fileName)) asset = BEST_DIR + "/" + fileName;

        File target = new File(dataDir, fileName);
        if (target.length() > 0 && target.lastModified() >= appUpdateTime()) return;

        File tmp = new File(dataDir, fileName + ".tmp");
        try (InputStream in = context.getAssets().open(asset);
             OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
        }
        if (target.exists() && !target.delete()) throw new IOException("Cannot replace " + target);
        if (!tmp.renameTo(target)) throw new IOException("Cannot install " + target);
    }

    private boolean assetExists(String dir, String name) {
        try {
            String[] names = context.getAssets().list(dir);
            if (names == null) return false;
            for (String n : names) {
                if (name.equals(n)) return true;
            }
        } catch (IOException ignored) {
            // treated as missing
        }
        return false;
    }

    /** Language files copied before the last app update are copied again. */
    private long appUpdateTime() {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            return 0L;
        }
    }
}

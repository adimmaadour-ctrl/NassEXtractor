package ma.nass.extractor;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.os.ParcelFileDescriptor;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Turns PDF pages and image files into bitmaps sized well for OCR. */
final class PageSource {

    /** Scanned books read best around 300 dpi. */
    private static final float TARGET_DPI = 300f;
    /** Upper bound on the long side of a page, to stay within phone memory. */
    private static final int MAX_SIDE = 3600;
    /** Small images are enlarged up to this size: Tesseract dislikes tiny text. */
    private static final int MIN_SIDE = 1600;

    private PageSource() {
    }

    static boolean looksLikePdf(File file) {
        byte[] head = new byte[5];
        try (InputStream in = new FileInputStream(file)) {
            int n = in.read(head);
            return n == 5 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F'
                    && head[4] == '-';
        } catch (IOException e) {
            return false;
        }
    }

    static int countPdfPages(File file) throws IOException {
        try (Pdf pdf = new Pdf(file)) {
            return pdf.pageCount();
        }
    }

    static Pdf openPdf(File file) throws IOException {
        return new Pdf(file);
    }

    static final class Pdf implements Closeable {
        private final ParcelFileDescriptor fd;
        private final PdfRenderer renderer;

        Pdf(File file) throws IOException {
            fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            PdfRenderer r;
            try {
                r = new PdfRenderer(fd);
            } catch (IOException | RuntimeException e) {
                fd.close();
                throw e;
            }
            renderer = r;
        }

        int pageCount() {
            return renderer.getPageCount();
        }

        /** Renders page {@code index} (0-based) on a white background. */
        Bitmap render(int index) {
            try (PdfRenderer.Page page = renderer.openPage(index)) {
                int pw = Math.max(1, page.getWidth());
                int ph = Math.max(1, page.getHeight());
                float scale = TARGET_DPI / 72f;
                int longest = Math.max(pw, ph);
                if (longest * scale > MAX_SIDE) scale = MAX_SIDE / (float) longest;
                int w = Math.max(1, Math.round(pw * scale));
                int h = Math.max(1, Math.round(ph * scale));
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return bmp;
            }
        }

        @Override
        public void close() throws IOException {
            renderer.close();
            fd.close();
        }
    }

    /** Decodes a photo or scan, fixes its rotation and transparency, and sizes it for OCR. */
    static Bitmap loadImage(File file) throws IOException {
        String path = file.getAbsolutePath();
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new IOException("Unsupported image format");
        }

        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeFile(path, opts);
        if (bmp == null) throw new IOException("Unsupported image format");

        bmp = rotateFromExif(path, bmp);
        bmp = flattenOnWhite(bmp);

        int longest = Math.max(bmp.getWidth(), bmp.getHeight());
        if (longest > MAX_SIDE) {
            bmp = scale(bmp, MAX_SIDE / (float) longest);
        } else if (longest < MIN_SIDE) {
            bmp = scale(bmp, Math.min(2f, MIN_SIDE / (float) longest));
        }
        return bmp;
    }

    private static Bitmap rotateFromExif(String path, Bitmap bmp) {
        int degrees = 0;
        try {
            ExifInterface exif = new ExifInterface(path);
            int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) degrees = 90;
            else if (o == ExifInterface.ORIENTATION_ROTATE_180) degrees = 180;
            else if (o == ExifInterface.ORIENTATION_ROTATE_270) degrees = 270;
        } catch (IOException | RuntimeException ignored) {
            // no usable EXIF data: keep as is
        }
        if (degrees == 0) return bmp;
        Matrix m = new Matrix();
        m.postRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        if (rotated != bmp) bmp.recycle();
        return rotated;
    }

    /** Transparent pixels would read as black; paint the image onto white first. */
    private static Bitmap flattenOnWhite(Bitmap bmp) {
        if (!bmp.hasAlpha() && bmp.getConfig() == Bitmap.Config.ARGB_8888) return bmp;
        Bitmap out = Bitmap.createBitmap(bmp.getWidth(), bmp.getHeight(), Bitmap.Config.ARGB_8888);
        out.eraseColor(Color.WHITE);
        new Canvas(out).drawBitmap(bmp, 0f, 0f, null);
        bmp.recycle();
        return out;
    }

    private static Bitmap scale(Bitmap src, float factor) {
        int w = Math.max(1, Math.round(src.getWidth() * factor));
        int h = Math.max(1, Math.round(src.getHeight() * factor));
        Bitmap out = Bitmap.createScaledBitmap(src, w, h, true);
        if (out != src) src.recycle();
        return out;
    }
}

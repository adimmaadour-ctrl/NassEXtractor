package ma.nass.extractor;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 11;
    private static final int REQ_SAVE_DOCX = 12;
    private static final int REQ_SAVE_TXT = 13;

    /** The on-screen preview shows only the beginning of very long books. */
    private static final int PREVIEW_LIMIT = 40000;
    /** Larger texts can crash the clipboard; they are saved or shared as a file instead. */
    private static final int CLIPBOARD_LIMIT = 250000;

    private static final String[] LANG_CODES = {"ara", "ara+fra", "ara+eng", "fra", "eng"};
    private static final String[] LANG_LABELS = {
            "العربية", "العربية والفرنسية", "العربية والإنجليزية", "الفرنسية", "الإنجليزية"};

    private static final class PageResult {
        final int number;
        final String text;

        PageResult(int number, String text) {
            this.number = number;
            this.text = text;
        }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<PageResult> results = new ArrayList<>();
    private final StringBuilder preview = new StringBuilder();

    private OcrEngine engine;
    private SharedPreferences prefs;

    private File inputFile;
    private String inputName;
    private boolean inputIsPdf;
    private int pageCount;

    private boolean bestAvailable;
    private boolean loading;
    private boolean extracting;
    private boolean runUsesMarkers;
    private boolean previewTruncated;
    private volatile boolean cancelRequested;

    private Button btnPick, btnStart, btnStop, btnCopy, btnShare, btnSaveDocx, btnSaveTxt;
    private TextView txtFile, txtStatus, txtResult, txtPreviewNote, txtQualityNote;
    private Spinner spinLang;
    private RadioButton radioFast, radioBest;
    private LinearLayout rowRange, cardResult;
    private EditText editFrom, editTo;
    private CheckBox checkMarkers;
    private ProgressBar progress;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        engine = new OcrEngine(this);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);

        btnPick = findViewById(R.id.btnPick);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);
        btnCopy = findViewById(R.id.btnCopy);
        btnShare = findViewById(R.id.btnShare);
        btnSaveDocx = findViewById(R.id.btnSaveDocx);
        btnSaveTxt = findViewById(R.id.btnSaveTxt);
        txtFile = findViewById(R.id.txtFile);
        txtStatus = findViewById(R.id.txtStatus);
        txtResult = findViewById(R.id.txtResult);
        txtPreviewNote = findViewById(R.id.txtPreviewNote);
        txtQualityNote = findViewById(R.id.txtQualityNote);
        spinLang = findViewById(R.id.spinLang);
        radioFast = findViewById(R.id.radioFast);
        radioBest = findViewById(R.id.radioBest);
        rowRange = findViewById(R.id.rowRange);
        cardResult = findViewById(R.id.cardResult);
        editFrom = findViewById(R.id.editFrom);
        editTo = findViewById(R.id.editTo);
        checkMarkers = findViewById(R.id.checkMarkers);
        progress = findViewById(R.id.progress);

        setupOptions();

        btnPick.setOnClickListener(v -> pickFile());
        btnStart.setOnClickListener(v -> startExtraction());
        btnStop.setOnClickListener(v -> stopExtraction());
        btnCopy.setOnClickListener(v -> copyText());
        btnShare.setOnClickListener(v -> shareWord());
        btnSaveDocx.setOnClickListener(v -> askWhereToSave(true));
        btnSaveTxt.setOnClickListener(v -> askWhereToSave(false));

        updateControls();
        handleIncoming(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncoming(intent);
    }

    @Override
    public void onBackPressed() {
        if (extracting) {
            // Leaving would stop a long book halfway: keep it running instead.
            moveTaskToBack(true);
            toast(R.string.keeps_running);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        cancelRequested = true;
        worker.execute(engine::release);
        worker.shutdown();
        super.onDestroy();
    }

    private void setupOptions() {
        ArrayAdapter<String> adapter =
                new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, LANG_LABELS);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinLang.setAdapter(adapter);
        spinLang.setSelection(clamp(prefs.getInt("lang", 0), 0, LANG_CODES.length - 1));

        bestAvailable = OcrEngine.hasBestArabic(this);
        if (bestAvailable) {
            boolean best = prefs.getBoolean("best", true);
            radioBest.setChecked(best);
            radioFast.setChecked(!best);
            txtQualityNote.setText(R.string.quality_note);
        } else {
            radioBest.setEnabled(false);
            radioFast.setChecked(true);
            txtQualityNote.setText(R.string.quality_best_missing);
        }
        checkMarkers.setChecked(prefs.getBoolean("markers", true));
    }

    // ------------------------------------------------------------------ choosing a file

    private void handleIncoming(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_SEND.equals(action)) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        } else if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        }
        if (uri != null) loadFile(uri, intent.getType());
    }

    private void pickFile() {
        if (busy()) {
            toast(R.string.busy);
            return;
        }
        String[] types = {"application/pdf", "image/*"};
        Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        open.addCategory(Intent.CATEGORY_OPENABLE);
        open.setType("*/*");
        open.putExtra(Intent.EXTRA_MIME_TYPES, types);
        try {
            startActivityForResult(open, REQ_PICK);
        } catch (ActivityNotFoundException e) {
            Intent get = new Intent(Intent.ACTION_GET_CONTENT);
            get.addCategory(Intent.CATEGORY_OPENABLE);
            get.setType("*/*");
            get.putExtra(Intent.EXTRA_MIME_TYPES, types);
            try {
                startActivityForResult(Intent.createChooser(get, getString(R.string.pick_file)), REQ_PICK);
            } catch (ActivityNotFoundException e2) {
                toast(R.string.no_picker);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_PICK) {
            loadFile(uri, null);
        } else if (requestCode == REQ_SAVE_DOCX) {
            saveTo(uri, true);
        } else if (requestCode == REQ_SAVE_TXT) {
            saveTo(uri, false);
        }
    }

    private void loadFile(Uri uri, String typeHint) {
        if (busy()) {
            toast(R.string.busy);
            return;
        }
        loading = true;
        setStatus(getString(R.string.opening_file), false);
        updateControls();
        worker.execute(() -> {
            try {
                String name = displayName(uri);
                String type = getContentResolver().getType(uri);
                if (type == null) type = typeHint;

                File dir = new File(getCacheDir(), "input");
                deleteChildren(dir);
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cache");
                File copy = new File(dir, "source.bin");
                copyUri(uri, copy);

                boolean pdf = PageSource.looksLikePdf(copy) || "application/pdf".equals(type);
                int pages = pdf ? PageSource.countPdfPages(copy) : 1;
                String shownName = (name == null || name.isEmpty())
                        ? getString(R.string.unnamed_file) : name;
                ui.post(() -> onFileLoaded(copy, shownName, pdf, pages));
            } catch (Exception | OutOfMemoryError e) {
                String msg = getString(R.string.err_open) + "\n" + describe(e);
                ui.post(() -> {
                    loading = false;
                    setStatus(msg, true);
                    updateControls();
                });
            }
        });
    }

    private void onFileLoaded(File file, String name, boolean pdf, int pages) {
        loading = false;
        inputFile = file;
        inputName = name;
        inputIsPdf = pdf;
        pageCount = pages;
        clearResults();

        txtFile.setText(pdf ? fmt(R.string.file_pdf, name, pages) : fmt(R.string.file_image, name));
        rowRange.setVisibility(pdf && pages > 1 ? View.VISIBLE : View.GONE);
        editFrom.setText("1");
        editTo.setText(String.valueOf(pages));
        checkMarkers.setVisibility(pdf ? View.VISIBLE : View.GONE);
        setStatus(getString(R.string.ready_to_start), false);
        updateControls();
    }

    // ------------------------------------------------------------------ extraction

    private void startExtraction() {
        if (busy()) return;
        if (inputFile == null) {
            toast(R.string.pick_first);
            return;
        }
        int from = 1;
        int to = 1;
        if (inputIsPdf) {
            from = clamp(parseInt(editFrom.getText().toString(), 1), 1, pageCount);
            to = clamp(parseInt(editTo.getText().toString(), pageCount), 1, pageCount);
            if (from > to) {
                int t = from;
                from = to;
                to = t;
            }
            editFrom.setText(String.valueOf(from));
            editTo.setText(String.valueOf(to));
        }

        int langIndex = Math.max(0, spinLang.getSelectedItemPosition());
        String languages = LANG_CODES[langIndex];
        boolean best = radioBest.isEnabled() && radioBest.isChecked();
        prefs.edit()
                .putInt("lang", langIndex)
                .putBoolean("best", best)
                .putBoolean("markers", checkMarkers.isChecked())
                .apply();

        clearResults();
        runUsesMarkers = inputIsPdf && checkMarkers.isChecked();
        extracting = true;
        cancelRequested = false;

        final int first = from;
        final int last = to;
        final int total = last - first + 1;
        final File file = inputFile;
        final boolean pdf = inputIsPdf;
        final long started = System.currentTimeMillis();

        progress.setMax(total);
        progress.setProgress(0);
        progress.setVisibility(View.VISIBLE);
        setStatus(getString(R.string.preparing), false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateControls();

        worker.execute(() -> runExtraction(file, pdf, first, last, languages, best, started));
    }

    /** Runs on the worker thread. */
    private void runExtraction(File file, boolean pdf, int first, int last,
                               String languages, boolean best, long started) {
        final int total = last - first + 1;
        int done = 0;
        String error = null;
        try {
            engine.prepare(languages, best);
            if (pdf) {
                try (PageSource.Pdf doc = PageSource.openPdf(file)) {
                    for (int p = first; p <= last && !cancelRequested; p++) {
                        postStatus(fmt(R.string.reading_page, p, done + 1, total)
                                + remaining(started, done, total));
                        Bitmap bmp = doc.render(p - 1);
                        String text;
                        try {
                            text = engine.recognize(bmp);
                        } finally {
                            bmp.recycle();
                        }
                        done++;
                        postPage(p, text, done);
                    }
                }
            } else {
                postStatus(getString(R.string.reading_image));
                Bitmap bmp = PageSource.loadImage(file);
                String text;
                try {
                    text = engine.recognize(bmp);
                } finally {
                    bmp.recycle();
                }
                done = 1;
                postPage(1, text, done);
            }
        } catch (OutOfMemoryError e) {
            error = getString(R.string.err_memory);
        } catch (Exception e) {
            error = getString(R.string.err_ocr) + "\n" + describe(e);
        }

        final String err = error;
        final int finished = done;
        final boolean cancelled = cancelRequested;
        final long elapsed = System.currentTimeMillis() - started;
        ui.post(() -> onExtractionEnded(finished, total, cancelled, err, elapsed));
    }

    private void postStatus(String message) {
        ui.post(() -> setStatus(message, false));
    }

    private void postPage(int pageNumber, String text, int done) {
        ui.post(() -> {
            results.add(new PageResult(pageNumber, text));
            progress.setProgress(done);
            appendPreview(pageNumber, text);
        });
    }

    private void appendPreview(int pageNumber, String text) {
        if (preview.length() >= PREVIEW_LIMIT) {
            previewTruncated = true;
            return;
        }
        if (preview.length() > 0) preview.append("\n\n");
        if (runUsesMarkers) preview.append(fmt(R.string.page_marker, pageNumber)).append('\n');
        preview.append(text.trim());
        if (preview.length() > PREVIEW_LIMIT) {
            preview.setLength(PREVIEW_LIMIT);
            preview.append(" …");
            previewTruncated = true;
        }
        txtResult.setText(preview.toString());
        cardResult.setVisibility(View.VISIBLE);
    }

    private void stopExtraction() {
        if (!extracting) return;
        cancelRequested = true;
        btnStop.setEnabled(false);
        setStatus(getString(R.string.stopping), false);
    }

    private void onExtractionEnded(int finished, int total, boolean cancelled, String error,
                                   long elapsedMs) {
        extracting = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progress.setVisibility(View.GONE);

        boolean noText = fullText().trim().isEmpty();
        if (error != null) {
            setStatus(error, true);
        } else if (cancelled && finished < total) {
            setStatus(fmt(R.string.stopped, finished, total), false);
        } else if (noText) {
            setStatus(getString(R.string.no_text_found), true);
        } else if (inputIsPdf) {
            setStatus(fmt(R.string.finished_pages, finished, duration(elapsedMs)), false);
        } else {
            setStatus(fmt(R.string.finished_image, duration(elapsedMs)), false);
        }

        cardResult.setVisibility(noText ? View.GONE : View.VISIBLE);
        txtPreviewNote.setVisibility(previewTruncated ? View.VISIBLE : View.GONE);
        updateControls();
    }

    private void clearResults() {
        results.clear();
        preview.setLength(0);
        previewTruncated = false;
        txtResult.setText("");
        cardResult.setVisibility(View.GONE);
        txtPreviewNote.setVisibility(View.GONE);
    }

    // ------------------------------------------------------------------ using the text

    private String fullText() {
        StringBuilder sb = new StringBuilder();
        for (PageResult r : results) {
            if (sb.length() > 0) sb.append("\n\n");
            if (runUsesMarkers) sb.append(fmt(R.string.page_marker, r.number)).append('\n');
            sb.append(r.text.trim());
        }
        return sb.toString();
    }

    private void writeDocx(OutputStream out, List<PageResult> pages, boolean markers)
            throws IOException {
        List<String> texts = new ArrayList<>();
        List<String> marks = markers ? new ArrayList<>() : null;
        for (PageResult r : pages) {
            texts.add(r.text);
            if (marks != null) marks.add(fmt(R.string.page_marker, r.number));
        }
        DocxWriter.write(out, texts, marks);
    }

    private void copyText() {
        String text = fullText();
        if (text.trim().isEmpty()) {
            toast(R.string.nothing_to_copy);
            return;
        }
        if (text.length() > CLIPBOARD_LIMIT) {
            toast(R.string.too_long_to_copy);
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text));
        if (Build.VERSION.SDK_INT < 33) toast(R.string.copied); // newer Android shows its own notice
    }

    private void shareWord() {
        if (results.isEmpty() || busy()) return;
        final List<PageResult> pages = new ArrayList<>(results);
        final boolean markers = runUsesMarkers;
        final String base = baseName();
        worker.execute(() -> {
            try {
                File dir = new File(getCacheDir(), "shared");
                deleteChildren(dir);
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cache");
                File out = new File(dir, base + ".docx");
                try (OutputStream os = new FileOutputStream(out)) {
                    writeDocx(os, pages, markers);
                }
                ui.post(() -> {
                    Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", out);
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType(DocxWriter.MIME);
                    send.putExtra(Intent.EXTRA_STREAM, uri);
                    send.setClipData(ClipData.newRawUri(base, uri));
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivity(Intent.createChooser(send, getString(R.string.share_title)));
                    } catch (ActivityNotFoundException e) {
                        toast(R.string.no_share_app);
                    }
                });
            } catch (Exception e) {
                String msg = getString(R.string.err_save) + ": " + describe(e);
                ui.post(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
            }
        });
    }

    private void askWhereToSave(boolean docx) {
        if (results.isEmpty() || busy()) return;
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        create.addCategory(Intent.CATEGORY_OPENABLE);
        create.setType(docx ? DocxWriter.MIME : "text/plain");
        create.putExtra(Intent.EXTRA_TITLE, baseName() + (docx ? ".docx" : ".txt"));
        try {
            startActivityForResult(create, docx ? REQ_SAVE_DOCX : REQ_SAVE_TXT);
        } catch (ActivityNotFoundException e) {
            toast(R.string.no_picker);
        }
    }

    private void saveTo(Uri uri, boolean docx) {
        final List<PageResult> pages = new ArrayList<>(results);
        final boolean markers = runUsesMarkers;
        final String text = docx ? null : fullText();
        worker.execute(() -> {
            String msg;
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("no output stream");
                if (docx) {
                    writeDocx(os, pages, markers);
                } else {
                    os.write(text.getBytes(StandardCharsets.UTF_8));
                }
                msg = getString(R.string.saved);
            } catch (Exception e) {
                msg = getString(R.string.err_save) + ": " + describe(e);
            }
            final String shown = msg;
            ui.post(() -> Toast.makeText(this, shown, Toast.LENGTH_LONG).show());
        });
    }

    // ------------------------------------------------------------------ small helpers

    private boolean busy() {
        return loading || extracting;
    }

    private void updateControls() {
        boolean busy = busy();
        boolean hasResults = !results.isEmpty();

        btnPick.setEnabled(!busy);
        btnStart.setVisibility(extracting ? View.GONE : View.VISIBLE);
        btnStart.setEnabled(!busy && inputFile != null);
        btnStop.setVisibility(extracting ? View.VISIBLE : View.GONE);
        btnStop.setEnabled(extracting && !cancelRequested);

        spinLang.setEnabled(!busy);
        radioFast.setEnabled(!busy);
        radioBest.setEnabled(!busy && bestAvailable);
        editFrom.setEnabled(!busy);
        editTo.setEnabled(!busy);
        checkMarkers.setEnabled(!busy);

        boolean canUse = hasResults && !busy;
        btnCopy.setEnabled(canUse);
        btnShare.setEnabled(canUse);
        btnSaveDocx.setEnabled(canUse);
        btnSaveTxt.setEnabled(canUse);
    }

    private void setStatus(String message, boolean isError) {
        txtStatus.setText(message);
        txtStatus.setTextColor(getColor(isError ? R.color.error : R.color.ink_soft));
        txtStatus.setVisibility(View.VISIBLE);
    }

    private void toast(int resId) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show();
    }

    /** Formats with Western digits whatever the phone's language. */
    private String fmt(int resId, Object... args) {
        return String.format(Locale.US, getString(resId), args);
    }

    private String remaining(long started, int done, int total) {
        if (done == 0 || done >= total) return "";
        long perPage = (System.currentTimeMillis() - started) / done;
        long left = perPage * (total - done) / 1000;
        if (left < 60) return getString(R.string.eta_under_minute);
        return fmt(R.string.eta_minutes, (left + 59) / 60);
    }

    private String duration(long ms) {
        long s = Math.max(1, Math.round(ms / 1000.0));
        if (s < 60) return fmt(R.string.duration_seconds, s);
        return fmt(R.string.duration_minutes, s / 60, s % 60);
    }

    private String baseName() {
        String name = inputName == null ? "" : inputName;
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        if (name.length() > 80) name = name.substring(0, 80).trim();
        return name.isEmpty() ? getString(R.string.default_file_name) : name;
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) {
                    String n = c.getString(i);
                    if (n != null && !n.isEmpty()) return n;
                }
            }
        } catch (Exception ignored) {
            // fall back to the last path segment
        }
        return uri.getLastPathSegment();
    }

    private void copyUri(Uri uri, File dest) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(dest)) {
            if (in == null) throw new IOException("Cannot read the file");
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
        }
    }

    private static void deleteChildren(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) deleteChildren(f);
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static String describe(Throwable e) {
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? e.getClass().getSimpleName() : m;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}

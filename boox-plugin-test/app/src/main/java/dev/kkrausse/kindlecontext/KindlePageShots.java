package dev.kkrausse.kindlecontext;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Kindle screenshot mode. While Kindle shows a page, a screenshot is taken once a page turn settles
 * (or every FALLBACK_MS when Kindle sends no events) and kept only if a small thumbnail differs from
 * the last kept page. Nothing is read while reading; on K the kept pages and the current page go
 * through on-device text recognition (ML Kit, offline) and become the usual page history.
 */
final class KindlePageShots {
    private static final String TAG = "KindleContext";
    /** Earlier pages kept besides the latest one. */
    private static final int EARLIER_PAGES = 5;
    private static final long SETTLE_MS = 900;
    private static final long FALLBACK_MS = 10_000;
    /** After pressing Copy, let Kindle's selection toolbar close before the screenshot. */
    private static final long COPY_CLEAR_MS = 400;
    private static final int THUMB_WIDTH = 48;
    private static final int THUMB_HEIGHT = 96;
    /** A cell differs when its brightness moves by this much (0-255). */
    private static final int CELL_DIFFERENCE = 12;
    /** Pages differ when this share of cells differ (the status-bar clock alone stays below it). */
    private static final double CHANGED_SHARE = 0.02;

    private static final class Page {
        final Bitmap bitmap;
        final int[] thumb;

        Page(Bitmap bitmap, int[] thumb) {
            this.bitmap = bitmap;
            this.thumb = thumb;
        }
    }

    private interface ShotResult {
        void done(Page page, String problem);
    }

    private final KindleAccessibilityService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Page> pages = new ArrayDeque<>();
    private final Runnable settledShot = this::keepCurrentPage;
    private TextRecognizer recognizer;
    private boolean shooting;
    private long lastShotAt;

    KindlePageShots(KindleAccessibilityService service) {
        this.service = service;
    }

    void onKindleEvent(AccessibilityEvent event) {
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence name = event.getClassName();
            String className = name == null ? "" : name.toString();
            if (className.endsWith("Activity") && !className.contains("Reader")) {
                clear("Kindle left the reader (" + className + ")");
                service.forgetKindleBook();
                return;
            }
        }
        main.removeCallbacks(settledShot);
        main.postDelayed(settledShot, SETTLE_MS);
    }

    /** Called by the service's poll while Kindle is in front. */
    void poll() {
        AccessibilityNodeInfo root = service.kindleReaderRoot();
        if (root != null) {
            service.readKindleTitle(root);
        }
        if (SystemClock.elapsedRealtime() - lastShotAt >= FALLBACK_MS) {
            keepCurrentPage();
        }
    }

    void clear(String reason) {
        main.removeCallbacks(settledShot);
        if (!pages.isEmpty()) {
            Log.i(TAG, "Dropped " + pages.size() + " Kindle page shots: " + reason);
        }
        for (Page page : pages) {
            page.bitmap.recycle();
        }
        pages.clear();
    }

    private void keepCurrentPage() {
        AccessibilityNodeInfo root = service.kindleReaderRoot();
        if (root == null || !service.showsKindlePage(root) || !screenOn()) {
            return;
        }
        shoot(false, (page, problem) -> {
            if (page != null) {
                keep(page);
            }
        });
    }

    private void keep(Page page) {
        Page last = pages.peekLast();
        if (last != null && same(last.thumb, page.thumb)) {
            page.bitmap.recycle();
            return;
        }
        pages.addLast(page);
        while (pages.size() > EARLIER_PAGES + 1) {
            pages.removeFirst().bitmap.recycle();
        }
        Log.i(TAG, "Kept Kindle page shot (" + pages.size() + " kept)");
    }

    /** K over Kindle: Copy was already pressed (or not); read the kept pages and the current one. */
    void readOnPress(boolean copied) {
        long started = SystemClock.elapsedRealtime();
        main.removeCallbacks(settledShot);
        main.postDelayed(() -> shoot(true, (current, problem) -> {
            List<Bitmap> earlier = new ArrayList<>();
            for (Page page : pages) {
                earlier.add(page.bitmap);
            }
            // The latest kept page is usually the page on screen now.
            if (current != null && !pages.isEmpty() && same(pages.peekLast().thumb, current.thumb)) {
                earlier.remove(earlier.size() - 1);
            }
            List<Bitmap> all = new ArrayList<>(earlier);
            if (current != null) {
                all.add(current.bitmap);
            }
            List<Task<Text>> reads = new ArrayList<>();
            for (Bitmap bitmap : all) {
                reads.add(recognizer().process(InputImage.fromBitmap(bitmap, 0)));
            }
            Tasks.whenAllComplete(reads).addOnCompleteListener(service.getMainExecutor(), done -> {
                List<String> texts = new ArrayList<>();
                for (Task<Text> read : reads) {
                    texts.add(read.isSuccessful() ? PageText.fromBlocks(read.getResult().getTextBlocks()) : "");
                }
                String currentText = current == null ? "" : texts.remove(texts.size() - 1);
                List<String> earlierTexts = distinctPages(texts, currentText);
                int words = countWords(currentText);
                for (String text : earlierTexts) {
                    words += countWords(text);
                }
                Log.i(TAG, "K over Kindle: read " + earlierTexts.size() + " earlier pages + "
                        + (current == null ? "no current page" : "the current page") + ", "
                        + words + " words in " + (SystemClock.elapsedRealtime() - started) + " ms");
                if (current != null) {
                    keep(current);
                }
                service.finishKindlePress(currentText, earlierTexts, copied, problem);
            });
        }), copied ? COPY_CLEAR_MS : 0);
    }

    /** Drops empty pages and repeats (the same page shot twice, e.g. before and after a highlight). */
    private static List<String> distinctPages(List<String> earlier, String current) {
        List<String> kept = new ArrayList<>();
        String next = current;
        for (int i = earlier.size() - 1; i >= 0; i--) {
            String text = earlier.get(i);
            if (text.isEmpty() || !next.isEmpty() && SnapshotContinuity.overlaps(text, next)) {
                continue;
            }
            kept.add(0, text);
            next = text;
        }
        return kept;
    }

    private void shoot(boolean retry, ShotResult result) {
        if (shooting) {
            if (retry) {
                main.postDelayed(() -> shoot(false, result), 500);
            } else {
                result.done(null, "a screenshot was already in progress");
            }
            return;
        }
        shooting = true;
        lastShotAt = SystemClock.elapsedRealtime();
        service.takeScreenshot(Display.DEFAULT_DISPLAY, service.getMainExecutor(),
                new AccessibilityService.TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(AccessibilityService.ScreenshotResult screenshot) {
                        shooting = false;
                        HardwareBuffer buffer = screenshot.getHardwareBuffer();
                        Bitmap wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.getColorSpace());
                        Bitmap bitmap = wrapped == null ? null
                                : wrapped.copy(Bitmap.Config.ARGB_8888, false);
                        buffer.close();
                        if (bitmap == null) {
                            result.done(null, "the screenshot could not be read");
                            return;
                        }
                        result.done(new Page(bitmap, thumbnail(bitmap)), "");
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        shooting = false;
                        if (retry && errorCode
                                == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            main.postDelayed(() -> shoot(false, result), 500);
                            return;
                        }
                        Log.w(TAG, "Kindle screenshot failed (error " + errorCode + ")");
                        result.done(null, "screenshot failed (error " + errorCode + ")");
                    }
                });
    }

    private TextRecognizer recognizer() {
        if (recognizer == null) {
            recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        }
        return recognizer;
    }

    private boolean screenOn() {
        PowerManager power = service.getSystemService(PowerManager.class);
        return power == null || power.isInteractive();
    }

    private static int[] thumbnail(Bitmap bitmap) {
        Bitmap small = Bitmap.createScaledBitmap(bitmap, THUMB_WIDTH, THUMB_HEIGHT, true);
        int[] pixels = new int[THUMB_WIDTH * THUMB_HEIGHT];
        small.getPixels(pixels, 0, THUMB_WIDTH, 0, 0, THUMB_WIDTH, THUMB_HEIGHT);
        small.recycle();
        for (int i = 0; i < pixels.length; i++) {
            int color = pixels[i];
            pixels[i] = (((color >> 16) & 0xff) * 30 + ((color >> 8) & 0xff) * 59
                    + (color & 0xff) * 11) / 100;
        }
        return pixels;
    }

    private static boolean same(int[] first, int[] second) {
        int changed = 0;
        for (int i = 0; i < first.length; i++) {
            if (Math.abs(first[i] - second[i]) > CELL_DIFFERENCE) {
                changed++;
            }
        }
        return changed < first.length * CHANGED_SHARE;
    }

    private static int countWords(String text) {
        String trimmed = text.trim();
        return trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
    }
}

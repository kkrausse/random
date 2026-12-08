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

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Kindle screenshot mode. While Kindle shows a page, a screenshot is taken once a page turn settles
 * (or every FALLBACK_MS when Kindle sends no events). If a small thumbnail differs from the last
 * page, it is read at once by on-device text recognition (ML Kit, offline) and only the text is kept.
 * A read that shares a run of words with the last page is the same page (e.g. after a highlight) and
 * replaces it. On K the kept texts become the usual page history; a screenshot is taken first only
 * when the screen changed since the last read, and always before Copy (Copy shows a notice).
 */
final class KindlePageShots {
    private static final String TAG = "KindleContext";
    /** Words of page text kept (the prompt's context window is taken from these). */
    private static final int MAX_WORDS = KindleAccessibilityService.MAX_CONTEXT_WORDS;
    private static final long SETTLE_MS = 900;
    private static final long FALLBACK_MS = 10_000;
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
    /** Page texts, oldest first; the last is the page most recently on screen. */
    private final ArrayDeque<String> texts = new ArrayDeque<>();
    private final Runnable settledShot = this::keepCurrentPage;
    private TextRecognizer recognizer;
    private boolean shooting;
    private long lastShotAt;
    /** Thumbnail of the last page read, to skip screenshots of an unchanged screen. */
    private int[] lastThumb;
    /** The screen changed (an event) since the last screenshot. */
    private boolean changed;
    /** Reads run one at a time so pages are kept in order. */
    private final ArrayDeque<Runnable> readQueue = new ArrayDeque<>();
    private boolean reading;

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
        changed = true;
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
        if (!texts.isEmpty()) {
            Log.i(TAG, "Dropped " + texts.size() + " Kindle pages: " + reason);
        }
        texts.clear();
        lastThumb = null;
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
        if (lastThumb != null && same(lastThumb, page.thumb)) {
            page.bitmap.recycle();
            return;
        }
        lastThumb = page.thumb;
        read(page.bitmap, text -> {
            if (text.isEmpty()) {
                return;
            }
            String last = texts.peekLast();
            if (last != null && (last.equals(text) || SnapshotContinuity.overlaps(last, text))) {
                // The same page again. A highlight's toolbar covers lines, so keep the fuller read.
                if (countWords(text) <= countWords(last)) {
                    Log.i(TAG, "Same Kindle page; kept the earlier, fuller read");
                    return;
                }
                texts.removeLast();
            }
            texts.addLast(text);
            int words = 0;
            for (String kept : texts) {
                words += countWords(kept);
            }
            while (texts.size() > 1 && words - countWords(texts.peekFirst()) >= MAX_WORDS) {
                words -= countWords(texts.removeFirst());
            }
            Log.i(TAG, "Read Kindle page: " + countWords(text) + " words (" + texts.size()
                    + " pages, " + words + " words kept)");
        });
    }

    private interface TextResult {
        void done(String text);
    }

    /** Reads a screenshot into page text, one at a time, then recycles it. */
    private void read(Bitmap bitmap, TextResult result) {
        readQueue.addLast(() -> {
            long started = SystemClock.elapsedRealtime();
            recognizer().process(InputImage.fromBitmap(bitmap, 0))
                    .addOnCompleteListener(service.getMainExecutor(), task -> {
                        bitmap.recycle();
                        String text = task.isSuccessful()
                                ? PageText.fromBlocks(task.getResult().getTextBlocks()) : "";
                        if (!task.isSuccessful()) {
                            Log.w(TAG, "Text recognition failed: " + task.getException());
                        }
                        Log.d(TAG, "Text recognition " + (SystemClock.elapsedRealtime() - started) + " ms");
                        result.done(text);
                        nextRead();
                    });
        });
        startReads();
    }

    /** Runs {@code action} once the reads queued before it are done. */
    private void afterReads(Runnable action) {
        readQueue.addLast(() -> {
            action.run();
            nextRead();
        });
        startReads();
    }

    private void startReads() {
        if (!reading) {
            nextRead();
        }
    }

    private void nextRead() {
        Runnable next = readQueue.pollFirst();
        reading = next != null;
        if (next != null) {
            next.run();
        }
    }

    /**
     * K over Kindle, before Copy is pressed. If the screen changed since the last screenshot, one is
     * taken now (Copy would put a notice on screen) and read; then the kept pages are handed over.
     * {@code copy} presses Copy and says whether it did.
     */
    void readOnPress(java.util.function.BooleanSupplier copy) {
        long started = SystemClock.elapsedRealtime();
        main.removeCallbacks(settledShot);
        if (!changed && !texts.isEmpty()) {
            finish(copy.getAsBoolean(), "", started);
            return;
        }
        shoot(true, (current, problem) -> {
            boolean copied = copy.getAsBoolean();
            if (current == null) {
                finish(copied, problem, started);
                return;
            }
            keep(current);
            // keep() queued the read (or skipped an unchanged page); finish once it is done.
            afterReads(() -> finish(copied, "", started));
        });
    }

    private void finish(boolean copied, String problem, long started) {
        List<String> earlier = new ArrayList<>(texts);
        String current = earlier.isEmpty() ? "" : earlier.remove(earlier.size() - 1);
        Log.i(TAG, "K over Kindle: " + earlier.size() + " earlier pages + current page ("
                + countWords(current) + " words) in " + (SystemClock.elapsedRealtime() - started) + " ms");
        service.finishKindlePress(current, earlier, copied, problem);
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
        changed = false;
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

package dev.kkrausse.kindlecontext;

import android.accessibilityservice.AccessibilityButtonController;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Spanned;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class KindleAccessibilityService extends AccessibilityService {
    public static final String KINDLE_PACKAGE = "com.amazon.kindle";
    public static final String SUBSTACK_PACKAGE = "com.substack.app";
    public static final String CHROME_PACKAGE = "com.android.chrome";
    public static final String PREFS = "capture";
    public static final String CURRENT_TEXT_KEY = "current_text_v2";
    public static final String PREVIOUS_TEXT_KEY = "previous_text_v2";
    public static final String HISTORY_TEXT_KEY = "page_history_v1";
    public static final String SELECTED_TEXT_KEY = "selected_text_v1";
    public static final String EVENT_KEY = "latest_event";
    public static final String SOURCE_PACKAGE_KEY = "source_package_v1";
    public static final String SOURCE_LABEL_KEY = "source_label_v1";
    public static final String SOURCE_TITLE_KEY = "source_title_v1";
    public static final String SOURCE_AUTHOR_KEY = "source_author_v1";
    public static final String SOURCE_DOCUMENT_KEY = "source_document_v1";
    public static final String READ_CLIPBOARD_EXTRA = "read_clipboard";
    /** How Kindle pages are read; set in the app's Settings. Kindle must be reopened after a change. */
    public static final String KINDLE_MODE_KEY = "kindle_capture_mode_v1";
    public static final String KINDLE_MODE_SCREEN_READER = "screen_reader";
    public static final String KINDLE_MODE_SCREENSHOTS = "screenshots";

    private static final String TAG = "KindleContext";
    private static final String LEGACY_TEXT_KEY = "latest_text";
    private static final String TREE_DUMP_FILE = "reading-accessibility-tree.txt";
    private static final String EVENT_DUMP_FILE = "reading-accessibility-events.txt";
    private static final long TEXT_POLL_MS = 1500;
    private static final long COPY_SETTLE_MS = 250;
    public static final int MAX_CONTEXT_WORDS = 5_000;

    private static final class ReadingSource {
        final String packageName;
        final String label;
        final String copyAction;
        final boolean cacheTransientCopy;

        ReadingSource(String packageName, String label, String copyAction,
                boolean cacheTransientCopy) {
            this.packageName = packageName;
            this.label = label;
            this.copyAction = copyAction;
            this.cacheTransientCopy = cacheTransientCopy;
        }
    }

    // Adding another reader should only require a source profile unless its UI needs a new strategy.
    private static final List<ReadingSource> READING_SOURCES = List.of(
            new ReadingSource(KINDLE_PACKAGE, "Kindle", "Copy", false),
            new ReadingSource(SUBSTACK_PACKAGE, "Substack", "Copy", true),
            // Chrome has its own path, captureChrome; only K reads it.
            new ReadingSource(CHROME_PACKAGE, "Chrome", "Copy", true));

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable settledCapture = this::captureCurrentTree;
    private final Runnable textPoll = new Runnable() {
        @Override
        public void run() {
            ReadingSource source = activeSource();
            if (source != null && KINDLE_PACKAGE.equals(source.packageName) && kindleShots != null) {
                kindleShots.poll();
            } else if (source != null && !CHROME_PACKAGE.equals(source.packageName)) {
                captureCurrentTree();
            }
            mainHandler.postDelayed(this, TEXT_POLL_MS);
        }
    };

    // Full accessibility-tree dumps for debugging capture; slow on long pages and they store prose.
    private static final boolean WRITE_TREE_DIAGNOSTICS = false;
    private static final long BUTTON_DEBOUNCE_MS = 1_500;
    private static final long SETTLE_CAPTURE_MS = 800;
    private long lastButtonClick;
    // When the poll last read prose from the reader on screen (0: not since the service started).
    private long lastProseCaptureAt;
    private static final long FRESH_CONTEXT_MS = 10_000;
    private AccessibilityButtonController accessibilityButtonController;
    private AccessibilityButtonController.AccessibilityButtonCallback accessibilityButtonCallback;
    private AccessibilityNodeInfo pendingCopyAction;
    private String pendingCopyPackage;
    /** Non-null in screenshot mode: Kindle pages are kept as screenshots instead of tree text. */
    private KindlePageShots kindleShots;
    private final SharedPreferences.OnSharedPreferenceChangeListener modeListener =
            (preferences, key) -> {
                if (KINDLE_MODE_KEY.equals(key)) {
                    applyKindleMode();
                }
            };

    private static final class MetadataCandidate {
        String title = "";
        String author = "";
    }

    @Override
    protected void onServiceConnected() {
        migrateCapturedProse();
        // Android can connect the same service instance again (for example after the capture setup
        // is updated). Without this, every connection added another click handler and text poll,
        // so one K press ran the whole capture several times.
        if (accessibilityButtonController != null && accessibilityButtonCallback != null) {
            accessibilityButtonController.unregisterAccessibilityButtonCallback(accessibilityButtonCallback);
        }
        mainHandler.removeCallbacks(textPoll);
        accessibilityButtonController = getAccessibilityButtonController();
        accessibilityButtonCallback = new AccessibilityButtonController.AccessibilityButtonCallback() {
            @Override
            public void onClicked(AccessibilityButtonController controller) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastButtonClick < BUTTON_DEBOUNCE_MS) {
                    return;
                }
                lastButtonClick = now;
                AccessibilityNodeInfo root = readingRoot();
                ReadingSource source = sourceFor(root == null ? null : root.getPackageName());
                if (source == null) {
                    StringBuilder windows = new StringBuilder();
                    for (AccessibilityWindowInfo window : getWindows()) {
                        AccessibilityNodeInfo windowRoot = window.getRoot();
                        windows.append(" [type=").append(window.getType())
                                .append(" active=").append(window.isActive())
                                .append(" focused=").append(window.isFocused())
                                .append(" pkg=").append(windowRoot == null ? "no-root" : windowRoot.getPackageName())
                                .append(']');
                    }
                    Log.i(TAG, "No capturable foreground app; active root="
                            + (root == null ? "null" : root.getPackageName()) + " windows:" + windows);
                    return;
                }
                if (WRITE_TREE_DIAGNOSTICS) {
                    dumpCurrentTree();
                }
                mainHandler.removeCallbacks(settledCapture);
                if (CHROME_PACKAGE.equals(source.packageName)) {
                    captureChrome(source, root);
                    return;
                }
                if (KINDLE_PACKAGE.equals(source.packageName) && kindleShots != null) {
                    prepareSource(source);
                    boolean copied = pressCopy(source, root);
                    kindleShots.readOnPress(copied);
                    return;
                }
                captureCurrentTree(source, root, true);
                captureSelectedText(source, root);
                if (!copySelection(source, root)) {
                    openCaptureActivity(false);
                }
            }

            @Override
            public void onAvailabilityChanged(
                    AccessibilityButtonController controller, boolean available) {
                Log.i(TAG, "Accessibility button available=" + available);
            }
        };
        accessibilityButtonController.registerAccessibilityButtonCallback(accessibilityButtonCallback);
        getSharedPreferences(PREFS, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(modeListener);
        getSharedPreferences(PREFS, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(modeListener);
        applyKindleMode();
        mainHandler.post(textPoll);
        Log.i(TAG, "Text-only service connected; use K to inspect captured prose");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        CharSequence packageName = event.getPackageName();
        ReadingSource source = sourceFor(packageName);
        if (source == null) {
            return;
        }

        if (CHROME_PACKAGE.equals(source.packageName)) {
            // Chrome's selection toolbar can close when K is pressed, so remember its Copy button
            // when it appears. Look only near the event's source: it is the toolbar, and a page
            // element's subtree can be thousands of nodes.
            AccessibilityNodeInfo eventSource = event.getSource();
            AccessibilityNodeInfo copy = eventSource == null ? null
                    : findAction(eventSource, source.copyAction, 3);
            if (copy != null) {
                clearPendingCopyAction();
                pendingCopyAction = AccessibilityNodeInfo.obtain(copy);
                pendingCopyPackage = CHROME_PACKAGE;
            }
            return;
        }
        cacheCopyAction(event, source);
        cacheSourceMetadata(event, source);
        if (KINDLE_PACKAGE.equals(source.packageName) && kindleShots != null) {
            kindleShots.onKindleEvent(event);
            return;
        }
        if (WRITE_TREE_DIAGNOSTICS) {
            String eventDescription = AccessibilityEvent.eventTypeToString(event.getEventType())
                    + " class=" + event.getClassName()
                    + " text=" + event.getText()
                    + " description=" + event.getContentDescription();
            Log.i(TAG, eventDescription);
            appendEventDump(event);
            getSharedPreferences(PREFS, MODE_PRIVATE)
                    .edit()
                    .putString(EVENT_KEY, eventDescription)
                    .apply();
        }
        // Captured once a page turn settles, which builds the earlier-pages history.
        mainHandler.removeCallbacks(settledCapture);
        mainHandler.postDelayed(settledCapture, SETTLE_CAPTURE_MS);
    }

    @Override
    public void onInterrupt() {
    }

    private int collectText(AccessibilityNodeInfo node, Set<String> pieces, Rect screenBounds,
            boolean pruneOffscreen) {
        int count = 1;
        Rect nodeBounds = new Rect();
        node.getBoundsInScreen(nodeBounds);
        boolean onScreen = !nodeBounds.isEmpty() && Rect.intersects(screenBounds, nodeBounds);
        if (onScreen) {
            addText(node.getText(), pieces, false);
            addText(node.getContentDescription(), pieces, true);
        } else if (pruneOffscreen) {
            // A web element's box contains its children, so nothing below an off-screen element is
            // visible. Chrome reports off-screen elements with empty bounds. Every child fetch is a
            // round trip into the browser (2.7 s for a 3,300-node page when Chrome had not cached it).
            return count;
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                count += collectText(child, pieces, screenBounds, pruneOffscreen);
            }
        }
        return count;
    }

    private void addText(CharSequence value, Set<String> pieces, boolean requireProse) {
        if (value == null) {
            return;
        }
        String text = value.toString().trim();
        if (!text.isEmpty() && (!requireProse || looksLikeProseFragment(text))) {
            pieces.add(text);
        }
    }

    private boolean looksLikeProseFragment(String text) {
        int spaces = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                spaces++;
            }
        }
        return text.length() >= 80 && spaces >= 10;
    }

    private void collectSelectedText(AccessibilityNodeInfo node, Set<String> pieces) {
        CharSequence text = node.getText();
        int start = node.getTextSelectionStart();
        int end = node.getTextSelectionEnd();
        if (text != null && start >= 0 && end > start && end <= text.length()) {
            String selected = text.subSequence(start, end).toString().trim();
            if (!selected.isEmpty()) {
                pieces.add(selected);
            }
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectSelectedText(child, pieces);
            }
        }
    }

    private void captureSelectedText(ReadingSource source, AccessibilityNodeInfo root) {
        prepareSource(source);
        Set<String> pieces = new LinkedHashSet<>();
        collectSelectedText(root, pieces);
        String selected = String.join("\n\n", pieces).trim();
        getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putString(SELECTED_TEXT_KEY, selected)
                .apply();
        Log.i(TAG, selected.isEmpty()
                ? source.label + " exposed no text selection offsets"
                : "Captured " + selected.length() + " selected characters");
    }

    private boolean copySelection(ReadingSource source, AccessibilityNodeInfo root) {
        if (!pressCopy(source, root)) {
            return false;
        }
        mainHandler.postDelayed(() -> openCaptureActivity(true), COPY_SETTLE_MS);
        return true;
    }

    /** Presses the reader's own Copy for the current selection; the app reads the clipboard. */
    private boolean pressCopy(ReadingSource source, AccessibilityNodeInfo root) {
        if (source.copyAction == null) {
            return false;
        }

        if (source.packageName.equals(pendingCopyPackage) && pendingCopyAction != null) {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.clearPrimaryClip();
            boolean copied = pendingCopyAction.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            clearPendingCopyAction();
            if (copied) {
                Log.i(TAG, "Invoked cached " + source.label + " Copy action");
                return true;
            }
            Log.i(TAG, source.label + " cached Copy action was no longer valid");
        }
        AccessibilityNodeInfo copy = findAction(root, source.copyAction);
        if (copy == null) {
            // Chrome's selection toolbar can be a separate accessibility window.
            for (AccessibilityWindowInfo window : getWindows()) {
                AccessibilityNodeInfo windowRoot = window.getRoot();
                if (windowRoot != null && windowRoot.getPackageName() != null
                        && (source.packageName.contentEquals(windowRoot.getPackageName())
                        || "android".contentEquals(windowRoot.getPackageName())
                        && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION)) {
                    copy = findAction(windowRoot, source.copyAction);
                    if (copy != null) {
                        break;
                    }
                }
            }
        }
        if (copy == null) {
            Log.i(TAG, source.label + " did not expose a " + source.copyAction + " action");
            return false;
        }
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.clearPrimaryClip();
        if (!copy.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.w(TAG, source.label + " exposed " + source.copyAction
                    + " but rejected ACTION_CLICK");
            return false;
        }
        return true;
    }

    private void cacheCopyAction(AccessibilityEvent event, ReadingSource source) {
        AccessibilityNodeInfo eventSource = event.getSource();
        if (eventSource == null || !source.cacheTransientCopy || source.copyAction == null) {
            return;
        }
        AccessibilityNodeInfo copy = findAction(eventSource, source.copyAction);
        if (copy != null) {
            clearPendingCopyAction();
            pendingCopyAction = AccessibilityNodeInfo.obtain(copy);
            pendingCopyPackage = source.packageName;
            Log.i(TAG, "Cached " + source.label + " Copy action from accessibility event");
        }
    }

    private void clearPendingCopyAction() {
        if (pendingCopyAction != null) {
            pendingCopyAction.recycle();
            pendingCopyAction = null;
        }
        pendingCopyPackage = null;
    }

    private void cacheSourceMetadata(AccessibilityEvent event, ReadingSource source) {
        if (!KINDLE_PACKAGE.equals(source.packageName)
                || event.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED) {
            return;
        }
        AccessibilityNodeInfo node = event.getSource();
        String viewId = node == null ? null : node.getViewIdResourceName();
        if (viewId == null || !(viewId.endsWith("/badgeable_cover")
                || viewId.endsWith("/book_in_bottom_bar"))) {
            return;
        }
        SourceMetadata metadata = SourceMetadata.fromKindleDescription(
                node.getContentDescription() == null ? null : node.getContentDescription().toString());
        if (metadata.title.isEmpty()) {
            return;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("pending_source_title_v1", metadata.title)
                .putString("pending_source_author_v1", metadata.author)
                .apply();
        Log.i(TAG, "Captured Kindle metadata for " + metadata.title);
    }

    private AccessibilityNodeInfo findAction(AccessibilityNodeInfo node, String name) {
        return findAction(node, name, Integer.MAX_VALUE);
    }

    private AccessibilityNodeInfo findAction(AccessibilityNodeInfo node, String name, int depth) {
        CharSequence description = node.getContentDescription();
        CharSequence text = node.getText();
        boolean matches = description != null && name.equalsIgnoreCase(description.toString())
                || text != null && name.equalsIgnoreCase(text.toString());
        if (matches && node.isClickable()) {
            return node;
        }
        // Copy is a native toolbar button, never part of the page. Searching a browser's page for
        // it walked thousands of nodes on every accessibility event and blocked the main thread
        // (and the reading app, which shares it) for seconds.
        if (depth == 0 || node.getClassName() != null
                && "android.webkit.WebView".contentEquals(node.getClassName())) {
            return null;
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo result = findAction(child, name, depth - 1);
                if (result != null) {
                    return result;
                }
            }
        }
        return null;
    }

    private void openCaptureActivity(boolean readClipboard) {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(READ_CLIPBOARD_EXTRA, readClipboard);
        startActivity(intent);
    }

    private void dumpCurrentTree() {
        AccessibilityNodeInfo root = readingRoot();
        ReadingSource source = sourceFor(root == null ? null : root.getPackageName());
        if (source == null) {
            return;
        }

        StringBuilder dump = new StringBuilder();
        appendNodeDump(root, 0, dump);
        writeDiagnostic(TREE_DUMP_FILE, dump.toString(), MODE_PRIVATE);
        Log.i(TAG, "Wrote " + source.label + " accessibility tree diagnostics for "
                + dumpNodeCount(root) + " nodes");
    }

    private void appendNodeDump(AccessibilityNodeInfo node, int depth, StringBuilder dump) {
        dump.append("  ".repeat(depth));
        appendNodeDetails(node, dump);
        dump.append('\n');
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                appendNodeDump(child, depth + 1, dump);
            }
        }
    }

    private void appendNodeDetails(AccessibilityNodeInfo node, StringBuilder dump) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        CharSequence text = node.getText();
        dump.append("class=").append(node.getClassName())
                .append(" viewId=").append(node.getViewIdResourceName())
                .append(" bounds=").append(bounds)
                .append(" selected=").append(node.isSelected())
                .append(" focused=").append(node.isFocused())
                .append(" accessibilityFocused=").append(node.isAccessibilityFocused())
                .append(" editable=").append(node.isEditable())
                .append(" selection=").append(node.getTextSelectionStart())
                .append("..").append(node.getTextSelectionEnd())
                .append(" actions=").append(node.getActionList())
                .append(" extras=").append(node.getExtras())
                .append(" description=").append(quoted(node.getContentDescription()))
                .append(" text=").append(quoted(text));

        if (text instanceof Spanned) {
            Spanned spanned = (Spanned) text;
            Object[] spans = spanned.getSpans(0, spanned.length(), Object.class);
            dump.append(" spans=[");
            for (int i = 0; i < spans.length; i++) {
                if (i > 0) {
                    dump.append(", ");
                }
                Object span = spans[i];
                dump.append(span.getClass().getName())
                        .append('@').append(spanned.getSpanStart(span))
                        .append("..").append(spanned.getSpanEnd(span))
                        .append(" flags=").append(spanned.getSpanFlags(span));
            }
            dump.append(']');
        }
    }

    private void appendEventDump(AccessibilityEvent event) {
        StringBuilder dump = new StringBuilder()
                .append("\nEVENT time=").append(event.getEventTime())
                .append(" type=").append(AccessibilityEvent.eventTypeToString(event.getEventType()))
                .append(" action=").append(event.getAction())
                .append(" from=").append(event.getFromIndex())
                .append(" to=").append(event.getToIndex())
                .append(" itemCount=").append(event.getItemCount())
                .append(" contentChanges=").append(event.getContentChangeTypes())
                .append(" text=").append(quoted(event.getText()))
                .append(" description=").append(quoted(event.getContentDescription()))
                .append('\n');
        AccessibilityNodeInfo source = event.getSource();
        if (source != null) {
            dump.append("SOURCE ");
            appendNodeDetails(source, dump);
            dump.append('\n');
        }
        writeDiagnostic(EVENT_DUMP_FILE, dump.toString(), MODE_APPEND);
    }

    private int dumpNodeCount(AccessibilityNodeInfo node) {
        int count = 1;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                count += dumpNodeCount(child);
            }
        }
        return count;
    }

    private String quoted(Object value) {
        if (value == null) {
            return "null";
        }
        return '"' + value.toString()
                .replace("\\", "\\\\")
                .replace("\n", "\\n")
                .replace("\r", "\\r") + '"';
    }

    private void writeDiagnostic(String name, String contents, int mode) {
        try (FileOutputStream output = openFileOutput(name, mode)) {
            output.write(contents.getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) {
            Log.e(TAG, "Could not write " + name, error);
        }
    }

    /**
     * Chrome, on K only: press Chrome's own Copy for the highlight (the app reads the clipboard),
     * then take the URL, the page title and the text on screen. Chrome does not report where a
     * selection is, so the highlight can only come from Copy.
     */
    private void captureChrome(ReadingSource chrome, AccessibilityNodeInfo root) {
        long started = SystemClock.elapsedRealtime();
        prepareSource(chrome);
        boolean copied = pressChromeCopy();
        String url = browserLocation(root);
        AccessibilityNodeInfo page = findWebView(root);
        String title = "";
        Set<String> pieces = new LinkedHashSet<>();
        int nodes = 0;
        if (page != null) {
            // Chrome puts the page title on the web view's root node.
            CharSequence pageTitle = page.getText() != null ? page.getText() : page.getContentDescription();
            title = pageTitle == null ? "" : pageTitle.toString().trim();
            nodes = collectText(page, pieces, screenBounds(), true);
        }
        String text = String.join("\n\n", pieces).trim();
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(SOURCE_DOCUMENT_KEY, url)
                .putString(SOURCE_TITLE_KEY, plausibleMetadata(title) ? title : "")
                .putString(SOURCE_AUTHOR_KEY, "")
                .putString(CURRENT_TEXT_KEY, text)
                .putString(PREVIOUS_TEXT_KEY, "")
                .putString(HISTORY_TEXT_KEY, "[]")
                .putString(SELECTED_TEXT_KEY, "")
                .apply();
        Log.i(TAG, "K over Chrome: copy " + (copied ? "pressed" : "not available") + ", "
                + text.length() + " characters from " + nodes + " nodes in "
                + (SystemClock.elapsedRealtime() - started) + " ms");
        if (copied) {
            mainHandler.postDelayed(() -> openCaptureActivity(true), COPY_SETTLE_MS);
        } else {
            openCaptureActivity(false);
        }
    }

    private boolean pressChromeCopy() {
        AccessibilityNodeInfo copy = null;
        for (AccessibilityWindowInfo window : getWindows()) {
            AccessibilityNodeInfo windowRoot = window.getRoot();
            CharSequence pkg = windowRoot == null ? null : windowRoot.getPackageName();
            if (pkg != null && (CHROME_PACKAGE.contentEquals(pkg) || "android".contentEquals(pkg))) {
                copy = findAction(windowRoot, "Copy");
                if (copy != null) {
                    break;
                }
            }
        }
        if (copy == null && CHROME_PACKAGE.equals(pendingCopyPackage)) {
            copy = pendingCopyAction;
        }
        if (copy == null) {
            return false;
        }
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.clearPrimaryClip();
        boolean pressed = copy.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        clearPendingCopyAction();
        return pressed;
    }

    private Rect screenBounds() {
        return new Rect(0, 0, getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
    }

    private void captureCurrentTree() {
        AccessibilityNodeInfo root = readingRoot();
        ReadingSource source = sourceFor(root == null ? null : root.getPackageName());
        if (source != null) {
            captureCurrentTree(source, root, false);
        }
    }

    /**
     * Reads the prose on screen into the rolling context. {@code onPress} is the K press: if the
     * screen gives no prose then, the stored context is from some earlier screen (possibly another
     * book) and is cleared, so the app shows "No surrounding context" instead of sending stale text.
     */
    private void captureCurrentTree(ReadingSource source, AccessibilityNodeInfo root,
            boolean onPress) {
        if (source == null || CHROME_PACKAGE.equals(source.packageName)) {
            return;
        }
        if (KINDLE_PACKAGE.equals(source.packageName)) {
            readKindleToolbarTitle(source, root);
        }
        if (KINDLE_PACKAGE.equals(source.packageName)
                && !containsViewId(root, "/reader_view_bookmark_container")) {
            if (onPress) {
                prepareSource(source);
                dropStaleContext(source, "the Kindle reader view (reader_view_bookmark_container)"
                        + " was not found on screen");
            }
            return;
        }

        prepareSource(source);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        Set<String> pieces = new LinkedHashSet<>();
        long walkStarted = SystemClock.elapsedRealtime();
        int nodeCount = collectText(root, pieces, screenBounds(), false);
        MetadataCandidate metadata = new MetadataCandidate();
        collectMetadata(root, source, metadata);
        String text = String.join("\n\n", pieces).trim();
        if (!looksLikeProse(text)) {
            Log.i(TAG, "No " + source.label + " prose; inspected " + text.length()
                    + " characters from " + nodeCount + " nodes");
            if (onPress) {
                dropStaleContext(source, "the screen had no prose (" + text.length()
                        + " characters from " + nodeCount + " nodes)");
            }
            return;
        }

        lastProseCaptureAt = SystemClock.elapsedRealtime();
        String current = preferences.getString(CURRENT_TEXT_KEY, "");
        if (text.equals(current)) {
            saveMetadata(preferences, metadata, false);
            return;
        }

        JSONArray history = loadPageHistory(preferences);
        boolean selectedNewSource = !preferences.getString(
                "pending_source_title_v1", "").isEmpty();
        boolean continuous = !looksLikeProse(current)
                || !selectedNewSource && SnapshotContinuity.overlaps(current, text);
        if (!continuous) {
            history = new JSONArray();
            Log.i(TAG, "Started a new " + source.label
                    + " context chain because the prose did not overlap");
        } else if (looksLikeProse(current)
                && (history.length() == 0
                || !current.equals(history.optString(history.length() - 1)))) {
            history.put(current);
        }
        int retainedWords = countWords(text);
        for (int i = 0; i < history.length(); i++) {
            retainedWords += countWords(history.optString(i));
        }
        while (history.length() > 0
                && retainedWords - countWords(history.optString(0)) >= MAX_CONTEXT_WORDS) {
            retainedWords -= countWords(history.optString(0));
            history.remove(0);
        }
        preferences.edit()
                .putString(PREVIOUS_TEXT_KEY, continuous ? current : "")
                .putString(HISTORY_TEXT_KEY, history.toString())
                .putString(CURRENT_TEXT_KEY, text)
                .apply();
        saveMetadata(preferences, metadata, !continuous || !looksLikeProse(current));
        Log.i(TAG, "Captured " + text.length() + " characters from " + nodeCount + " nodes in "
                + (SystemClock.elapsedRealtime() - walkStarted) + " ms");
    }

    private AccessibilityNodeInfo findWebView(AccessibilityNodeInfo node) {
        if (node.getClassName() != null
                && "android.webkit.WebView".contentEquals(node.getClassName())) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo result = findWebView(child);
                if (result != null) {
                    return result;
                }
            }
        }
        return null;
    }

    private String browserLocation(AccessibilityNodeInfo root) {
        // One lookup done inside Chrome, instead of walking into the page looking for the bar.
        for (AccessibilityNodeInfo bar
                : root.findAccessibilityNodeInfosByViewId(CHROME_PACKAGE + ":id/url_bar")) {
            CharSequence text = bar.getText();
            if (text != null) {
                String location = text.toString().trim();
                if (location.matches("(?i)^(https?://)?[^ /]+\\.[^ /]+(/.*)?$")) {
                    return location;
                }
            }
        }
        return "";
    }

    private boolean containsViewId(AccessibilityNodeInfo node, String suffix) {
        String viewId = node.getViewIdResourceName();
        if (viewId != null && viewId.endsWith(suffix)) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null && containsViewId(child, suffix)) {
                return true;
            }
        }
        return false;
    }

    private void collectMetadata(AccessibilityNodeInfo node, ReadingSource source,
            MetadataCandidate candidate) {
        CharSequence nodeText = node.getText();
        String text = nodeText == null ? "" : nodeText.toString().trim();
        String viewId = node.getViewIdResourceName();
        String id = viewId == null ? "" : viewId.toLowerCase(java.util.Locale.ROOT);
        if (candidate.title.isEmpty() && plausibleMetadata(text)
                && (id.contains("article_title") || id.contains("post_title")
                || id.contains("story_title"))) {
            candidate.title = text;
        }
        if (candidate.author.isEmpty() && plausibleMetadata(text)
                && (id.contains("author") || id.contains("byline"))) {
            candidate.author = text.replaceFirst("(?i)^by\\s+", "");
        }
        if (SUBSTACK_PACKAGE.equals(source.packageName)) {
            if (plausibleMetadata(text) && node.isHeading()
                    && text.length() > candidate.title.length()) {
                candidate.title = text;
            }
            if (candidate.author.isEmpty() && text.matches("(?i)^by\\s+.{2,100}$")) {
                candidate.author = text.substring(3).trim();
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectMetadata(child, source, candidate);
            }
        }
    }

    private boolean plausibleMetadata(String text) {
        return !text.isEmpty() && text.length() <= 300 && countWords(text) <= 40;
    }

    private void saveMetadata(SharedPreferences preferences, MetadataCandidate candidate,
            boolean newChain) {
        String pendingTitle = preferences.getString("pending_source_title_v1", "");
        String pendingAuthor = preferences.getString("pending_source_author_v1", "");
        String title = !pendingTitle.isEmpty() ? pendingTitle : candidate.title;
        String author = !pendingTitle.isEmpty() ? pendingAuthor : candidate.author;
        SharedPreferences.Editor editor = preferences.edit();
        if (newChain) {
            editor.putString(SOURCE_TITLE_KEY, title)
                    .putString(SOURCE_AUTHOR_KEY, author)
                    .remove("pending_source_title_v1")
                    .remove("pending_source_author_v1");
        } else {
            if (!candidate.title.isEmpty()) {
                editor.putString(SOURCE_TITLE_KEY, candidate.title);
            }
            if (!candidate.author.isEmpty()) {
                editor.putString(SOURCE_AUTHOR_KEY, candidate.author);
            }
        }
        editor.apply();
    }

    private JSONArray loadPageHistory(SharedPreferences preferences) {
        try {
            JSONArray history = new JSONArray(preferences.getString(HISTORY_TEXT_KEY, "[]"));
            if (history.length() == 0) {
                String previous = preferences.getString(PREVIOUS_TEXT_KEY, "");
                if (looksLikeProse(previous)) {
                    history.put(previous);
                }
            }
            return history;
        } catch (JSONException error) {
            return new JSONArray();
        }
    }

    private boolean looksLikeProse(String text) {
        if (text.length() < 200) {
            return false;
        }
        int spaces = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                spaces++;
            }
        }
        return spaces >= 30;
    }

    private int countWords(String text) {
        String trimmed = text.trim();
        return trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
    }

    private void migrateCapturedProse() {
        String current = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(CURRENT_TEXT_KEY, "");
        if (looksLikeProse(current)) {
            return;
        }

        String legacy = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(LEGACY_TEXT_KEY, "");
        int separator = legacy.indexOf("\n\n");
        if (separator >= 0) {
            legacy = legacy.substring(separator + 2);
        }
        if (looksLikeProse(legacy)) {
            getSharedPreferences(PREFS, MODE_PRIVATE)
                    .edit()
                    .putString(CURRENT_TEXT_KEY, legacy)
                    .putString(PREVIOUS_TEXT_KEY, "")
                    .apply();
        }
    }

    /**
     * The reader app's window. Usually the active window, but a BOOX overlay (E-Ink center, the
     * floating button's own window) can briefly hold focus above it.
     */
    private AccessibilityNodeInfo readingRoot() {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null && sourceFor(active.getPackageName()) != null) {
            return active;
        }
        for (AccessibilityWindowInfo window : getWindows()) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                continue;
            }
            AccessibilityNodeInfo root = window.getRoot();
            if (root != null && sourceFor(root.getPackageName()) != null) {
                return root;
            }
        }
        return active;
    }

    private ReadingSource activeSource() {
        AccessibilityNodeInfo root = readingRoot();
        return sourceFor(root == null ? null : root.getPackageName());
    }

    private ReadingSource sourceFor(CharSequence packageName) {
        if (packageName == null) {
            return null;
        }
        for (ReadingSource source : READING_SOURCES) {
            if (source.packageName.contentEquals(packageName)) {
                return source;
            }
        }
        return null;
    }

    private SharedPreferences.Editor clearContext(SharedPreferences.Editor editor) {
        return editor.putString(CURRENT_TEXT_KEY, "")
                .putString(PREVIOUS_TEXT_KEY, "")
                .putString(HISTORY_TEXT_KEY, "[]")
                .putString(SELECTED_TEXT_KEY, "")
                .putString(SOURCE_TITLE_KEY, "")
                .putString(SOURCE_AUTHOR_KEY, "");
    }

    /**
     * Kindle shows the open book's title in its reader toolbar while the menu is up (books opened
     * without tapping a library cover give no other title). Sideloaded files show their file name,
     * often "Title -- Author -- Year -- Publisher -- isbn", with '_' standing in for '.'.
     */
    private void readKindleToolbarTitle(ReadingSource source, AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(
                KINDLE_PACKAGE + ":id/command_bar_title_bottom");
        if (nodes.isEmpty() || nodes.get(0).getText() == null) {
            return;
        }
        String shown = nodes.get(0).getText().toString().trim();
        if (shown.isEmpty() || shown.length() > 400) {
            return;
        }
        String title = shown;
        String author = "";
        String[] parts = shown.split(" -- ");
        if (parts.length >= 2) {
            title = parts[0].trim();
            author = parts[1].replace("_ ", ". ").trim();
        }
        prepareSource(source);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (title.equals(preferences.getString(SOURCE_TITLE_KEY, ""))) {
            return;
        }
        preferences.edit()
                .putString(SOURCE_TITLE_KEY, title)
                .putString(SOURCE_AUTHOR_KEY, author)
                .apply();
        Log.i(TAG, "Kindle toolbar title: " + title + (author.isEmpty() ? "" : " by " + author));
    }

    /**
     * Screen reader mode declares spoken feedback, which makes Kindle expose its page text (and turn
     * off tap-to-turn). Screenshot mode declares generic feedback and reads pages from screenshots.
     * Kindle checks only when it starts, so it must be reopened after a change.
     */
    private void applyKindleMode() {
        boolean screenshots = KINDLE_MODE_SCREENSHOTS.equals(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(KINDLE_MODE_KEY, KINDLE_MODE_SCREEN_READER));
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.feedbackType = screenshots ? AccessibilityServiceInfo.FEEDBACK_GENERIC
                    : AccessibilityServiceInfo.FEEDBACK_SPOKEN;
            setServiceInfo(info);
        }
        if (screenshots && kindleShots == null) {
            kindleShots = new KindlePageShots(this);
        } else if (!screenshots && kindleShots != null) {
            kindleShots.clear("screen reader mode");
            kindleShots = null;
        }
        Log.i(TAG, "Kindle capture mode: " + (screenshots ? "screenshots" : "screen reader"));
    }

    // Used by KindlePageShots.
    AccessibilityNodeInfo kindleReaderRoot() {
        AccessibilityNodeInfo root = readingRoot();
        return root != null && KINDLE_PACKAGE.contentEquals(String.valueOf(root.getPackageName()))
                ? root : null;
    }

    boolean showsKindlePage(AccessibilityNodeInfo root) {
        return containsViewId(root, "/reader_view_bookmark_container");
    }

    void readKindleTitle(AccessibilityNodeInfo root) {
        readKindleToolbarTitle(sourceFor(KINDLE_PACKAGE), root);
    }

    /** Kindle left its reader (library, home): the next pages may be another book. */
    void forgetKindleBook() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(SOURCE_TITLE_KEY, "")
                .putString(SOURCE_AUTHOR_KEY, "")
                .apply();
    }

    /** Called by KindlePageShots once the pages are read; opens the app as a K press does. */
    void finishKindlePress(String current, List<String> earlier, boolean copied, String problem) {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        JSONArray history = new JSONArray();
        for (String page : earlier) {
            history.put(page);
        }
        SharedPreferences.Editor editor = preferences.edit()
                .putString(CURRENT_TEXT_KEY, current)
                .putString(PREVIOUS_TEXT_KEY, earlier.isEmpty() ? "" : earlier.get(earlier.size() - 1))
                .putString(HISTORY_TEXT_KEY, history.toString())
                .putString(SELECTED_TEXT_KEY, "");
        String pendingTitle = preferences.getString("pending_source_title_v1", "");
        if (!pendingTitle.isEmpty()) {
            editor.putString(SOURCE_TITLE_KEY, pendingTitle)
                    .putString(SOURCE_AUTHOR_KEY, preferences.getString("pending_source_author_v1", ""))
                    .remove("pending_source_title_v1")
                    .remove("pending_source_author_v1");
        }
        editor.apply();
        if (!problem.isEmpty()) {
            Log.w(TAG, "K over Kindle: " + problem);
        }
        openCaptureActivity(copied);
    }

    private void dropStaleContext(ReadingSource source, String reason) {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        long age = SystemClock.elapsedRealtime() - lastProseCaptureAt;
        if (lastProseCaptureAt != 0 && age < FRESH_CONTEXT_MS) {
            // The poll read this screen moments ago; a selection toolbar can hide it on the press.
            Log.i(TAG, "K over " + source.label + ": " + reason + "; using the capture from "
                    + age + " ms ago");
            return;
        }
        Log.w(TAG, "K over " + source.label + ": " + reason + "; dropping "
                + countWords(preferences.getString(CURRENT_TEXT_KEY, ""))
                + " stored words from \"" + preferences.getString(SOURCE_TITLE_KEY, "")
                + "\" rather than sending them");
        clearContext(preferences.edit())
                .remove("pending_source_title_v1")
                .remove("pending_source_author_v1")
                .apply();
    }

    private void prepareSource(ReadingSource source) {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        String previousSource = preferences.getString(SOURCE_PACKAGE_KEY, "");
        if (source.packageName.equals(previousSource)
                && source.label.equals(preferences.getString(SOURCE_LABEL_KEY, ""))) {
            return;
        }
        SharedPreferences.Editor editor = preferences.edit()
                .putString(SOURCE_PACKAGE_KEY, source.packageName)
                .putString(SOURCE_LABEL_KEY, source.label);
        if (!source.packageName.equals(previousSource)) {
            clearPendingCopyAction();
            clearContext(editor)
                    .putString(SOURCE_DOCUMENT_KEY, "")
                    .remove("pending_source_title_v1")
                    .remove("pending_source_author_v1");
        }
        editor.apply();
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        getSharedPreferences(PREFS, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(modeListener);
        if (kindleShots != null) {
            kindleShots.clear("service stopped");
        }
        clearPendingCopyAction();
        if (accessibilityButtonController != null && accessibilityButtonCallback != null) {
            accessibilityButtonController.unregisterAccessibilityButtonCallback(accessibilityButtonCallback);
        }
        super.onDestroy();
    }
}

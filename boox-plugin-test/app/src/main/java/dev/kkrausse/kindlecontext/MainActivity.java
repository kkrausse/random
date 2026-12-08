package dev.kkrausse.kindlecontext;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.noties.markwon.Markwon;

public class MainActivity extends Activity {
    private static final String SETTINGS = "opencode_connection";
    private static final String SERVER_KEY = "server_url";
    private static final String TOKEN_KEY = "server_token";
    private static final String DIRECTORY_KEY = "workspace_directory";
    private static final String MODEL_PROVIDER_KEY = "model_provider";
    private static final String MODEL_ID_KEY = "model_id";
    private static final String MODEL_VARIANT_KEY = "model_variant";
    private static final String MESSAGE_TEMPLATE_KEY = "message_template";
    private static final String PROMPT_PRESETS_KEY = "prompt_presets";
    private static final String CONTEXT_WORD_LIMIT_KEY = "context_word_limit";
    private static final String DEFAULT_SERVER = "http://raspberrypi.example.ts.net:41137";
    private static final String DEFAULT_DIRECTORY = "/home/pi/deploys/palma2-opencode/workdir";
    private static final String DEFAULT_MODEL_PROVIDER = "opencode";
    private static final String DEFAULT_MODEL_ID = "laguna-s-2.1-free";
    private static final String DEFAULT_MODEL_VARIANT = "medium";
    private static final int DEFAULT_CONTEXT_WORD_LIMIT = 2_000;
    private static final int PREVIEW_CONTEXT_WORD_LIMIT = 30;
    private static final String LEGACY_DEFAULT_MESSAGE_TEMPLATE = "SURROUNDING CONTEXT\n\nPREVIOUS PAGE\n"
            + "{{previous_page}}\n\nCURRENT PAGE\n{{current_page}}"
            + "\n\nHIGHLIGHTED PASSAGE\n{{highlight}}"
            + "\n\nREADER'S QUESTION\n{{question}}";
    private static final String PLAIN_CONTEXT_MESSAGE_TEMPLATE = "SURROUNDING CONTEXT\n\n"
            + "{{surrounding_context}}\n\nHIGHLIGHTED PASSAGE\n{{highlight}}"
            + "\n\nREADER'S QUESTION\n{{question}}";
    private static final String PREVIOUS_DEFAULT_MESSAGE_TEMPLATE = "<reading_request>\n"
            + "  <source_material>\n"
            + "    <surrounding_context>\n{{surrounding_context}}\n"
            + "    </surrounding_context>\n"
            + "    <highlighted_passage>\n{{highlight}}\n"
            + "    </highlighted_passage>\n"
            + "  </source_material>\n"
            + "  <instructions>\n"
            + "    <reader_question>\n{{question}}\n"
            + "    </reader_question>\n"
            + "  </instructions>\n"
            + "</reading_request>";
    private static final String DEFAULT_MESSAGE_TEMPLATE = "<reading_request>\n"
            + "  <source_material>\n"
            + "    <source>\n"
            + "      <app>{{source_app}}</app>\n"
            + "      <title>{{source_title}}</title>\n"
            + "      <author>{{source_author}}</author>\n"
            + "    </source>\n"
            + "    <surrounding_context>\n{{surrounding_context}}\n"
            + "    </surrounding_context>\n"
            + "    <highlighted_passage>\n{{highlight}}\n"
            + "    </highlighted_passage>\n"
            + "  </source_material>\n"
            + "  <instructions>\n"
            + "    <reader_question>\n{{question}}\n"
            + "    </reader_question>\n"
            + "  </instructions>\n"
            + "</reading_request>";
    private static final Pattern TEMPLATE_PLACEHOLDER = Pattern.compile(
            "\\{\\{(highlight|surrounding_context|previous_page|current_page|source_app|source_title|source_author|question)\\}\\}");
    private static final Pattern SURROUNDING_CONTEXT_XML = xmlElement("surrounding_context");
    private static final Pattern HIGHLIGHT_XML = xmlElement("highlighted_passage");
    private static final Pattern QUESTION_XML = xmlElement("reader_question");
    private static final Pattern SOURCE_APP_XML = xmlElement("app");
    private static final Pattern SOURCE_TITLE_XML = xmlElement("title");
    private static final Pattern SOURCE_AUTHOR_XML = xmlElement("author");
    private static final Pattern PLAIN_READING_MESSAGE = Pattern.compile(
            "^SURROUNDING CONTEXT\\n\\n(.*?)\\n\\nHIGHLIGHTED PASSAGE\\n(.*?)"
                    + "\\n\\nREADER'S QUESTION\\n(.*)$", Pattern.DOTALL);
    private static final Pattern NORMALIZED_WORD_PATTERN = Pattern.compile("[\\p{L}\\p{N}]+");

    private static final class PromptPreset {
        String label;
        String prompt;

        PromptPreset(String label, String prompt) {
            this.label = label;
            this.prompt = prompt;
        }
    }

    private final class TrackingScrollView extends ScrollView {
        TrackingScrollView(Context context) {
            super(context);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            trackScrollTouch(event);
            return super.dispatchTouchEvent(event);
        }
    }

    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable streamTextRefresh = () -> {
        streamTextRefreshScheduled = false;
        renderStreamingText();
    };
    private String sessionId;
    private boolean readClipboardOnResume;
    private boolean polling;
    private LinearLayout root;
    private LinearLayout toolbar;
    private LinearLayout transcript;
    private ScrollView scrollView;
    private TextView statusView;
    private TextView accessibilityStatusView;
    private TextView sessionUsageView;
    /** The open chat's model, shown with its usage; empty until the session loads. */
    private String sessionModel = "";
    private boolean followChatBottom;
    private boolean userScrolling;
    private float scrollTouchDownY;
    private int scrollTouchSlop;
    private Markwon markwon;
    private OpenCodeClient openCode;
    private String subscriptionId;
    private int eventStreamGeneration;
    // Each redraw is a visible e-ink refresh, so streamed text is repainted at most this often.
    private static final long STREAM_REFRESH_MS = 700;
    private boolean streamTextRefreshScheduled;
    /** What the transcript currently shows, to skip rebuilding it when nothing changed. */
    private String renderedConversation = "";
    private long streamEventStart;
    // The assistant message being streamed. Until it completes, its text exists only in events.
    private String streamingMessageId;
    private String streamingText = "";
    private boolean streamingFromStart = true;
    // The prompt just sent, until the server reports the run it started as finished.
    private String pendingMessageId;
    private TextView streamingMessageView;
    private View streamingLoadingView;
    private boolean messagesLoading;
    private boolean messagesDirty;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        openCode = new OpenCodeClient(this);
        markwon = Markwon.create(this);
        scrollTouchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        acceptSharedText(getIntent());
        acceptCaptureIntent(getIntent());
        showCapture();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        acceptSharedText(intent);
        acceptCaptureIntent(intent);
        showCapture();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAccessibilityStatus();
        if (readClipboardOnResume) {
            readClipboardOnResume = false;
            handler.postDelayed(() -> {
                captureClipboardText();
                showCapture();
            }, 250);
        }
    }

    private void showCapture() {
        polling = false;
        beginScreen();
        addTopBar("");

        String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null || !enabled.contains(getPackageName())) {
            status("Capture service is OFF, so nothing is read from Kindle. Tap below, turn on"
                    + " 'Reading Context Capture', then close and reopen Kindle (it only shares page"
                    + " text with a service that is on when it starts).");
            Button enable = button("ENABLE CAPTURE SERVICE");
            enable.setOnClickListener(v -> startActivity(
                    new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
            root.addView(enable);
        }

        String selected = captured(KindleAccessibilityService.SELECTED_TEXT_KEY);
        String surroundingContext = capturedSurroundingContext(PREVIEW_CONTEXT_WORD_LIMIT)
                .replaceAll("\\s+", " ").trim();
        String sourceTitle = captured(KindleAccessibilityService.SOURCE_TITLE_KEY);
        String sourceAuthor = captured(KindleAccessibilityService.SOURCE_AUTHOR_KEY);
        if (!sourceTitle.isEmpty() || !sourceAuthor.isEmpty()) {
            addContext("SOURCE", String.join("\n", sourceTitle, sourceAuthor).trim(), "");
        }
        addContext("SURROUNDING CONTEXT", surroundingContext,
                "No surrounding context captured", selected);

        addSection("ASK");
        TextView model = label("Model: " + selectedModelDescription(
                getSharedPreferences(SETTINGS, MODE_PRIVATE)) + "  (change in SETTINGS)", 13, false);
        model.setPadding(0, 0, 0, dp(8));
        root.addView(model);
        for (PromptPreset preset : loadPromptPresets(
                getSharedPreferences(SETTINGS, MODE_PRIVATE))) {
            addPromptButton(preset.label, preset.prompt);
        }

        EditText custom = input("Ask your own question...");
        custom.setMinLines(2);
        root.addView(custom);
        Button send = button("START CHAT");
        send.setOnClickListener(v -> {
            String question = custom.getText().toString().trim();
            if (!question.isEmpty()) {
                startChat(question);
            }
        });
        root.addView(send);
        statusView = status("");
    }

    private void showChat() {
        beginScreen();
        addTopBar("CHAT");
        followChatBottom = true;
        streamingMessageId = null;
        streamingText = "";
        streamingFromStart = true;
        pendingMessageId = null;
        streamingMessageView = null;
        streamingLoadingView = null;
        transcript = new LinearLayout(this);
        transcript.setOrientation(LinearLayout.VERTICAL);
        root.addView(transcript);
        statusView = status("Loading conversation...");

        EditText reply = input("Reply...");
        reply.setSingleLine(false);
        reply.setImeOptions(EditorInfo.IME_ACTION_SEND);
        root.addView(reply);
        Button send = button("RETURN TO " + sourceLabel().toUpperCase(java.util.Locale.US));
        reply.addTextChangedListener(textWatcher(value ->
                send.setText(value.trim().isEmpty()
                        ? "RETURN TO " + sourceLabel().toUpperCase(java.util.Locale.US) : "SEND")));
        send.setOnClickListener(v -> {
            String text = reply.getText().toString().trim();
            if (text.isEmpty()) {
                openReadingSource();
                return;
            }
            reply.setText("");
            sendFollowUp(text);
        });
        root.addView(send);
        sessionModel = "";
        sessionUsageView = label("SESSION USAGE\nLoading...", 13, false);
        sessionUsageView.setPadding(dp(4), dp(8), dp(4), dp(12));
        root.addView(sessionUsageView);
        polling = true;
        startEventStream();
        loadMessages();
    }

    private void showSessions() {
        polling = false;
        beginScreen();
        addTopBar("PAST CHATS");
        addTitle("READING CHATS");
        statusView = status("Loading...");
        network.execute(() -> {
            try {
                List<OpenCodeClient.Session> sessions = client().listSessions();
                runOnUiThread(() -> {
                    statusView.setText(sessions.isEmpty() ? "No chats yet." : "");
                    DateFormat format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
                    for (OpenCodeClient.Session session : sessions) {
                        Button item = button(session.title + "\n" + format.format(new Date(session.created)));
                        item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                        item.setOnClickListener(v -> {
                            sessionId = session.id;
                            showChat();
                        });
                        root.addView(item);
                    }
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void showSettings() {
        polling = false;
        beginScreen();
        addTopBar("SETTINGS");
        SharedPreferences preferences = getSharedPreferences(SETTINGS, MODE_PRIVATE);
        EditText server = settingInput("SERVER URL",
                preferences.getString(SERVER_KEY, DEFAULT_SERVER));
        EditText directory = settingInput("WORKSPACE DIRECTORY",
                preferences.getString(DIRECTORY_KEY, DEFAULT_DIRECTORY));
        EditText token = settingInput("SERVER PASSWORD",
                preferences.getString(TOKEN_KEY, ""));
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText contextWordLimit = settingInput("SURROUNDING CONTEXT WORD LIMIT",
                String.valueOf(preferences.getInt(
                        CONTEXT_WORD_LIMIT_KEY, DEFAULT_CONTEXT_WORD_LIMIT)));
        contextWordLimit.setInputType(InputType.TYPE_CLASS_NUMBER);
        TextView contextHelp = label("Maximum total words sent from the captured text. "
                + "When possible, the highlighted passage is centered in this window.", 14, false);
        contextHelp.setPadding(0, 0, 0, dp(6));
        root.addView(contextHelp);
        addSection("NEW CHAT MODEL");
        Spinner providerSpinner = new Spinner(this);
        root.addView(providerSpinner, new LinearLayout.LayoutParams(-1, dp(52)));
        Spinner modelSpinner = new Spinner(this);
        root.addView(modelSpinner, new LinearLayout.LayoutParams(-1, dp(52)));
        Spinner variantSpinner = new Spinner(this);
        root.addView(variantSpinner, new LinearLayout.LayoutParams(-1, dp(52)));
        // The model spinner lists only the picked provider's models (availableModels).
        List<OpenCodeClient.Model> allModels = new ArrayList<>();
        List<String> providers = new ArrayList<>();
        List<OpenCodeClient.Model> availableModels = new ArrayList<>();
        List<String> availableVariants = new ArrayList<>();
        ArrayAdapter<String> loadingModels = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, List.of("Loading models..."));
        loadingModels.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modelSpinner.setAdapter(loadingModels);
        setVariantChoices(variantSpinner, availableVariants, null, "");
        // A picked model or variant is saved at once. Spinners also report the selections the
        // code makes while filling them, so only a selection that follows a touch is saved.
        boolean[] modelTouched = {false};
        boolean[] variantTouched = {false};
        boolean[] providerTouched = {false};
        providerSpinner.setOnTouchListener((v, event) -> {
            providerTouched[0] = true;
            return false;
        });
        providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= providers.size()) {
                    return;
                }
                String provider = providers.get(position);
                String savedProvider = preferences.getString(MODEL_PROVIDER_KEY, DEFAULT_MODEL_PROVIDER);
                fillProviderModels(modelSpinner, allModels, availableModels, provider,
                        provider.equals(savedProvider)
                                ? preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID) : "");
                if (providerTouched[0] && !provider.equals(savedProvider) && !availableModels.isEmpty()) {
                    // A new provider starts with its first model; pick another below.
                    OpenCodeClient.Model first = availableModels.get(0);
                    preferences.edit()
                            .putString(MODEL_PROVIDER_KEY, first.providerId)
                            .putString(MODEL_ID_KEY, first.modelId)
                            .putString(MODEL_VARIANT_KEY, "")
                            .apply();
                    statusView.setText("New chats will use " + selectedModelDescription(preferences) + ".");
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        modelSpinner.setOnTouchListener((v, event) -> {
            modelTouched[0] = true;
            return false;
        });
        variantSpinner.setOnTouchListener((v, event) -> {
            variantTouched[0] = true;
            return false;
        });
        modelSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= availableModels.size()) {
                    return;
                }
                OpenCodeClient.Model selected = availableModels.get(position);
                boolean saved = selected.providerId.equals(preferences.getString(
                        MODEL_PROVIDER_KEY, DEFAULT_MODEL_PROVIDER))
                        && selected.modelId.equals(preferences.getString(
                        MODEL_ID_KEY, DEFAULT_MODEL_ID));
                String preferred = saved
                        ? preferences.getString(MODEL_VARIANT_KEY, DEFAULT_MODEL_VARIANT) : "";
                if (modelTouched[0] && !saved) {
                    preferences.edit()
                            .putString(MODEL_PROVIDER_KEY, selected.providerId)
                            .putString(MODEL_ID_KEY, selected.modelId)
                            .putString(MODEL_VARIANT_KEY, "")
                            .apply();
                    statusView.setText("New chats will use " + selectedModelDescription(preferences) + ".");
                }
                setVariantChoices(variantSpinner, availableVariants, selected, preferred);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        variantSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!variantTouched[0] || position >= availableVariants.size()) {
                    return;
                }
                int modelPosition = modelSpinner.getSelectedItemPosition();
                if (modelPosition < 0 || modelPosition >= availableModels.size()) {
                    return;
                }
                OpenCodeClient.Model selected = availableModels.get(modelPosition);
                preferences.edit()
                        .putString(MODEL_PROVIDER_KEY, selected.providerId)
                        .putString(MODEL_ID_KEY, selected.modelId)
                        .putString(MODEL_VARIANT_KEY, availableVariants.get(position))
                        .apply();
                statusView.setText("New chats will use " + selectedModelDescription(preferences) + ".");
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        addSection("MESSAGE TEMPLATE");
        TextView templateHelp = label("Available placeholders: {{highlight}}, "
                + "{{surrounding_context}}, {{source_app}}, {{source_title}}, "
                + "{{source_author}}, {{question}}", 14, false);
        templateHelp.setPadding(0, 0, 0, dp(6));
        root.addView(templateHelp);
        EditText messageTemplate = input("");
        messageTemplate.setMinLines(8);
        messageTemplate.setGravity(Gravity.TOP | Gravity.START);
        messageTemplate.setText(messageTemplate(preferences));
        root.addView(messageTemplate);

        addSection("PRE-FILLED PROMPTS");
        List<PromptPreset> promptPresets = loadPromptPresets(preferences);
        LinearLayout promptEditors = new LinearLayout(this);
        promptEditors.setOrientation(LinearLayout.VERTICAL);
        root.addView(promptEditors);
        renderPromptEditors(promptEditors, promptPresets);
        Button addPrompt = button("ADD PROMPT");
        addPrompt.setOnClickListener(v -> {
            promptPresets.add(new PromptPreset("NEW PROMPT", ""));
            renderPromptEditors(promptEditors, promptPresets);
        });
        root.addView(addPrompt);

        Button save = button("SAVE AND TEST");
        save.setOnClickListener(v -> {
            String template = messageTemplate.getText().toString();
            if (template.trim().isEmpty()) {
                statusView.setText("Message template cannot be empty.");
                return;
            }
            for (PromptPreset preset : promptPresets) {
                if (preset.label.trim().isEmpty() || preset.prompt.trim().isEmpty()) {
                    statusView.setText("Each pre-filled prompt needs a label and prompt text.");
                    return;
                }
            }
            int wordLimit;
            try {
                wordLimit = Integer.parseInt(contextWordLimit.getText().toString());
            } catch (NumberFormatException error) {
                statusView.setText("Context word limit must be a positive whole number.");
                return;
            }
            if (wordLimit <= 0) {
                statusView.setText("Context word limit must be a positive whole number.");
                return;
            }
            SharedPreferences.Editor editor = preferences.edit()
                    .putString(SERVER_KEY, server.getText().toString().trim())
                    .putString(DIRECTORY_KEY, directory.getText().toString().trim())
                    .putString(TOKEN_KEY, token.getText().toString().trim())
                    .putInt(CONTEXT_WORD_LIMIT_KEY, wordLimit)
                    .putString(MESSAGE_TEMPLATE_KEY, template)
                    .putString(PROMPT_PRESETS_KEY, serializePromptPresets(promptPresets));
            int modelPosition = modelSpinner.getSelectedItemPosition();
            if (modelPosition >= 0 && modelPosition < availableModels.size()) {
                OpenCodeClient.Model selected = availableModels.get(modelPosition);
                int variantPosition = variantSpinner.getSelectedItemPosition();
                String variant = variantPosition >= 0 && variantPosition < availableVariants.size()
                        ? availableVariants.get(variantPosition) : "";
                editor.putString(MODEL_PROVIDER_KEY, selected.providerId)
                        .putString(MODEL_ID_KEY, selected.modelId)
                        .putString(MODEL_VARIANT_KEY, variant);
            }
            editor.apply();
            statusView.setText("Testing connection...");
            network.execute(() -> {
                try {
                    String version = client().checkConnection();
                    runOnUiThread(() -> statusView.setText("Connected to OpenCode " + version
                            + ". New chats will use "
                            + selectedModelDescription(preferences) + "."));
                } catch (Exception error) {
                    showError(error);
                }
            });
        });
        root.addView(save);
        statusView = status("");
        addSection("CAPTURE SETUP");
        accessibilityStatusView = label("", 16, false);
        accessibilityStatusView.setPadding(dp(12), dp(10), dp(12), dp(10));
        accessibilityStatusView.setBackgroundColor(0xffeeeeee);
        root.addView(accessibilityStatusView);
        updateAccessibilityStatus();
        Button accessibility = button("ENABLE / UPDATE CAPTURE SETUP");
        accessibility.setOnClickListener(v -> openAccessibilitySetup());
        root.addView(accessibility);
        addSection("KINDLE CAPTURE");
        SharedPreferences capture = getSharedPreferences(KindleAccessibilityService.PREFS, MODE_PRIVATE);
        Button kindleMode = button(kindleModeLabel(capture));
        kindleMode.setOnClickListener(v -> {
            boolean screenshots = KindleAccessibilityService.KINDLE_MODE_SCREENSHOTS.equals(
                    capture.getString(KindleAccessibilityService.KINDLE_MODE_KEY, ""));
            capture.edit().putString(KindleAccessibilityService.KINDLE_MODE_KEY, screenshots
                    ? KindleAccessibilityService.KINDLE_MODE_SCREEN_READER
                    : KindleAccessibilityService.KINDLE_MODE_SCREENSHOTS).apply();
            kindleMode.setText(kindleModeLabel(capture));
            statusView.setText("Close Kindle fully and reopen it for the change to take effect.");
        });
        root.addView(kindleMode);
        root.addView(label("Screen reader: Kindle's own text, but pages turn only by swiping."
                + "\nScreenshots: tapping works; the last pages are kept as screenshots and read"
                + " into text on this device when K is pressed.", 13, false));
        addSection("OPENCODE");
        TextView usage = label("READING CHAT USAGE\nLoading...", 16, false);
        usage.setPadding(dp(12), dp(10), dp(12), dp(10));
        usage.setBackgroundColor(0xffeeeeee);
        root.addView(usage);
        network.execute(() -> {
            try {
                OpenCodeClient client = client();
                List<OpenCodeClient.Model> models = client.listModels();
                List<OpenCodeClient.Session> sessions = client.listSessions();
                OpenCodeClient.Usage total = new OpenCodeClient.Usage(0, 0, 0, 0, 0, 0);
                for (OpenCodeClient.Session session : sessions) {
                    total = total.plus(session.usage);
                }
                String usageText = "READING CHAT USAGE (LATEST " + sessions.size() + ")"
                        + "\nTokens in: " + formatNumber(total.input)
                        + "\nTokens out: " + formatNumber(total.output)
                        + "\nReasoning: " + formatNumber(total.reasoning)
                        + "\nCache read: " + formatNumber(total.cacheRead)
                        + "\nCache write: " + formatNumber(total.cacheWrite)
                        + String.format(java.util.Locale.US, "\nCost: $%.4f", total.cost);
                runOnUiThread(() -> {
                    allModels.clear();
                    allModels.addAll(models);
                    providers.clear();
                    for (OpenCodeClient.Model model : models) {
                        if (!providers.contains(model.providerId)) {
                            providers.add(model.providerId);
                        }
                    }
                    ArrayAdapter<String> providerAdapter = new ArrayAdapter<>(this,
                            android.R.layout.simple_spinner_item, providers);
                    providerAdapter.setDropDownViewResource(
                            android.R.layout.simple_spinner_dropdown_item);
                    providerSpinner.setAdapter(providerAdapter);
                    int selected = findSelectedModel(models, preferences);
                    String provider = selected >= 0 ? models.get(selected).providerId
                            : providers.isEmpty() ? "" : providers.get(0);
                    if (!provider.isEmpty()) {
                        providerSpinner.setSelection(providers.indexOf(provider));
                        fillProviderModels(modelSpinner, allModels, availableModels, provider,
                                preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID));
                    }
                    if (!models.isEmpty() && !isSavedModel(models.get(Math.max(selected, 0)), preferences)) {
                        statusView.setText("The saved model "
                                + preferences.getString(MODEL_PROVIDER_KEY, DEFAULT_MODEL_PROVIDER) + "/"
                                + preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID)
                                + " is not on this server. Pick one above.");
                    }
                    usage.setText(usageText);
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    ArrayAdapter<String> unavailable = new ArrayAdapter<>(this,
                            android.R.layout.simple_spinner_item,
                            List.of("Models unavailable"));
                    modelSpinner.setAdapter(unavailable);
                    usage.setText("READING CHAT USAGE\nUnavailable: "
                            + (error.getMessage() == null ? error.toString() : error.getMessage()));
                });
            }
        });
    }

    private void startChat(String question) {
        statusView.setText("Starting chat...");
        setButtonsEnabled(false);
        String prompt = readingPrompt(question);
        network.execute(() -> {
            try {
                OpenCodeClient client = client();
                SharedPreferences preferences = getSharedPreferences(SETTINGS, MODE_PRIVATE);
                // The model belongs to the session, so it is chosen here, not with the prompt.
                String created = client.createSession(
                        preferences.getString(MODEL_PROVIDER_KEY, DEFAULT_MODEL_PROVIDER),
                        preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID),
                        preferences.getString(MODEL_VARIANT_KEY, DEFAULT_MODEL_VARIANT)).id;
                runOnUiThread(() -> {
                    sessionId = created;
                    showChat();
                    // showChat queued the event subscription ahead of this on the same thread,
                    // so the stream is connected before the prompt goes out.
                    network.execute(() -> {
                        try {
                            sendPrompt(client, created, prompt, false);
                        } catch (Exception error) {
                            showError(error);
                        }
                    });
                });
            } catch (Exception error) {
                runOnUiThread(() -> setButtonsEnabled(true));
                showError(error);
            }
        });
    }

    private void sendFollowUp(String text) {
        statusView.setText("Sending...");
        String session = sessionId;
        network.execute(() -> {
            try {
                sendPrompt(client(), session, text, true);
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void sendPrompt(OpenCodeClient client, String session, String text,
            boolean existingChat) throws Exception {
        if (existingChat) {
            // A chat keeps the model it was created with. If the reader has picked another one
            // in Settings since, move the chat to it before the prompt.
            SharedPreferences preferences = getSharedPreferences(SETTINGS, MODE_PRIVATE);
            String provider = preferences.getString(MODEL_PROVIDER_KEY, DEFAULT_MODEL_PROVIDER);
            String model = preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID);
            String variant = preferences.getString(MODEL_VARIANT_KEY, DEFAULT_MODEL_VARIANT);
            if (!client.getSession(session).usesModel(provider, model, variant)) {
                client.setModel(session, provider, model, variant);
            }
        }
        String messageId = client.sendPrompt(session, text);
        runOnUiThread(() -> {
            if (polling && session.equals(sessionId)) {
                pendingMessageId = messageId;
                loadMessages();
            }
        });
    }

    private void loadMessages() {
        if (!polling || sessionId == null) {
            return;
        }
        if (messagesLoading) {
            messagesDirty = true;
            return;
        }
        messagesLoading = true;
        messagesDirty = false;
        String requestedSession = sessionId;
        String requestedPending = pendingMessageId;
        int requestedGeneration = eventStreamGeneration;
        network.execute(() -> {
            try {
                OpenCodeClient.Conversation conversation = client().loadConversation(
                        requestedSession, requestedPending);
                runOnUiThread(() -> {
                    messagesLoading = false;
                    if (polling && requestedSession.equals(sessionId)
                            && requestedGeneration == eventStreamGeneration) {
                        renderConversation(conversation);
                    }
                    if (messagesDirty) {
                        loadMessages();
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    messagesLoading = false;
                    if (polling && requestedSession.equals(sessionId)
                            && requestedGeneration == eventStreamGeneration) {
                        showError(error);
                    }
                    if (messagesDirty) {
                        loadMessages();
                    }
                });
            }
        });
    }

    private void renderConversation(OpenCodeClient.Conversation conversation) {
        if (transcript == null) {
            return;
        }
        boolean scrollToBottom = followChatBottom;
        StringBuilder signature = new StringBuilder(conversation.busy + "|" + streamingMessageId);
        for (OpenCodeClient.Message message : conversation.messages) {
            signature.append('|').append(message.id).append(message.complete).append(message.text.length())
                    .append(message.error);
        }
        if (signature.toString().equals(renderedConversation) && transcript.getChildCount() > 0) {
            if (!conversation.busy) {
                statusView.setText(conversation.error);
            }
            sessionModel = modelLabel(conversation.session);
            showSessionUsage(conversation.session.usage);
            return;
        }
        renderedConversation = signature.toString();
        android.util.Log.d("ReadingChat", "rebuild transcript, " + conversation.messages.size() + " messages");
        transcript.removeAllViews();
        streamingMessageView = null;
        streamingLoadingView = null;
        if (!conversation.busy) {
            streamingMessageId = null;
            streamingText = "";
            pendingMessageId = null;
        }
        boolean streamingShown = false;
        for (OpenCodeClient.Message message : conversation.messages) {
            // While a message is being written the server has none of its text; the events do.
            boolean streaming = !message.complete && message.id.equals(streamingMessageId);
            String text = streaming ? streamingDisplayText() : message.text;
            if (text.isEmpty() && !message.error.isEmpty()) {
                text = "Error: " + message.error;
            }
            // One assistant message is one provider step; tool-only steps have no text.
            if (text.isEmpty() && !streaming) {
                continue;
            }
            TextView view = addMessage(message.role, text.isEmpty() ? "Thinking..." : text);
            if (streaming) {
                streamingMessageView = view;
                streamingShown = true;
            }
        }
        if (streamingMessageId != null && !streamingShown) {
            String text = streamingDisplayText();
            streamingMessageView = addMessage("OPENCODE", text.isEmpty() ? "Thinking..." : text);
        }
        if (conversation.busy) {
            streamingLoadingView = addLoadingIndicator();
            if (streamingMessageId == null) {
                statusView.setText("OpenCode is working...");
            }
        } else {
            statusView.setText(conversation.error);
        }
        sessionModel = modelLabel(conversation.session);
        showSessionUsage(conversation.session.usage);
        if (scrollToBottom) {
            scrollChatToBottom();
        }
    }

    private static String modelLabel(OpenCodeClient.Session session) {
        return session.modelId.isEmpty() ? "server default"
                : session.modelId + (session.variant.isEmpty() ? "" : " / " + session.variant);
    }

    private void showSessionUsage(OpenCodeClient.Usage usage) {
        if (sessionUsageView == null) {
            return;
        }
        sessionUsageView.setText((sessionModel.isEmpty() ? "" : "MODEL: " + sessionModel + "\n")
                + "SESSION USAGE"
                + "\nInput: " + formatNumber(usage.input)
                + "  Output: " + formatNumber(usage.output)
                + "  Reasoning: " + formatNumber(usage.reasoning)
                + "\nCache read: " + formatNumber(usage.cacheRead)
                + "  Cache write: " + formatNumber(usage.cacheWrite)
                + String.format(java.util.Locale.US, "  Cost: $%.4f", usage.cost));
    }

    private String readingPrompt(String question) {
        String template = messageTemplate(getSharedPreferences(SETTINGS, MODE_PRIVATE));
        boolean xmlTemplate = template.contains("<reading_request>");
        Matcher matcher = TEMPLATE_PLACEHOLDER.matcher(template);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String value;
            switch (matcher.group(1)) {
                case "highlight":
                    value = valueOrNone(captured(KindleAccessibilityService.SELECTED_TEXT_KEY));
                    break;
                case "surrounding_context":
                    value = valueOrNone(capturedSurroundingContext());
                    break;
                case "previous_page":
                    value = valueOrNone(capturedHistory());
                    break;
                case "current_page":
                    value = valueOrNone(captured(KindleAccessibilityService.CURRENT_TEXT_KEY));
                    break;
                case "source_app":
                    value = sourceLabel();
                    break;
                case "source_title":
                    value = valueOrUnknown(captured(KindleAccessibilityService.SOURCE_TITLE_KEY));
                    break;
                case "source_author":
                    value = valueOrUnknown(captured(KindleAccessibilityService.SOURCE_AUTHOR_KEY));
                    break;
                default:
                    value = question;
                    break;
            }
            if (xmlTemplate) {
                value = xmlEscape(value);
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private String messageTemplate(SharedPreferences preferences) {
        String template = preferences.getString(MESSAGE_TEMPLATE_KEY, DEFAULT_MESSAGE_TEMPLATE);
        return LEGACY_DEFAULT_MESSAGE_TEMPLATE.equals(template)
                || PLAIN_CONTEXT_MESSAGE_TEMPLATE.equals(template)
                || PREVIOUS_DEFAULT_MESSAGE_TEMPLATE.equals(template)
                ? DEFAULT_MESSAGE_TEMPLATE : template;
    }

    private static Pattern xmlElement(String name) {
        return Pattern.compile("<" + name + ">\\s*(.*?)\\s*</" + name + ">",
                Pattern.DOTALL);
    }

    private String xmlValue(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? xmlUnescape(matcher.group(1).trim()) : null;
    }

    private String xmlEscape(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private String xmlUnescape(String value) {
        return value.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    private int countWords(String value) {
        String text = value.trim();
        return text.isEmpty() ? 0 : text.split("\\s+").length;
    }

    private List<PromptPreset> loadPromptPresets(SharedPreferences preferences) {
        if (!preferences.contains(PROMPT_PRESETS_KEY)) {
            return defaultPromptPresets();
        }
        List<PromptPreset> presets = new ArrayList<>();
        try {
            JSONArray values = new JSONArray(preferences.getString(PROMPT_PRESETS_KEY, "[]"));
            for (int i = 0; i < values.length(); i++) {
                JSONObject value = values.getJSONObject(i);
                presets.add(new PromptPreset(value.getString("label"), value.getString("prompt")));
            }
            return presets;
        } catch (JSONException error) {
            return defaultPromptPresets();
        }
    }

    private List<PromptPreset> defaultPromptPresets() {
        List<PromptPreset> presets = new ArrayList<>();
        presets.add(new PromptPreset("EXPLAIN TERMS", "Identify up to five terms, names, allusions, "
                + "or references in the highlighted passage that a reader may not recognize. Give a "
                + "brief explanation of each in this context. Do not list ordinary words merely to fill space."));
        presets.add(new PromptPreset("WHY IT MATTERS", "Explain what role the highlighted passage "
                + "plays in the author's broader point or the surrounding discussion. Base the answer "
                + "only on the supplied text and distinguish inference from explicit evidence."));
        presets.add(new PromptPreset("HISTORICAL CONTEXT", "Give the minimum historical, cultural, "
                + "scientific, or philosophical context needed to understand the highlighted passage. "
                + "Research external facts when useful and distinguish them from the book's claims."));
        return presets;
    }

    private String serializePromptPresets(List<PromptPreset> presets) {
        JSONArray values = new JSONArray();
        for (PromptPreset preset : presets) {
            JSONObject value = new JSONObject();
            try {
                value.put("label", preset.label.trim());
                value.put("prompt", preset.prompt.trim());
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
            values.put(value);
        }
        return values.toString();
    }

    private void renderPromptEditors(LinearLayout container, List<PromptPreset> presets) {
        container.removeAllViews();
        for (int i = 0; i < presets.size(); i++) {
            int position = i;
            PromptPreset preset = presets.get(i);
            TextView heading = label("PROMPT " + (i + 1), 13, true);
            heading.setPadding(0, dp(10), 0, dp(4));
            container.addView(heading);

            EditText labelInput = input("Button label");
            labelInput.setSingleLine(true);
            labelInput.setText(preset.label);
            labelInput.addTextChangedListener(textWatcher(value -> preset.label = value));
            container.addView(labelInput);

            EditText promptInput = input("Prompt text");
            promptInput.setMinLines(3);
            promptInput.setGravity(Gravity.TOP | Gravity.START);
            promptInput.setText(preset.prompt);
            promptInput.addTextChangedListener(textWatcher(value -> preset.prompt = value));
            container.addView(promptInput);

            LinearLayout controls = new LinearLayout(this);
            Button up = smallButton("UP");
            up.setEnabled(i > 0);
            up.setOnClickListener(v -> {
                PromptPreset moved = presets.remove(position);
                presets.add(position - 1, moved);
                renderPromptEditors(container, presets);
            });
            controls.addView(up, new LinearLayout.LayoutParams(0, dp(48), 1));
            Button down = smallButton("DOWN");
            down.setEnabled(i < presets.size() - 1);
            down.setOnClickListener(v -> {
                PromptPreset moved = presets.remove(position);
                presets.add(position + 1, moved);
                renderPromptEditors(container, presets);
            });
            controls.addView(down, new LinearLayout.LayoutParams(0, dp(48), 1));
            Button remove = smallButton("REMOVE");
            remove.setOnClickListener(v -> {
                presets.remove(position);
                renderPromptEditors(container, presets);
            });
            controls.addView(remove, new LinearLayout.LayoutParams(0, dp(48), 1));
            container.addView(controls);
        }
    }

    private TextWatcher textWatcher(java.util.function.Consumer<String> onChange) {
        return new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                onChange.accept(text.toString());
            }

            @Override
            public void afterTextChanged(Editable editable) {
            }
        };
    }

    private void beginScreen() {
        stopEventStream();
        handler.removeCallbacksAndMessages(null);
        accessibilityStatusView = null;
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(Color.WHITE);
        toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.VERTICAL);
        screen.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        scrollView = new TrackingScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(14), dp(18), dp(28));
        root.setBackgroundColor(Color.WHITE);
        scrollView.addView(root);
        scrollView.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            if (userScrolling && y < oldY) {
                followChatBottom = false;
            } else if (isNearBottom()) {
                followChatBottom = true;
            }
        });
        screen.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(screen);
    }

    private void trackScrollTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                scrollTouchDownY = event.getY();
                userScrolling = true;
                break;
            case MotionEvent.ACTION_MOVE:
                if (event.getY() - scrollTouchDownY > scrollTouchSlop) {
                    followChatBottom = false;
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                userScrolling = false;
                if (isNearBottom()) {
                    followChatBottom = true;
                }
                break;
            default:
                break;
        }
    }

    private void addTopBar(String heading) {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        Button capture = smallButton("NEW");
        capture.setOnClickListener(v -> showCapture());
        bar.addView(capture, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button sessions = smallButton("CHATS");
        sessions.setOnClickListener(v -> showSessions());
        bar.addView(sessions, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button reader = smallButton(sourceLabel().toUpperCase(java.util.Locale.US));
        reader.setOnClickListener(v -> openReadingSource());
        bar.addView(reader, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button settings = smallButton("SETTINGS");
        settings.setOnClickListener(v -> showSettings());
        bar.addView(settings, new LinearLayout.LayoutParams(0, dp(48), 1));
        toolbar.addView(bar);
        if (heading.isEmpty()) {
            return;
        }
        TextView title = label(heading, 15, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(5), 0, dp(7));
        title.setBackgroundColor(0xffeeeeee);
        toolbar.addView(title, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addTitle(String text) {
        TextView title = label(text, 26, true);
        title.setPadding(0, dp(22), 0, dp(12));
        root.addView(title);
    }

    private void addSection(String text) {
        TextView section = label(text, 14, true);
        section.setPadding(0, dp(18), 0, dp(8));
        root.addView(section);
    }

    private void addContext(String heading, String value, String empty) {
        addContext(heading, value, empty, "");
    }

    private void addContext(String heading, String value, String empty, String boldPassage) {
        addSection(heading);
        String displayed = value.isEmpty() ? empty : value;
        int[] highlightRange = findNormalizedRange(value, boldPassage);
        if (!value.isEmpty() && !boldPassage.isEmpty() && highlightRange == null) {
            String warning = "[Highlight not found in captured context; showing latest captured words.]\n\n";
            displayed = warning + value;
        }
        TextView text = label(displayed, 16, false);
        if (highlightRange != null) {
            SpannableString styled = new SpannableString(displayed);
            styled.setSpan(new StyleSpan(Typeface.BOLD), highlightRange[0], highlightRange[1],
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setText(styled);
        }
        text.setMaxLines(boldPassage.isEmpty() ? 6 : 8);
        text.setTextColor(value.isEmpty() ? Color.DKGRAY : Color.BLACK);
        text.setBackgroundColor(0xffeeeeee);
        text.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.addView(text);
    }

    private void addPromptButton(String label, String prompt) {
        Button button = button(label);
        button.setOnClickListener(v -> startChat(prompt));
        root.addView(button);
    }

    private TextView addMessage(String role, String text) {
        TextView roleView = label(role, 13, true);
        roleView.setPadding(0, dp(16), 0, dp(4));
        transcript.addView(roleView);
        if ("YOU".equals(role) && addStructuredUserMessage(text)) {
            return null;
        }
        TextView message = label(text, 17, false);
        if ("OPENCODE".equals(role)) {
            markwon.setMarkdown(message, text);
        }
        message.setTextIsSelectable(true);
        message.setLineSpacing(0, 1.15f);
        transcript.addView(message);
        return message;
    }

    private boolean addStructuredUserMessage(String text) {
        String question = xmlValue(QUESTION_XML, text);
        String highlight = xmlValue(HIGHLIGHT_XML, text);
        String context = xmlValue(SURROUNDING_CONTEXT_XML, text);
        if (question == null || highlight == null || context == null) {
            Matcher plain = PLAIN_READING_MESSAGE.matcher(text);
            if (plain.matches()) {
                context = plain.group(1).trim();
                highlight = plain.group(2).trim();
                question = plain.group(3).trim();
            }
        }
        if (question == null || highlight == null || context == null) {
            return false;
        }

        String source = sourceDescription(text);
        if (!source.isEmpty()) {
            addUserMessageSection("SOURCE", source);
        }
        addUserMessageSection("QUESTION", question);
        addUserMessageSection("HIGHLIGHT", highlight);
        int contextWords = countWords(context);
        Button toggle = smallButton("SHOW CONTEXT (" + contextWords + " WORDS)");
        TextView contextView = label(context, 16, false);
        contextView.setTextIsSelectable(true);
        contextView.setVisibility(View.GONE);
        toggle.setOnClickListener(view -> {
            boolean show = contextView.getVisibility() != View.VISIBLE;
            contextView.setVisibility(show ? View.VISIBLE : View.GONE);
            toggle.setText(show ? "HIDE CONTEXT"
                    : "SHOW CONTEXT (" + contextWords + " WORDS)");
        });
        transcript.addView(toggle);
        transcript.addView(contextView);
        return true;
    }

    private String sourceDescription(String message) {
        String app = knownXmlValue(SOURCE_APP_XML, message);
        String title = knownXmlValue(SOURCE_TITLE_XML, message);
        String author = knownXmlValue(SOURCE_AUTHOR_XML, message);
        return String.join("\n", app, title, author).trim();
    }

    private String knownXmlValue(Pattern pattern, String message) {
        String value = xmlValue(pattern, message);
        return value == null || "(unknown)".equals(value) ? "" : value;
    }

    private void addUserMessageSection(String heading, String text) {
        TextView headingView = label(heading, 12, true);
        headingView.setPadding(0, dp(6), 0, dp(2));
        transcript.addView(headingView);
        TextView value = label(text, 17, false);
        value.setTextIsSelectable(true);
        transcript.addView(value);
    }

    private View addLoadingIndicator() {
        LinearLayout loading = new LinearLayout(this);
        loading.setGravity(Gravity.CENTER_VERTICAL);
        loading.setPadding(0, dp(16), 0, dp(10));
        ProgressBar progress = new ProgressBar(this);
        progress.setIndeterminate(true);
        loading.addView(progress, new LinearLayout.LayoutParams(dp(30), dp(30)));
        TextView text = label("  OPENCODE IS WORKING...", 15, true);
        loading.addView(text);
        transcript.addView(loading);
        return loading;
    }

    private boolean isNearBottom() {
        if (scrollView == null || scrollView.getChildCount() == 0) {
            return true;
        }
        View content = scrollView.getChildAt(0);
        return content.getBottom() - (scrollView.getHeight() + scrollView.getScrollY()) <= dp(48);
    }

    private String formatNumber(long value) {
        return java.text.NumberFormat.getIntegerInstance().format(value);
    }

    private void setVariantChoices(Spinner spinner, List<String> choices,
            OpenCodeClient.Model model, String preferred) {
        choices.clear();
        choices.add("");
        if (model != null) {
            choices.addAll(model.variants);
        }
        List<String> labels = new ArrayList<>();
        labels.add("Default variant");
        if (model != null) {
            labels.addAll(model.variants);
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        int selected = choices.indexOf(preferred);
        spinner.setSelection(Math.max(selected, 0));
    }

    private boolean isSavedModel(OpenCodeClient.Model model, SharedPreferences preferences) {
        return model.providerId.equals(preferences.getString(MODEL_PROVIDER_KEY, DEFAULT_MODEL_PROVIDER))
                && model.modelId.equals(preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID));
    }

    private int findSelectedModel(List<OpenCodeClient.Model> models,
            SharedPreferences preferences) {
        String provider = preferences.getString(MODEL_PROVIDER_KEY, DEFAULT_MODEL_PROVIDER);
        String modelId = preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID);
        for (int i = 0; i < models.size(); i++) {
            OpenCodeClient.Model model = models.get(i);
            if (provider.equals(model.providerId) && modelId.equals(model.modelId)) {
                return i;
            }
        }
        return models.isEmpty() ? -1 : 0;
    }

    private String selectedModelDescription(SharedPreferences preferences) {
        String model = preferences.getString(MODEL_ID_KEY, DEFAULT_MODEL_ID);
        String variant = preferences.getString(MODEL_VARIANT_KEY, DEFAULT_MODEL_VARIANT);
        return model + (variant.isEmpty() ? "" : " / " + variant);
    }

    private EditText settingInput(String heading, String value) {
        addSection(heading);
        EditText input = input("");
        input.setText(value);
        root.addView(input);
        return input;
    }

    private TextView status(String text) {
        TextView view = label(text, 15, false);
        view.setPadding(0, dp(12), 0, dp(8));
        root.addView(view);
        return view;
    }

    /** Fills the model spinner with one provider's models and selects {@code modelId} if listed. */
    private void fillProviderModels(Spinner modelSpinner, List<OpenCodeClient.Model> allModels,
            List<OpenCodeClient.Model> availableModels, String provider, String modelId) {
        availableModels.clear();
        List<String> labels = new ArrayList<>();
        int selected = 0;
        for (OpenCodeClient.Model model : allModels) {
            if (model.providerId.equals(provider)) {
                if (model.modelId.equals(modelId)) {
                    selected = availableModels.size();
                }
                availableModels.add(model);
                labels.add(model.name + " (" + model.modelId + ")");
            }
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modelSpinner.setAdapter(adapter);
        if (!availableModels.isEmpty()) {
            modelSpinner.setSelection(selected);
        }
    }

    private static String kindleModeLabel(SharedPreferences capture) {
        return KindleAccessibilityService.KINDLE_MODE_SCREENSHOTS.equals(
                capture.getString(KindleAccessibilityService.KINDLE_MODE_KEY, ""))
                ? "MODE: SCREENSHOTS (TAP TO TURN WORKS)"
                : "MODE: SCREEN READER (SWIPE TO TURN)";
    }

    private TextView label(String text, int size, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(Color.BLACK);
        view.setTextSize(size);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        }
        return view;
    }

    private Button button(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(15);
        button.setTextColor(Color.BLACK);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(4), 0, dp(4));
        button.setLayoutParams(params);
        return button;
    }

    private Button smallButton(String text) {
        Button button = button(text);
        button.setTextSize(12);
        button.setMinWidth(dp(78));
        button.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(48)));
        return button;
    }

    private EditText input(String hint) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setTextSize(17);
        input.setTextColor(Color.BLACK);
        input.setHintTextColor(Color.DKGRAY);
        input.setPadding(dp(10), dp(10), dp(10), dp(10));
        return input;
    }

    private void openReadingSource() {
        String sourcePackage = captured(KindleAccessibilityService.SOURCE_PACKAGE_KEY);
        if (sourcePackage.isEmpty()) {
            sourcePackage = KindleAccessibilityService.KINDLE_PACKAGE;
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(sourcePackage);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(launch);
        } else if (statusView != null) {
            statusView.setText("Could not open " + sourceLabel() + ".");
        }
    }

    private String sourceLabel() {
        String label = captured(KindleAccessibilityService.SOURCE_LABEL_KEY);
        return label.isEmpty() ? "Kindle" : label;
    }

    private void openAccessibilitySetup() {
        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
    }

    private static boolean listsComponent(String list, ComponentName component) {
        if (list == null) {
            return false;
        }
        for (String entry : list.split(":")) {
            if (component.equals(ComponentName.unflattenFromString(entry.trim()))) {
                return true;
            }
        }
        return false;
    }

    private void updateAccessibilityStatus() {
        if (accessibilityStatusView == null) {
            return;
        }
        ComponentName service = new ComponentName(this, KindleAccessibilityService.class);
        // Settings may hold either form ("pkg/.Class" or "pkg/pkg.Class"); see listsComponent.
        String enabledServices = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String buttonTargets = Settings.Secure.getString(
                getContentResolver(), "accessibility_button_targets");
        boolean accessibilityEnabled = Settings.Secure.getInt(
                getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1;
        boolean serviceEnabled = listsComponent(enabledServices, service);
        boolean buttonAssigned = listsComponent(buttonTargets, service);
        accessibilityStatusView.setText("ANDROID ACCESSIBILITY: "
                + (accessibilityEnabled ? "ON" : "OFF")
                + "\nCAPTURE SERVICE: " + (serviceEnabled ? "ENABLED" : "DISABLED")
                + "\nFLOATING BUTTON: " + (buttonAssigned ? "ASSIGNED" : "NOT ASSIGNED")
                + "\nBOOX APP FREEZE: Check manually in BOOX app settings");
    }

    /** The bridge, pointed at the saved connection settings. */
    private OpenCodeClient client() {
        SharedPreferences preferences = getSharedPreferences(SETTINGS, MODE_PRIVATE);
        openCode.setConnection(
                preferences.getString(SERVER_KEY, DEFAULT_SERVER),
                preferences.getString(TOKEN_KEY, ""),
                preferences.getString(DIRECTORY_KEY, DEFAULT_DIRECTORY));
        return openCode;
    }

    private void setButtonsEnabled(boolean enabled) {
        setButtonsEnabled(root, enabled);
    }

    private void setButtonsEnabled(View view, boolean enabled) {
        if (view instanceof Button) {
            view.setEnabled(enabled);
        } else if (view instanceof LinearLayout) {
            LinearLayout layout = (LinearLayout) view;
            for (int i = 0; i < layout.getChildCount(); i++) {
                setButtonsEnabled(layout.getChildAt(i), enabled);
            }
        }
    }

    private void showError(Exception error) {
        runOnUiThread(() -> {
            if (statusView != null) {
                statusView.setText(error.getMessage() == null ? error.toString() : error.getMessage());
            }
        });
    }

    private String captured(String key) {
        return getSharedPreferences(KindleAccessibilityService.PREFS, MODE_PRIVATE)
                .getString(key, "").trim();
    }

    private String capturedHistory() {
        SharedPreferences preferences = getSharedPreferences(
                KindleAccessibilityService.PREFS, MODE_PRIVATE);
        try {
            JSONArray pages = new JSONArray(preferences.getString(
                    KindleAccessibilityService.HISTORY_TEXT_KEY, "[]"));
            StringBuilder history = new StringBuilder();
            for (int i = 0; i < pages.length(); i++) {
                String page = pages.optString(i).trim();
                if (!page.isEmpty()) {
                    if (history.length() > 0) {
                        history.append("\n\n");
                    }
                    history.append("EARLIER PAGE ").append(i + 1).append('\n').append(page);
                }
            }
            if (history.length() > 0) {
                return history.toString();
            }
        } catch (JSONException ignored) {
        }
        return captured(KindleAccessibilityService.PREVIOUS_TEXT_KEY);
    }

    private String capturedSurroundingContext() {
        SharedPreferences settings = getSharedPreferences(SETTINGS, MODE_PRIVATE);
        return capturedSurroundingContext(settings.getInt(
                CONTEXT_WORD_LIMIT_KEY, DEFAULT_CONTEXT_WORD_LIMIT));
    }

    private String capturedSurroundingContext(int maxWords) {
        SharedPreferences preferences = getSharedPreferences(
                KindleAccessibilityService.PREFS, MODE_PRIVATE);
        List<String> snapshots = new ArrayList<>();
        try {
            JSONArray history = new JSONArray(preferences.getString(
                    KindleAccessibilityService.HISTORY_TEXT_KEY, "[]"));
            for (int i = 0; i < history.length(); i++) {
                addSnapshot(snapshots, history.optString(i));
            }
            if (snapshots.isEmpty()) {
                addSnapshot(snapshots, preferences.getString(
                        KindleAccessibilityService.PREVIOUS_TEXT_KEY, ""));
            }
        } catch (JSONException ignored) {
            addSnapshot(snapshots, preferences.getString(
                    KindleAccessibilityService.PREVIOUS_TEXT_KEY, ""));
        }
        addSnapshot(snapshots, preferences.getString(
                KindleAccessibilityService.CURRENT_TEXT_KEY, ""));
        return contextAroundHighlight(String.join("\n\n", snapshots),
                captured(KindleAccessibilityService.SELECTED_TEXT_KEY),
                maxWords);
    }

    private void addSnapshot(List<String> snapshots, String value) {
        String text = value.trim();
        if (text.isEmpty()) {
            return;
        }
        if (!snapshots.isEmpty()) {
            int lastIndex = snapshots.size() - 1;
            String previous = snapshots.get(lastIndex);
            if (text.contains(previous)) {
                snapshots.set(lastIndex, text);
                return;
            }
            if (previous.contains(text)) {
                return;
            }
        }
        snapshots.add(text);
    }

    private String contextAroundHighlight(String text, String highlight, int maxWords) {
        List<Integer> wordStarts = new ArrayList<>();
        List<Integer> wordEnds = new ArrayList<>();
        List<String> words = new ArrayList<>();
        Matcher matcher = NORMALIZED_WORD_PATTERN.matcher(text);
        while (matcher.find()) {
            wordStarts.add(matcher.start());
            wordEnds.add(matcher.end());
            words.add(matcher.group().toLowerCase(java.util.Locale.ROOT));
        }
        if (words.size() <= maxWords) {
            return text;
        }

        List<String> highlightWords = new ArrayList<>();
        Matcher highlightMatcher = NORMALIZED_WORD_PATTERN.matcher(highlight);
        while (highlightMatcher.find()) {
            highlightWords.add(highlightMatcher.group().toLowerCase(java.util.Locale.ROOT));
        }
        int highlightStart = findLastWordSequence(words, highlightWords);
        int start;
        if (highlightStart < 0) {
            start = words.size() - maxWords;
        } else if (highlightWords.size() >= maxWords) {
            start = highlightStart + (highlightWords.size() - maxWords) / 2;
        } else {
            int wordsBefore = (maxWords - highlightWords.size()) / 2;
            start = Math.max(0, highlightStart - wordsBefore);
            start = Math.min(start, words.size() - maxWords);
        }
        int end = start + maxWords;
        String result = text.substring(wordStarts.get(start), wordEnds.get(end - 1));
        if (start > 0) {
            result = "[" + start + " earlier words omitted.]\n\n" + result;
        }
        if (end < words.size()) {
            result += "\n\n[" + (words.size() - end) + " later words omitted.]";
        }
        return result;
    }

    private int[] findNormalizedRange(String text, String passage) {
        if (text.isEmpty() || passage.isEmpty()) {
            return null;
        }
        List<String> words = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        Matcher textMatcher = NORMALIZED_WORD_PATTERN.matcher(text);
        while (textMatcher.find()) {
            words.add(textMatcher.group().toLowerCase(java.util.Locale.ROOT));
            starts.add(textMatcher.start());
            ends.add(textMatcher.end());
        }
        List<String> passageWords = new ArrayList<>();
        Matcher passageMatcher = NORMALIZED_WORD_PATTERN.matcher(passage);
        while (passageMatcher.find()) {
            passageWords.add(passageMatcher.group().toLowerCase(java.util.Locale.ROOT));
        }
        int start = findLastWordSequence(words, passageWords);
        return start < 0 ? null : new int[] {
                starts.get(start), ends.get(start + passageWords.size() - 1)
        };
    }

    private int findLastWordSequence(List<String> words, List<String> sequence) {
        if (sequence.isEmpty() || sequence.size() > words.size()) {
            return -1;
        }
        for (int start = words.size() - sequence.size(); start >= 0; start--) {
            boolean matches = true;
            for (int i = 0; i < sequence.size(); i++) {
                if (!words.get(start + i).equals(sequence.get(i))) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                return start;
            }
        }
        return -1;
    }

    private void handleStreamEvent(JSONObject event) {
        String kind = event.optString("kind");
        long now = android.os.SystemClock.elapsedRealtime();
        if ("busy".equals(kind) || streamEventStart == 0) {
            streamEventStart = now;
        }
        if (!"text.delta".equals(kind)) {
            android.util.Log.d("ReadingChat", kind + " +" + (now - streamEventStart) + "ms");
        }
        String messageId = event.optString("messageId");
        switch (event.optString("kind")) {
            case "connected":
                if (event.optBoolean("reconnected")) {
                    // Events may have been missed while the stream was down.
                    loadMessages();
                }
                break;
            case "disconnected":
                statusView.setText("Reconnecting to OpenCode...");
                break;
            case "busy":
                statusView.setText("OpenCode is working...");
                break;
            case "message":
                beginStreamingMessage(messageId);
                statusView.setText("OpenCode is working...");
                // Picks up the prompt this step answers, now that the server has stored it.
                if (pendingMessageId != null) {
                    loadMessages();
                }
                break;
            case "reasoning":
                statusView.setText("Thinking...");
                break;
            case "text.delta":
                beginStreamingMessage(messageId);
                streamingText = event.optString("text");
                streamingFromStart = event.optBoolean("fromStart", true);
                if (!streamTextRefreshScheduled) {
                    streamTextRefreshScheduled = true;
                    handler.postDelayed(streamTextRefresh, STREAM_REFRESH_MS);
                }
                break;
            case "text.done":
                beginStreamingMessage(messageId);
                streamingText = event.optString("text");
                streamingFromStart = true;
                renderStreamingText();
                break;
            case "tool":
                if ("started".equals(event.optString("status"))) {
                    String tool = event.optString("tool");
                    statusView.setText(tool.isEmpty() ? "Using a tool..." : "Using " + tool + "...");
                } else {
                    statusView.setText("OpenCode is working...");
                }
                break;
            case "retry":
                statusView.setText("Retrying...");
                break;
            case "blocked":
                statusView.setText("OpenCode is waiting: " + event.optString("message"));
                break;
            case "usage":
                showSessionUsage(OpenCodeClient.Usage.fromJson(event.optJSONObject("usage")));
                break;
            case "idle":
                renderStreamingText();
                pendingMessageId = null;
                loadMessages();
                break;
            case "error":
                renderStreamingText();
                pendingMessageId = null;
                statusView.setText(event.optString("message"));
                loadMessages();
                break;
            default:
                break;
        }
    }

    private void beginStreamingMessage(String messageId) {
        if (messageId.isEmpty() || messageId.equals(streamingMessageId)) {
            return;
        }
        streamingMessageId = messageId;
        streamingText = "";
        streamingFromStart = true;
        if (transcript == null) {
            return;
        }
        if (streamingLoadingView != null) {
            transcript.removeView(streamingLoadingView);
        }
        streamingMessageView = addMessage("OPENCODE", "Thinking...");
        streamingLoadingView = addLoadingIndicator();
        scrollChatToBottom();
    }

    /** What the events have delivered of the message being written. */
    private String streamingDisplayText() {
        // Joining a chat mid-answer loses the beginning until the server sends the whole text.
        return streamingFromStart || streamingText.isEmpty()
                ? streamingText : "[...] " + streamingText;
    }

    private void renderStreamingText() {
        if (streamingMessageView == null) {
            return;
        }
        String text = streamingDisplayText();
        markwon.setMarkdown(streamingMessageView, text.isEmpty() ? "Thinking..." : text);
        statusView.setText(text.isEmpty() ? "Thinking..." : "Responding...");
        scrollChatToBottom();
    }

    private void scrollChatToBottom() {
        if (followChatBottom && scrollView != null) {
            scrollView.post(() -> {
                if (followChatBottom && !userScrolling) {
                    scrollView.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private void startEventStream() {
        stopEventStream();
        if (!polling || sessionId == null) {
            return;
        }
        int generation = ++eventStreamGeneration;
        String subscription = "chat-" + generation;
        String session = sessionId;
        subscriptionId = subscription;
        OpenCodeClient client = client();
        OpenCodeClient.EventListener listener = new OpenCodeClient.EventListener() {
            @Override
            public void onSessionEvent(JSONObject event) {
                handler.post(() -> {
                    if (polling && generation == eventStreamGeneration) {
                        handleStreamEvent(event);
                    }
                });
            }

            @Override
            public void onSubscriptionLost(String message) {
                // The WebView behind the bridge went away. A new subscription brings it back.
                handler.postDelayed(() -> {
                    if (polling && generation == eventStreamGeneration) {
                        startEventStream();
                        loadMessages();
                    }
                }, 1_000);
            }
        };
        network.execute(() -> {
            try {
                client.subscribe(subscription, session, listener);
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (polling && generation == eventStreamGeneration) {
                        showError(error);
                    }
                });
            }
        });
    }

    private void stopEventStream() {
        eventStreamGeneration++;
        streamTextRefreshScheduled = false;
        handler.removeCallbacks(streamTextRefresh);
        String subscription = subscriptionId;
        subscriptionId = null;
        if (subscription != null && !network.isShutdown()) {
            network.execute(() -> {
                try {
                    openCode.unsubscribe(subscription);
                } catch (Exception ignored) {
                    // The subscription is already detached on this side.
                }
            });
        }
    }

    private String valueOrNone(String value) {
        return value.isEmpty() ? "(none captured)" : value;
    }

    private String valueOrUnknown(String value) {
        return value.isEmpty() ? "(unknown)" : value;
    }

    private void acceptSharedText(Intent intent) {
        CharSequence selected;
        if (Intent.ACTION_PROCESS_TEXT.equals(intent.getAction())) {
            selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
        } else if (Intent.ACTION_SEND.equals(intent.getAction()) && "text/plain".equals(intent.getType())) {
            selected = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        } else {
            return;
        }
        if (!TextUtils.isEmpty(selected)) {
            getSharedPreferences(KindleAccessibilityService.PREFS, MODE_PRIVATE)
                    .edit().putString(KindleAccessibilityService.SELECTED_TEXT_KEY, selected.toString()).apply();
        }
    }

    private void acceptCaptureIntent(Intent intent) {
        readClipboardOnResume = intent.getBooleanExtra(
                KindleAccessibilityService.READ_CLIPBOARD_EXTRA, false);
    }

    private void captureClipboardText() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = clipboard.getPrimaryClip();
        CharSequence value = clip != null && clip.getItemCount() > 0
                ? clip.getItemAt(0).coerceToText(this) : null;
        if (value != null && !value.toString().trim().isEmpty()) {
            getSharedPreferences(KindleAccessibilityService.PREFS, MODE_PRIVATE)
                    .edit().putString(KindleAccessibilityService.SELECTED_TEXT_KEY,
                            value.toString().trim()).apply();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        polling = false;
        stopEventStream();
        handler.removeCallbacksAndMessages(null);
        network.shutdownNow();
        openCode.destroy();
        super.onDestroy();
    }
}

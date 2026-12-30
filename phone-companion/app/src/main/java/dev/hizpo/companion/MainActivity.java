package dev.hizpo.companion;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.util.Base64;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.transition.AutoTransition;
import androidx.transition.TransitionManager;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public final class MainActivity extends AppCompatActivity {
    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newCachedThreadPool();
    private final Gson gson = new Gson();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.MINUTES)
            .build();

    private Prefs prefs;
    private BridgeService service;
    private boolean bound;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean speakReplies = true;

    private ViewGroup rootContainer;
    private MaterialToolbar toolbar;
    private View statusDot;
    private TextView tvStatusSummary;
    private MaterialCardView statusPillCard;
    private MaterialButton btnModelPicker;
    private MaterialButtonToggleGroup workspaceToggleGroup;
    private LinearProgressIndicator progressBusy;
    private LinearLayout chatContainer;
    private ScrollView chatScroll;
    private View emptyState;
    private View recordingBanner;
    private EditText promptInput;
    private MaterialButton btnSend;
    private MaterialButton btnMic;

    private final List<ModelItem> models = new ArrayList<>();
    private String activeThreadId;
    private boolean busy;
    private boolean recording;
    private MediaRecorder recorder;
    private File recordingFile;

    private static final class ModelItem {
        final String label, provider, model;
        final boolean available;

        ModelItem(String label, String provider, String model, boolean available) {
            this.label = label;
            this.provider = provider;
            this.model = model;
            this.available = available;
        }

        String displayLabel() {
            return label + (available ? "" : " (not signed in)");
        }
    }

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((BridgeService.LocalBinder) binder).getService();
            bound = true;
            service.setStateListener((connected, detail, huIp) -> main.post(() -> updateStatusStrip(connected, detail, huIp)));
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);

        prefs = new Prefs(this);
        Intent launch = getIntent();
        if (launch != null) {
            String extUrl = launch.getStringExtra("bridge_url");
            String extTok = launch.getStringExtra("bridge_token");
            String extT3 = launch.getStringExtra("t3_url");
            String extCfId = launch.getStringExtra("cf_client_id");
            String extCfSec = launch.getStringExtra("cf_client_secret");
            if (extUrl != null && !extUrl.trim().isEmpty()) prefs.setBridgeUrl(extUrl);
            if (extTok != null && !extTok.trim().isEmpty()) prefs.setToken(extTok);
            if (extT3 != null && !extT3.trim().isEmpty()) prefs.setT3Url(extT3);
            if (extCfId != null && extCfSec != null) prefs.setCfAccess(extCfId, extCfSec);
        }

        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
        }

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                tts.setLanguage(Locale.US);
                ttsReady = true;
            }
        });

        setContentView(R.layout.activity_main);
        bindViews();
        applyInsets();
        setupInteractions();

        Intent svc = new Intent(this, BridgeService.class);
        startForegroundService(svc);
        bindService(svc, conn, Context.BIND_AUTO_CREATE);

        if (prefs.getToken().isEmpty()) {
            showSettingsSheet();
        } else {
            refreshModels();
        }
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            if (service != null) service.setStateListener(null);
            unbindService(conn);
            bound = false;
        }
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        stopRecordingQuietly();
        bg.shutdownNow();
        super.onDestroy();
    }

    private void bindViews() {
        rootContainer = findViewById(R.id.rootContainer);
        toolbar = findViewById(R.id.toolbar);
        statusDot = findViewById(R.id.statusDot);
        tvStatusSummary = findViewById(R.id.tvStatusSummary);
        statusPillCard = findViewById(R.id.statusPillCard);
        btnModelPicker = findViewById(R.id.btnModelPicker);
        workspaceToggleGroup = findViewById(R.id.workspaceToggleGroup);
        progressBusy = findViewById(R.id.progressBusy);
        chatContainer = findViewById(R.id.chatContainer);
        chatScroll = findViewById(R.id.chatScroll);
        emptyState = findViewById(R.id.emptyState);
        recordingBanner = findViewById(R.id.recordingBanner);
        promptInput = findViewById(R.id.promptInput);
        btnSend = findViewById(R.id.btnSend);
        btnMic = findViewById(R.id.btnMic);

        btnModelPicker.setText(prefs.getModel());
        boolean isBranch = "worktree".equals(prefs.getWorkspaceMode());
        workspaceToggleGroup.check(isBranch ? R.id.btnModeBranch : R.id.btnModeMain);
    }

    private void applyInsets() {
        View topHeader = findViewById(R.id.topHeader);
        View composerBar = findViewById(R.id.composerBar);
        final int composerBaseBottom = composerBar.getPaddingBottom();
        final int composerBaseLeft = composerBar.getPaddingLeft();
        final int composerBaseRight = composerBar.getPaddingRight();

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            topHeader.setPadding(sys.left, sys.top, sys.right, 0);
            int bottomInset = Math.max(sys.bottom, ime.bottom);
            composerBar.setPadding(
                    composerBaseLeft + sys.left,
                    composerBar.getPaddingTop(),
                    composerBaseRight + sys.right,
                    composerBaseBottom + bottomInset);
            return insets;
        });
    }

    private void setupInteractions() {
        toolbar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_new_thread) {
                activeThreadId = null;
                chatContainer.removeAllViews();
                emptyState.setVisibility(View.VISIBLE);
                showSnack("Started a fresh T3 thread");
                return true;
            } else if (id == R.id.action_toggle_tts) {
                speakReplies = !speakReplies;
                if (!speakReplies && tts != null) tts.stop();
                updateTtsMenuItem(item);
                showSnack(speakReplies ? "Spoken replies on" : "Spoken replies muted");
                return true;
            } else if (id == R.id.action_open_t3) {
                openT3App();
                return true;
            } else if (id == R.id.action_rollback) {
                showRollbackSheet();
                return true;
            } else if (id == R.id.action_settings) {
                showSettingsSheet();
                return true;
            }
            return false;
        });

        statusPillCard.setOnClickListener(v -> {
            if (service != null) {
                service.reconnect();
                showSnack("Re-probing car ADB…");
            }
        });

        btnModelPicker.setOnClickListener(v -> showModelPickerDialog());

        workspaceToggleGroup.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) return;
            prefs.setWorkspaceMode(checkedId == R.id.btnModeBranch ? "worktree" : "direct");
        });

        findViewById(R.id.btnQuickT3).setOnClickListener(v -> openT3App());
        findViewById(R.id.btnQuickRollback).setOnClickListener(v -> showRollbackSheet());

        btnMic.setOnClickListener(v -> startVoiceInput());
        btnSend.setOnClickListener(v -> submitTypedPrompt());
        promptInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTypedPrompt();
                return true;
            }
            return false;
        });
    }

    private void updateTtsMenuItem(MenuItem item) {
        item.setIcon(speakReplies ? R.drawable.ic_volume_up : R.drawable.ic_volume_off);
    }

    private void openT3App() {
        Intent launchT3 = getPackageManager().getLaunchIntentForPackage("com.t3tools.t3code");
        if (launchT3 != null) {
            startActivity(launchT3);
        } else {
            showSnack("T3 Code app not installed");
        }
    }

    private void submitTypedPrompt() {
        String txt = promptInput.getText().toString().trim();
        if (!txt.isEmpty()) {
            promptInput.setText("");
            sendPrompt(txt);
        }
    }

    private void updateStatusStrip(boolean connected, String detail, String huIp) {
        String pi = connected ? "Pi 5 Live" : detail;
        String car = huIp != null ? ("Car ADB " + huIp) : "Car Offline";
        tvStatusSummary.setText(pi + " · " + car);

        int dotColor;
        int cardBg;
        int textColor;
        if (connected && huIp != null) {
            dotColor = MaterialColors.getColor(statusDot, androidx.appcompat.R.attr.colorPrimary);
            cardBg = MaterialColors.getColor(statusPillCard, com.google.android.material.R.attr.colorPrimaryContainer);
            textColor = MaterialColors.getColor(tvStatusSummary, com.google.android.material.R.attr.colorOnPrimaryContainer);
        } else if (connected) {
            dotColor = MaterialColors.getColor(statusDot, com.google.android.material.R.attr.colorSecondary);
            cardBg = MaterialColors.getColor(statusPillCard, com.google.android.material.R.attr.colorSecondaryContainer);
            textColor = MaterialColors.getColor(tvStatusSummary, com.google.android.material.R.attr.colorOnSecondaryContainer);
        } else {
            dotColor = MaterialColors.getColor(statusDot, com.google.android.material.R.attr.colorOutline);
            cardBg = MaterialColors.getColor(statusPillCard, com.google.android.material.R.attr.colorSurfaceContainer);
            textColor = MaterialColors.getColor(tvStatusSummary, com.google.android.material.R.attr.colorOnSurface);
        }
        statusDot.setBackgroundTintList(ColorStateList.valueOf(dotColor));
        statusPillCard.setCardBackgroundColor(cardBg);
        tvStatusSummary.setTextColor(textColor);
    }

    private void showModelPickerDialog() {
        if (models.isEmpty()) {
            refreshModels();
            showSnack("Loading models from Pi 5…");
            return;
        }
        String[] labels = new String[models.size()];
        int checked = -1;
        String current = prefs.getModel();
        for (int i = 0; i < models.size(); i++) {
            ModelItem m = models.get(i);
            labels[i] = m.displayLabel();
            if (m.model.equals(current)) checked = i;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("Select model")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    ModelItem m = models.get(which);
                    prefs.setModel(m.provider, m.model);
                    btnModelPicker.setText(m.label);
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startVoiceInput() {
        if (busy) {
            showSnack("Agent is currently working…");
            return;
        }
        if (recording) {
            stopAndSendRecording();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 102);
            showSnack("Grant microphone permission, then tap mic again");
            return;
        }
        try {
            recordingFile = new File(getCacheDir(), "voice_" + System.currentTimeMillis() + ".m4a");
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(16000);
            recorder.setAudioEncodingBitRate(32000);
            recorder.setOutputFile(recordingFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            recording = true;
            updateRecordingUi(true);
        } catch (Exception e) {
            stopRecordingQuietly();
            showSnack("Mic error: " + e.getMessage());
        }
    }

    private void updateRecordingUi(boolean isRecording) {
        AutoTransition t = new AutoTransition();
        t.setDuration(180);
        TransitionManager.beginDelayedTransition(rootContainer, t);
        recordingBanner.setVisibility(isRecording ? View.VISIBLE : View.GONE);

        if (isRecording) {
            btnMic.setIconResource(R.drawable.ic_stop);
            int errBg = MaterialColors.getColor(btnMic, androidx.appcompat.R.attr.colorError);
            int errFg = MaterialColors.getColor(btnMic, com.google.android.material.R.attr.colorOnError);
            btnMic.setBackgroundTintList(ColorStateList.valueOf(errBg));
            btnMic.setIconTint(ColorStateList.valueOf(errFg));
        } else {
            btnMic.setIconResource(R.drawable.ic_mic);
            int tonalBg = MaterialColors.getColor(btnMic, com.google.android.material.R.attr.colorSecondaryContainer);
            int tonalFg = MaterialColors.getColor(btnMic, com.google.android.material.R.attr.colorOnSecondaryContainer);
            btnMic.setBackgroundTintList(ColorStateList.valueOf(tonalBg));
            btnMic.setIconTint(ColorStateList.valueOf(tonalFg));
        }
    }

    private void stopAndSendRecording() {
        File f = recordingFile;
        stopRecordingQuietly();
        if (f == null || !f.exists() || f.length() == 0) return;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] bytes = new byte[(int) f.length()];
            int off = 0;
            while (off < bytes.length) {
                int n = fis.read(bytes, off, bytes.length - off);
                if (n < 0) break;
                off += n;
            }
            String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
            sendAudioPrompt(b64);
        } catch (Exception e) {
            showSnack("Audio read failed: " + e.getMessage());
        } finally {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private void stopRecordingQuietly() {
        boolean wasRecording = recording;
        recording = false;
        if (wasRecording && btnMic != null) {
            updateRecordingUi(false);
        }
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
        }
    }

    private void sendAudioPrompt(String audioBase64) {
        if (busy) return;
        setBusy(true);
        addSystemNote("Transcribing with Pi 5 Whisper & thinking (" + prefs.getModel() + ")…");
        bg.execute(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("audioBase64", audioBase64);
                body.addProperty("mimeType", "audio/mp4");
                if (activeThreadId != null) body.addProperty("threadId", activeThreadId);
                body.addProperty("provider", prefs.getProvider());
                body.addProperty("model", prefs.getModel());
                body.addProperty("workspaceMode", prefs.getWorkspaceMode());

                JsonObject resp = apiPost("/api/prompt", body);
                activeThreadId = resp.get("threadId").getAsString();
                String transcript = resp.has("transcript") ? resp.get("transcript").getAsString() : "";
                String mode = resp.get("mode").getAsString();
                String spoken = resp.has("spoken") ? resp.get("spoken").getAsString() : "";
                String full = resp.has("fullReply") ? resp.get("fullReply").getAsString() : spoken;

                main.post(() -> {
                    setBusy(false);
                    if (!transcript.isEmpty()) addUserBubble(transcript);
                    if (speakReplies && ttsReady && !spoken.isEmpty()) {
                        tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "car-reply");
                    }
                    if ("PLAN".equals(mode)) {
                        addPlanCard(activeThreadId, spoken, full);
                    } else {
                        addAgentCard("Answer", full);
                    }
                });
            } catch (Exception e) {
                main.post(() -> {
                    setBusy(false);
                    addSystemNote("Error: " + e.getMessage());
                });
            }
        });
    }

    private void refreshModels() {
        bg.execute(() -> {
            try {
                JsonObject res = apiGet("/api/models");
                List<ModelItem> loaded = new ArrayList<>();
                JsonArray arr = res.getAsJsonArray("models");
                if (arr != null) {
                    for (JsonElement el : arr) {
                        JsonObject m = el.getAsJsonObject();
                        loaded.add(new ModelItem(
                                m.get("label").getAsString(),
                                m.get("provider").getAsString(),
                                m.get("model").getAsString(),
                                m.has("available") && m.get("available").getAsBoolean()));
                    }
                }
                main.post(() -> {
                    models.clear();
                    models.addAll(loaded);
                    String current = prefs.getModel();
                    String matchedLabel = null;
                    for (ModelItem m : models) {
                        if (m.model.equals(current)) {
                            matchedLabel = m.label;
                            break;
                        }
                    }
                    if (matchedLabel == null && !models.isEmpty()) {
                        ModelItem first = models.get(0);
                        prefs.setModel(first.provider, first.model);
                        matchedLabel = first.label;
                    }
                    if (matchedLabel != null) {
                        btnModelPicker.setText(matchedLabel);
                    }
                });
            } catch (Exception e) {
                main.post(() -> showSnack("Could not reach Pi 5 (" + e.getMessage() + ")"));
            }
        });
    }

    private void sendPrompt(String text) {
        if (busy) {
            showSnack("Agent is currently working…");
            return;
        }
        setBusy(true);
        addUserBubble(text);
        addSystemNote("Thinking (" + prefs.getModel() + ")…");

        bg.execute(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("text", text);
                if (activeThreadId != null) body.addProperty("threadId", activeThreadId);
                body.addProperty("provider", prefs.getProvider());
                body.addProperty("model", prefs.getModel());
                body.addProperty("workspaceMode", prefs.getWorkspaceMode());

                JsonObject resp = apiPost("/api/prompt", body);
                activeThreadId = resp.get("threadId").getAsString();
                String mode = resp.get("mode").getAsString();
                String spoken = resp.has("spoken") ? resp.get("spoken").getAsString() : "";
                String full = resp.has("fullReply") ? resp.get("fullReply").getAsString() : spoken;

                main.post(() -> {
                    setBusy(false);
                    if (speakReplies && ttsReady && !spoken.isEmpty()) {
                        tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "car-reply");
                    }
                    if ("PLAN".equals(mode)) {
                        addPlanCard(activeThreadId, spoken, full);
                    } else {
                        addAgentCard("Answer", full);
                    }
                });
            } catch (Exception e) {
                main.post(() -> {
                    setBusy(false);
                    addSystemNote("Error: " + e.getMessage());
                });
            }
        });
    }

    private void approvePlan(String threadId, String workspaceMode) {
        if (busy) return;
        setBusy(true);
        addSystemNote("Approved (" + ("worktree".equals(workspaceMode) ? "New Branch" : "Main") + ") — building & testing on Pi 5…");

        bg.execute(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("workspaceMode", workspaceMode);
                body.addProperty("provider", prefs.getProvider());
                body.addProperty("model", prefs.getModel());

                JsonObject resp = apiPost("/api/threads/" + threadId + "/approve", body);
                activeThreadId = resp.get("threadId").getAsString();
                String spoken = resp.has("spoken") ? resp.get("spoken").getAsString() : "Build complete.";
                String full = resp.has("fullReply") ? resp.get("fullReply").getAsString() : spoken;
                JsonObject build = resp.has("build") && resp.get("build").isJsonObject()
                        ? resp.getAsJsonObject("build") : null;

                // Pre-cache APKs into offline RollbackVault immediately
                if (build != null && service != null && build.has("artifacts")) {
                    String buildId = build.get("buildId").getAsString();
                    for (JsonElement el : build.getAsJsonArray("artifacts")) {
                        String target = el.getAsJsonObject().get("target").getAsString();
                        try {
                            service.getRollbackVault().cacheBuildApk(prefs, buildId, target);
                        } catch (Exception ignored) {}
                    }
                }

                main.post(() -> {
                    setBusy(false);
                    if (speakReplies && ttsReady && !spoken.isEmpty()) {
                        tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "car-build");
                    }
                    if (build != null) {
                        addBuildReadyCard(build, spoken, full);
                    } else {
                        addAgentCard("Completed", full);
                    }
                });
            } catch (Exception e) {
                main.post(() -> {
                    setBusy(false);
                    addSystemNote("Build failed: " + e.getMessage());
                });
            }
        });
    }

    private void confirmAndApplyBuild(String buildId, String summary) {
        new MaterialAlertDialogBuilder(this)
                .setTitle("Apply update on car?")
                .setMessage(summary + "\n\nThis will install the APK over live ADB and briefly restart the app (~2 s).")
                .setPositiveButton("Apply now", (d, w) -> {
                    setBusy(true);
                    addSystemNote("Installing " + buildId + " on head unit…");
                    bg.execute(() -> {
                        try {
                            apiPost("/api/builds/" + buildId + "/apply", new JsonObject());
                            main.post(() -> {
                                setBusy(false);
                                addSystemNote("Update applied on head unit!");
                                if (speakReplies && ttsReady) {
                                    tts.speak("Update installed.", TextToSpeech.QUEUE_FLUSH, null, "car-applied");
                                }
                            });
                        } catch (Exception e) {
                            main.post(() -> {
                                setBusy(false);
                                addSystemNote("Apply failed: " + e.getMessage());
                            });
                        }
                    });
                })
                .setNegativeButton("Later", null)
                .show();
    }

    private void showRollbackSheet() {
        if (service == null) {
            showSnack("Bridge service starting…");
            return;
        }
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        View view = LayoutInflater.from(this).inflate(R.layout.sheet_rollback, null);
        sheet.setContentView(view);

        LinearLayout listContainer = view.findViewById(R.id.rollbackListContainer);
        RollbackVault vault = service.getRollbackVault();
        List<RollbackVault.Entry> all = new ArrayList<>();
        all.addAll(vault.list("launcher"));
        all.addAll(vault.list("aa-receiver"));

        if (all.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No cached APKs yet. Builds are automatically cached here before applying so you can roll back offline anytime.");
            empty.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
            empty.setTextColor(MaterialColors.getColor(empty, com.google.android.material.R.attr.colorOnSurfaceVariant));
            listContainer.addView(empty);
        } else {
            SimpleDateFormat fmt = new SimpleDateFormat("MMM d · HH:mm", Locale.US);
            LayoutInflater inflater = LayoutInflater.from(this);
            for (RollbackVault.Entry entry : all) {
                View row = inflater.inflate(R.layout.item_rollback_entry, listContainer, false);
                TextView tvTitle = row.findViewById(R.id.tvRollbackTitle);
                TextView tvMeta = row.findViewById(R.id.tvRollbackMeta);
                tvTitle.setText(entry.target + " · " + entry.buildId);
                long mb = Math.max(1, entry.sizeBytes / (1024 * 1024));
                tvMeta.setText(mb + " MB · " + fmt.format(new Date(entry.savedAtMs)));
                row.setOnClickListener(v -> {
                    sheet.dismiss();
                    addSystemNote("Rolling back " + entry.target + " (" + entry.buildId + ") offline…");
                    bg.execute(() -> {
                        try {
                            String out = vault.restoreOffline(service.getWifiTracker(), prefs, entry);
                            main.post(() -> addSystemNote("Rollback complete: " + out));
                        } catch (Exception e) {
                            main.post(() -> addSystemNote("Rollback failed: " + e.getMessage()));
                        }
                    });
                });
                listContainer.addView(row);
            }
        }

        sheet.show();
    }

    private void showSettingsSheet() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        View view = LayoutInflater.from(this).inflate(R.layout.sheet_settings, null);
        sheet.setContentView(view);

        TextInputEditText etUrl = view.findViewById(R.id.etBridgeUrl);
        TextInputEditText etTok = view.findViewById(R.id.etToken);
        TextInputEditText etCfId = view.findViewById(R.id.etCfId);
        TextInputEditText etCfSec = view.findViewById(R.id.etCfSecret);
        TextInputEditText etHuIp = view.findViewById(R.id.etHuIp);
        MaterialSwitch switchForce = view.findViewById(R.id.switchForceConnect);

        etUrl.setText(prefs.getBridgeUrl());
        etTok.setText(prefs.getToken());
        etCfId.setText(prefs.getCfClientId());
        etCfSec.setText(prefs.getCfClientSecret());
        etHuIp.setText(prefs.getHeadUnitIpOverride());
        if (service != null) {
            switchForce.setChecked(service.isManualForceConnect());
        }

        view.findViewById(R.id.rowForceConnect).setOnClickListener(v -> switchForce.toggle());

        view.findViewById(R.id.btnSaveSettings).setOnClickListener(v -> {
            prefs.setBridgeUrl(textOf(etUrl));
            prefs.setToken(textOf(etTok));
            prefs.setCfAccess(textOf(etCfId), textOf(etCfSec));
            prefs.setHeadUnitIpOverride(textOf(etHuIp));
            if (service != null) {
                service.setManualForceConnect(switchForce.isChecked());
                service.reconnect();
            }
            sheet.dismiss();
            refreshModels();
            showSnack("Bridge settings saved");
        });

        sheet.show();
    }

    private static String textOf(TextInputEditText et) {
        return et.getText() != null ? et.getText().toString() : "";
    }

    private void hideEmptyState() {
        if (emptyState.getVisibility() != View.GONE) {
            emptyState.setVisibility(View.GONE);
        }
    }

    private void addUserBubble(String text) {
        hideEmptyState();
        View v = LayoutInflater.from(this).inflate(R.layout.item_user_bubble, chatContainer, false);
        ((TextView) v.findViewById(R.id.tvMessage)).setText(text);
        chatContainer.addView(v);
        scrollDown();
    }

    private void addAgentCard(String heading, String body) {
        hideEmptyState();
        View v = LayoutInflater.from(this).inflate(R.layout.item_agent_card, chatContainer, false);
        ((TextView) v.findViewById(R.id.tvHeading)).setText(heading);
        ((TextView) v.findViewById(R.id.tvBody)).setText(body);
        chatContainer.addView(v);
        scrollDown();
    }

    private void addPlanCard(String threadId, String spoken, String full) {
        hideEmptyState();
        View v = LayoutInflater.from(this).inflate(R.layout.item_plan_card, chatContainer, false);
        ((TextView) v.findViewById(R.id.tvBody)).setText(full);
        v.findViewById(R.id.btnApproveMain).setOnClickListener(b -> approvePlan(threadId, "direct"));
        v.findViewById(R.id.btnApproveBranch).setOnClickListener(b -> approvePlan(threadId, "worktree"));
        chatContainer.addView(v);
        scrollDown();
    }

    private void addBuildReadyCard(JsonObject build, String spoken, String full) {
        hideEmptyState();
        String buildId = build.get("buildId").getAsString();
        View v = LayoutInflater.from(this).inflate(R.layout.item_build_card, chatContainer, false);
        ((TextView) v.findViewById(R.id.tvHeading)).setText("Update ready · " + buildId);
        ((TextView) v.findViewById(R.id.tvBody)).setText(full);
        v.findViewById(R.id.btnApplyCar).setOnClickListener(b -> confirmAndApplyBuild(buildId, spoken));
        chatContainer.addView(v);
        scrollDown();
    }

    private void addSystemNote(String text) {
        hideEmptyState();
        View v = LayoutInflater.from(this).inflate(R.layout.item_system_note, chatContainer, false);
        ((TextView) v.findViewById(R.id.tvNote)).setText(text);
        chatContainer.addView(v);
        scrollDown();
    }

    private void setBusy(boolean value) {
        busy = value;
        btnSend.setEnabled(!value);
        btnMic.setEnabled(!value);
        progressBusy.setVisibility(value ? View.VISIBLE : View.INVISIBLE);
    }

    private void scrollDown() {
        chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void showSnack(String msg) {
        Snackbar.make(rootContainer, msg, Snackbar.LENGTH_SHORT).show();
    }

    private JsonObject apiGet(String path) throws IOException {
        Request req = prefs.applyAuthHeaders(new Request.Builder()
                .url(prefs.getBridgeUrl() + path))
                .build();
        try (Response resp = http.newCall(req).execute()) {
            String body = resp.body() != null ? resp.body().string() : "{}";
            if (!resp.isSuccessful()) throw new IOException("HTTP " + resp.code() + ": " + body);
            return gson.fromJson(body, JsonObject.class);
        }
    }

    private JsonObject apiPost(String path, JsonObject json) throws IOException {
        Request req = prefs.applyAuthHeaders(new Request.Builder()
                .url(prefs.getBridgeUrl() + path))
                .post(RequestBody.create(gson.toJson(json), JSON_TYPE))
                .build();
        try (Response resp = http.newCall(req).execute()) {
            String body = resp.body() != null ? resp.body().string() : "{}";
            if (!resp.isSuccessful()) throw new IOException("HTTP " + resp.code() + ": " + body);
            return gson.fromJson(body, JsonObject.class);
        }
    }
}

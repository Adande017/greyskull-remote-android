package com.greyskull.remote;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.util.Base64;
import java.util.ArrayList;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final String PREFS = "greyskull_remote_cfg";
    private static final String KEY_URL_OBF = "endpoint_b64";
    private static final int REQ_MIC = 1001;

    private WebView webView;
    private LinearLayout setupPanel;
    private LinearLayout menuBar;
    private LinearLayout touchpadOverlay;
    private TextView refreshBanner;
    private TextView onlineBadge;
    private Button showMenuBtn;
    private Button kbBtn;
    private Button micBtn;
    private Button padBtn;
    private TextView voiceHudBanner;
    private SpeechRecognizer speechRecognizer;
    private boolean voiceControlActive = false;
    private boolean keyboardVisible = false;
    private int touchMode = 0; // 0 = Web/Host Overlay, 1 = Native Trackpad Overlay, 2 = Native Direct Overlay
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TextView statusText;
    private EditText urlInput;
    private Button connectBtn;
    private Button retryBtn;
    private Button updateBtn;
    private String configuredHost = "";
    private String pendingApkUrl = null;
    private float lastTouchX = 0f;
    private float lastTouchY = 0f;
    private float touchMovedPx = 0f;
    private float pullStartX = 0f;
    private float pullStartY = 0f;
    private boolean isPulling = false;
    private float currentPullOffset = 0f;
    private long lastUpdateCheckMs = 0L;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0b0f17"));
        root.setFitsSystemWindows(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets sys = insets.getInsets(
                        WindowInsets.Type.systemBars()
                                | WindowInsets.Type.displayCutout()
                                | WindowInsets.Type.ime());
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
                return WindowInsets.CONSUMED;
            });
        }

        LinearLayout mainCol = new LinearLayout(this);
        mainCol.setOrientation(LinearLayout.VERTICAL);

        menuBar = buildMenuBar();
        mainCol.addView(menuBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout contentArea = new FrameLayout(this);
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0b0f17"));
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        contentArea.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        refreshBanner = buildRefreshBanner();
        FrameLayout.LayoutParams refLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        refLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        refLp.topMargin = (int) (12 * getResources().getDisplayMetrics().density);
        contentArea.addView(refreshBanner, refLp);

        setupPullToRefresh();

        setupPanel = buildSetupPanel();
        contentArea.addView(setupPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        touchpadOverlay = buildTouchpadOverlay();
        touchpadOverlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams padLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        contentArea.addView(touchpadOverlay, padLp);

        voiceHudBanner = new TextView(this);
        voiceHudBanner.setText("Voice Listening...");
        voiceHudBanner.setTextColor(Color.parseColor("#fef2f2"));
        voiceHudBanner.setTextSize(12);
        GradientDrawable vBg = new GradientDrawable();
        vBg.setColor(Color.parseColor("#CCdc2626"));
        vBg.setCornerRadius(18 * getResources().getDisplayMetrics().density);
        voiceHudBanner.setBackground(vBg);
        int vhp = (int) (14 * getResources().getDisplayMetrics().density);
        int vvp = (int) (6 * getResources().getDisplayMetrics().density);
        voiceHudBanner.setPadding(vhp, vvp, vhp, vvp);
        voiceHudBanner.setVisibility(View.GONE);
        FrameLayout.LayoutParams vLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        vLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        vLp.bottomMargin = (int) (18 * getResources().getDisplayMetrics().density);
        contentArea.addView(voiceHudBanner, vLp);

        mainCol.addView(contentArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0, 1f));

        root.addView(mainCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        showMenuBtn = makePillButton("Menu", "#1e293b", "#e2e8f0");
        showMenuBtn.setVisibility(View.GONE);
        showMenuBtn.setOnClickListener(v -> {
            menuBar.setVisibility(View.VISIBLE);
            showMenuBtn.setVisibility(View.GONE);
        });
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        fabLp.gravity = Gravity.TOP | Gravity.END;
        int m = (int) (10 * getResources().getDisplayMetrics().density);
        fabLp.setMargins(m, m, m, m);
        root.addView(showMenuBtn, fabLp);

        setContentView(root);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (webView.getVisibility() == View.VISIBLE) {
                    setupPanel.setVisibility(View.GONE);
                }
                hideRefreshBannerSoon();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) {
                    CharSequence desc = error != null ? error.getDescription() : "Connection failed";
                    showError("Could not connect: " + desc);
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                showError("SSL/TLS error while connecting. Check your HTTPS URL.");
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                Uri origin = request.getOrigin();
                if (origin != null && configuredHost != null && !configuredHost.isEmpty()
                        && configuredHost.equalsIgnoreCase(origin.getHost())) {
                    runOnUiThread(() -> request.grant(request.getResources()));
                } else {
                    runOnUiThread(request::deny);
                }
            }
        });

        String savedUrl = loadEndpoint();
        if (savedUrl.isEmpty()) {
            showSetup("Enter your GREYSKULL PC URL or pick an online option below.");
        } else {
            urlInput.setText(savedUrl);
            loadUrlSafely(savedUrl);
        }
        lastUpdateCheckMs = System.currentTimeMillis();
        checkOnlineStatus();
        checkForUpdates(false);

        refreshMicButton();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
        }
    }

    private TextView buildRefreshBanner() {
        float d = getResources().getDisplayMetrics().density;
        TextView tv = new TextView(this);
        tv.setText("Pull down to refresh");
        tv.setTextColor(Color.parseColor("#e2e8f0"));
        tv.setTextSize(12);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#1e293b"));
        bg.setCornerRadius(20 * d);
        bg.setStroke((int) (1 * d), Color.parseColor("#3b82f6"));
        tv.setBackground(bg);
        int hp = (int) (16 * d);
        int vp = (int) (8 * d);
        tv.setPadding(hp, vp, hp, vp);
        tv.setVisibility(View.GONE);
        return tv;
    }

    private void hideRefreshBannerSoon() {
        if (refreshBanner != null && refreshBanner.getVisibility() == View.VISIBLE) {
            refreshBanner.postDelayed(() -> {
                if (!isPulling) {
                    refreshBanner.setVisibility(View.GONE);
                }
            }, 600);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupPullToRefresh() {
        float d = getResources().getDisplayMetrics().density;
        float triggerPx = 105 * d;
        float maxPullPx = 180 * d;
        float slopPx = 28 * d;
        float topZonePx = 120 * d;

        webView.setOnTouchListener((v, event) -> {
            if (touchpadOverlay.getVisibility() == View.VISIBLE) {
                return false;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pullStartX = event.getRawX();
                    pullStartY = event.getRawY();
                    isPulling = false;
                    currentPullOffset = 0f;
                    break;
                case MotionEvent.ACTION_MOVE:
                    float dx = Math.abs(event.getRawX() - pullStartX);
                    float dy = event.getRawY() - pullStartY;
                    boolean startedNearTop = (pullStartY - v.getTop()) <= topZonePx;
                    if (!isPulling && startedNearTop && webView.getScrollY() == 0 && dy > slopPx && dy > dx * 1.6f) {
                        isPulling = true;
                        refreshBanner.setVisibility(View.VISIBLE);
                    }
                    if (isPulling) {
                        if (dy <= 0) {
                            currentPullOffset = 0f;
                            webView.setTranslationY(0f);
                            refreshBanner.setVisibility(View.GONE);
                            isPulling = false;
                            return false;
                        }
                        float damped = (float) (Math.pow(dy, 0.78) * 1.45);
                        currentPullOffset = Math.min(maxPullPx, damped);
                        webView.setTranslationY(currentPullOffset);
                        refreshBanner.setTranslationY(Math.max(0f, currentPullOffset * 0.35f - 10 * d));
                        if (currentPullOffset >= triggerPx) {
                            refreshBanner.setText("Release to refresh");
                        } else {
                            refreshBanner.setText("Pull down to refresh");
                        }
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (isPulling) {
                        boolean shouldRefresh = currentPullOffset >= triggerPx;
                        isPulling = false;
                        webView.animate().translationY(0f).setDuration(220).start();
                        refreshBanner.animate().translationY(0f).setDuration(220).start();
                        if (shouldRefresh) {
                            refreshBanner.setText("Refreshing...");
                            webView.reload();
                            checkForUpdates(false);
                            hideRefreshBannerSoon();
                        } else {
                            refreshBanner.setVisibility(View.GONE);
                        }
                        currentPullOffset = 0f;
                        return true;
                    }
                    break;
            }
            return false;
        });
    }

    private Button makePillButton(String text, String bgHex, String fgHex) {
        float d = getResources().getDisplayMetrics().density;
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(Color.parseColor(fgHex));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgHex));
        bg.setCornerRadius(16 * d);
        bg.setStroke((int) (1 * d), Color.parseColor("#334155"));
        b.setBackground(bg);
        int hp = (int) (12 * d);
        int vp = (int) (6 * d);
        b.setPadding(hp, vp, hp, vp);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    private LinearLayout buildMenuBar() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Color.parseColor("#111827"));
        int pad = (int) (8 * d);
        bar.setPadding(pad, pad, pad, pad);

        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        int gap = (int) (8 * d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = gap;

        Button serverBtn = makePillButton("Server", "#1e293b", "#f8fafc");
        serverBtn.setOnClickListener(v -> promptForEndpoint());
        row.addView(serverBtn, lp);

        Button reloadBtn = makePillButton("Reload", "#1e293b", "#f8fafc");
        reloadBtn.setOnClickListener(v -> {
            String saved = loadEndpoint();
            if (saved.isEmpty()) {
                promptForEndpoint();
            } else {
                loadUrlSafely(saved);
            }
        });
        row.addView(reloadBtn, lp);

        kbBtn = makePillButton("KB: OFF", "#1e293b", "#f8fafc");
        kbBtn.setOnClickListener(v -> toggleKeyboard());
        row.addView(kbBtn, lp);

        padBtn = makePillButton("Touch: Web", "#1e293b", "#f8fafc");
        padBtn.setOnClickListener(v -> cycleTouchMode());
        row.addView(padBtn, lp);

        micBtn = makePillButton("Voice: OFF", "#1e293b", "#f8fafc");
        micBtn.setOnClickListener(v -> handleMicClick());
        row.addView(micBtn, lp);

        Button updBtn = makePillButton("Update", "#1e3a8a", "#dbeafe");
        updBtn.setOnClickListener(v -> checkForUpdates(true));
        row.addView(updBtn, lp);

        Button hideBtn = makePillButton("Hide", "#0f172a", "#94a3b8");
        hideBtn.setOnClickListener(v -> {
            menuBar.setVisibility(View.GONE);
            showMenuBtn.setVisibility(View.VISIBLE);
        });
        row.addView(hideBtn);

        scroll.addView(row);
        bar.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    @SuppressLint("ClickableViewAccessibility")
    private LinearLayout buildTouchpadOverlay() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        // Transparent full-screen layer on top of live desktop screen!
        wrap.setBackgroundColor(Color.parseColor("#18000000"));
        int p = (int) (8 * d);
        wrap.setPadding(p, p, p, p);

        View padArea = new View(this);
        padArea.setBackgroundColor(Color.TRANSPARENT);
        padArea.setOnTouchListener((v, event) -> {
            if (touchMode == 2) {
                // Direct Touch Mode: tap exact (nx, ny) on screen
                if (event.getAction() == MotionEvent.ACTION_UP) {
                    float nx = Math.max(0f, Math.min(1f, event.getX() / Math.max(1f, v.getWidth())));
                    float ny = Math.max(0f, Math.min(1f, event.getY() / Math.max(1f, v.getHeight())));
                    webView.evaluateJavascript(
                            "fetch('/api/input',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({type:'move_abs',nx:" + nx + ",ny:" + ny + ",click:true,button:'left'})}).catch(()=>{});",
                            null);
                }
                return true;
            }
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                lastTouchX = event.getX();
                lastTouchY = event.getY();
                touchMovedPx = 0f;
            } else if (event.getAction() == MotionEvent.ACTION_MOVE) {
                float dx = event.getX() - lastTouchX;
                float dy = event.getY() - lastTouchY;
                touchMovedPx += (float) Math.hypot(dx, dy);
                lastTouchX = event.getX();
                lastTouchY = event.getY();
                webView.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('greyskull-mouse-move',{detail:{dx:" + dx + ",dy:" + dy + "}}));",
                        null);
            } else if (event.getAction() == MotionEvent.ACTION_UP) {
                if (touchMovedPx < 12 * d) {
                    webView.evaluateJavascript(
                            "window.dispatchEvent(new CustomEvent('greyskull-mouse-click',{detail:{button:'left'}}));",
                            null);
                }
            }
            return true;
        });
        wrap.addView(padArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout clicks = new LinearLayout(this);
        clicks.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.topMargin = (int) (6 * d);
        cLp.rightMargin = (int) (8 * d);
        Button leftBtn = makePillButton("Left Click", "#CC1e293b", "#f8fafc");
        leftBtn.setOnClickListener(v -> webView.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('greyskull-mouse-click',{detail:{button:'left'}}));", null));
        clicks.addView(leftBtn, cLp);

        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rLp.topMargin = (int) (6 * d);
        Button rightBtn = makePillButton("Right Click", "#CC1e293b", "#f8fafc");
        rightBtn.setOnClickListener(v -> webView.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('greyskull-mouse-click',{detail:{button:'right'}}));", null));
        clicks.addView(rightBtn, rLp);

        wrap.addView(clicks);
        return wrap;
    }

    private void toggleKeyboard() {
        keyboardVisible = !keyboardVisible;
        if (kbBtn != null) {
            kbBtn.setText(keyboardVisible ? "KB: ON" : "KB: OFF");
        }
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (webView.getVisibility() == View.VISIBLE) {
            webView.evaluateJavascript(
                    "if(window.greyskullToggleKeyboard){window.greyskullToggleKeyboard(" + keyboardVisible + ");}",
                    null);
            if (keyboardVisible) {
                webView.requestFocus();
                if (imm != null) imm.showSoftInput(webView, InputMethodManager.SHOW_FORCED);
            } else {
                if (imm != null) imm.hideSoftInputFromWindow(webView.getWindowToken(), 0);
            }
        } else {
            if (keyboardVisible) {
                urlInput.requestFocus();
                if (imm != null) imm.showSoftInput(urlInput, InputMethodManager.SHOW_IMPLICIT);
            } else {
                if (imm != null) imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);
            }
        }
    }

    private void cycleTouchMode() {
        touchMode = (touchMode + 1) % 3;
        if (touchMode == 0) {
            touchpadOverlay.setVisibility(View.GONE);
            padBtn.setText("Touch: Web");
            Toast.makeText(this, "Touch: Web/Host Overlay", Toast.LENGTH_SHORT).show();
        } else if (touchMode == 1) {
            touchpadOverlay.setVisibility(View.VISIBLE);
            padBtn.setText("Touch: Trackpad");
            Toast.makeText(this, "Transparent Full-Screen Trackpad ON", Toast.LENGTH_SHORT).show();
        } else {
            touchpadOverlay.setVisibility(View.VISIBLE);
            padBtn.setText("Touch: Direct");
            Toast.makeText(this, "Transparent Direct Touch ON (tap exact spot)", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshMicButton() {
        if (micBtn == null) return;
        boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            micBtn.setText("Voice: NO PERM");
        } else {
            micBtn.setText(voiceControlActive ? "Voice: ON" : "Voice: OFF");
        }
        if (voiceHudBanner != null) {
            voiceHudBanner.setVisibility(voiceControlActive ? View.VISIBLE : View.GONE);
        }
    }

    private void handleMicClick() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (voiceControlActive) {
            stopVoiceControl();
        } else {
            startVoiceControl();
        }
    }

    private void startVoiceControl() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition not available on this device.", Toast.LENGTH_LONG).show();
            return;
        }
        voiceControlActive = true;
        refreshMicButton();
        if (voiceHudBanner != null) {
            voiceHudBanner.setText("Voice ON: say 'mouse left tira', 'right', 'click gara'...");
        }
        beginNextListen();
    }

    private void stopVoiceControl() {
        voiceControlActive = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (speechRecognizer != null) {
            try { speechRecognizer.destroy(); } catch (Exception ignored) {}
            speechRecognizer = null;
        }
        refreshMicButton();
    }

    private void beginNextListen() {
        if (!voiceControlActive || isFinishing()) return;
        if (speechRecognizer != null) {
            try { speechRecognizer.destroy(); } catch (Exception ignored) {}
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) {
                if (voiceHudBanner != null) voiceHudBanner.setText("Listening... (left / right / up / down / click gara)");
            }
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float rmsdB) {}
            @Override public void onBufferReceived(byte[] buffer) {}
            @Override public void onEndOfSpeech() {}
            @Override public void onError(int error) {
                if (voiceControlActive) {
                    mainHandler.postDelayed(() -> beginNextListen(), 450);
                }
            }
            @Override public void onResults(Bundle results) {
                ArrayList<String> matches = results != null ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                if (matches != null && !matches.isEmpty()) {
                    String spoken = matches.get(0);
                    dispatchVoiceToHost(spoken);
                }
                if (voiceControlActive) {
                    mainHandler.postDelayed(() -> beginNextListen(), 250);
                }
            }
            @Override public void onPartialResults(Bundle partialResults) {}
            @Override public void onEvent(int eventType, Bundle params) {}
        });
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
        try {
            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Mic start error: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            stopVoiceControl();
        }
    }

    private void dispatchVoiceToHost(String spoken) {
        if (spoken == null || spoken.trim().isEmpty()) return;
        String clean = spoken.trim();
        if (voiceHudBanner != null) {
            voiceHudBanner.setText("Heard: \"" + clean + "\"");
        }
        String jsQuoted = JSONObject.quote(clean);
        webView.evaluateJavascript(
                "if(window.greyskullVoiceCommand){window.greyskullVoiceCommand(" + jsQuoted + ");}"
                        + "else{fetch('/api/voice',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({text:" + jsQuoted + "})}).catch(()=>{});}",
                null);
    }

    @Override
    protected void onDestroy() {
        stopVoiceControl();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC) {
            refreshMicButton();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingApkUrl != null && getPackageManager().canRequestPackageInstalls()) {
            String urlToInstall = pendingApkUrl;
            pendingApkUrl = null;
            downloadAndInstallApk(urlToInstall);
        }
    }

    private LinearLayout buildSetupPanel() {
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (18 * d);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(Color.parseColor("#0b0f17"));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER_HORIZONTAL);
        container.setPadding(pad, pad, pad, pad);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#131a26"));
        cardBg.setCornerRadius(16 * d);
        cardBg.setStroke((int) (1 * d), Color.parseColor("#263248"));
        card.setBackground(cardBg);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("GREYSKULL Remote v" + getCurrentVersionName());
        title.setTextColor(Color.parseColor("#f8fafc"));
        title.setTextSize(19);
        headerRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        onlineBadge = new TextView(this);
        onlineBadge.setText("Checking...");
        onlineBadge.setTextColor(Color.parseColor("#94a3b8"));
        onlineBadge.setTextSize(11);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(Color.parseColor("#0f172a"));
        badgeBg.setCornerRadius(12 * d);
        badgeBg.setStroke((int) (1 * d), Color.parseColor("#334155"));
        onlineBadge.setBackground(badgeBg);
        int bpH = (int) (10 * d);
        int bpV = (int) (4 * d);
        onlineBadge.setPadding(bpH, bpV, bpH, bpV);
        headerRow.addView(onlineBadge);
        card.addView(headerRow);

        statusText = new TextView(this);
        statusText.setText("Enter your encrypted Tailscale HTTPS URL or open an online app:");
        statusText.setTextColor(Color.parseColor("#94a3b8"));
        statusText.setTextSize(13);
        statusText.setPadding(0, (int) (8 * d), 0, (int) (14 * d));
        card.addView(statusText);

        urlInput = new EditText(this);
        urlInput.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setHint("https://greyskull.tailXXXX.ts.net");
        urlInput.setHintTextColor(Color.parseColor("#64748b"));
        urlInput.setTextColor(Color.parseColor("#f8fafc"));
        urlInput.setSingleLine(true);
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(Color.parseColor("#0b0f17"));
        inputBg.setCornerRadius(10 * d);
        inputBg.setStroke((int) (1 * d), Color.parseColor("#334155"));
        urlInput.setBackground(inputBg);
        int inPad = (int) (12 * d);
        urlInput.setPadding(inPad, inPad, inPad, inPad);
        card.addView(urlInput);

        connectBtn = new Button(this);
        connectBtn.setText("Connect to URL");
        connectBtn.setAllCaps(false);
        connectBtn.setTextColor(Color.parseColor("#ffffff"));
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Color.parseColor("#2563eb"));
        btnBg.setCornerRadius(10 * d);
        connectBtn.setBackground(btnBg);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = (int) (12 * d);
        connectBtn.setLayoutParams(btnLp);
        connectBtn.setOnClickListener(v -> {
            String url = urlInput.getText().toString().trim();
            if (url.isEmpty()) {
                statusText.setText("Please enter a URL first, or use a quick online option below.");
                statusText.setTextColor(Color.parseColor("#f87171"));
                return;
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "https://" + url;
                urlInput.setText(url);
            }
            saveEndpoint(url);
            loadUrlSafely(url);
            checkForUpdates(false);
        });
        card.addView(connectBtn);

        retryBtn = new Button(this);
        retryBtn.setText("Retry Connection");
        retryBtn.setAllCaps(false);
        retryBtn.setTextColor(Color.parseColor("#cbd5e1"));
        GradientDrawable retryBg = new GradientDrawable();
        retryBg.setColor(Color.parseColor("#1e293b"));
        retryBg.setCornerRadius(10 * d);
        retryBtn.setBackground(retryBg);
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        retryLp.topMargin = (int) (8 * d);
        retryBtn.setLayoutParams(retryLp);
        retryBtn.setVisibility(View.GONE);
        retryBtn.setOnClickListener(v -> {
            String saved = loadEndpoint();
            if (!saved.isEmpty()) {
                loadUrlSafely(saved);
            }
        });
        card.addView(retryBtn);

        TextView quickTitle = new TextView(this);
        quickTitle.setText("Quick Online Apps");
        quickTitle.setTextColor(Color.parseColor("#cbd5e1"));
        quickTitle.setTextSize(13);
        quickTitle.setPadding(0, (int) (18 * d), 0, (int) (8 * d));
        card.addView(quickTitle);

        Button localPcBtn = new Button(this);
        localPcBtn.setText("Connect Live PC Screen (192.168.10.202:8765)");
        localPcBtn.setAllCaps(false);
        localPcBtn.setTextColor(Color.parseColor("#ffffff"));
        GradientDrawable pcBg = new GradientDrawable();
        pcBg.setColor(Color.parseColor("#7c3aed"));
        pcBg.setCornerRadius(10 * d);
        localPcBtn.setBackground(pcBg);
        LinearLayout.LayoutParams pcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pcLp.bottomMargin = (int) (8 * d);
        localPcBtn.setLayoutParams(pcLp);
        localPcBtn.setOnClickListener(v -> {
            String pcUrl = "http://192.168.10.202:8765";
            urlInput.setText(pcUrl);
            saveEndpoint(pcUrl);
            loadUrlSafely(pcUrl);
        });
        card.addView(localPcBtn);

        Button dhungroBtn = new Button(this);
        dhungroBtn.setText("Open Dhungro Pasal (greyskull.me)");
        dhungroBtn.setAllCaps(false);
        dhungroBtn.setTextColor(Color.parseColor("#f8fafc"));
        GradientDrawable dhBg = new GradientDrawable();
        dhBg.setColor(Color.parseColor("#0f766e"));
        dhBg.setCornerRadius(10 * d);
        dhungroBtn.setBackground(dhBg);
        LinearLayout.LayoutParams dhLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        dhungroBtn.setLayoutParams(dhLp);
        dhungroBtn.setOnClickListener(v -> loadUrlSafely("https://greyskull.me/"));
        card.addView(dhungroBtn);

        Button crdBtn = new Button(this);
        crdBtn.setText("Open Chrome Remote Desktop");
        crdBtn.setAllCaps(false);
        crdBtn.setTextColor(Color.parseColor("#f8fafc"));
        GradientDrawable crdBg = new GradientDrawable();
        crdBg.setColor(Color.parseColor("#1d4ed8"));
        crdBg.setCornerRadius(10 * d);
        crdBtn.setBackground(crdBg);
        LinearLayout.LayoutParams crdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        crdLp.topMargin = (int) (8 * d);
        crdBtn.setLayoutParams(crdLp);
        crdBtn.setOnClickListener(v -> loadUrlSafely("https://remotedesktop.google.com/access"));
        card.addView(crdBtn);

        Button ghBtn = new Button(this);
        ghBtn.setText("Open GitHub Repo");
        ghBtn.setAllCaps(false);
        ghBtn.setTextColor(Color.parseColor("#cbd5e1"));
        GradientDrawable ghBg = new GradientDrawable();
        ghBg.setColor(Color.parseColor("#1e293b"));
        ghBg.setCornerRadius(10 * d);
        ghBtn.setBackground(ghBg);
        LinearLayout.LayoutParams ghLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ghLp.topMargin = (int) (8 * d);
        ghBtn.setLayoutParams(ghLp);
        ghBtn.setOnClickListener(v -> loadUrlSafely("https://github.com/Adande017/greyskull-remote-android"));
        card.addView(ghBtn);

        updateBtn = new Button(this);
        updateBtn.setText("Check for Updates");
        updateBtn.setAllCaps(false);
        updateBtn.setTextColor(Color.parseColor("#93c5fd"));
        GradientDrawable updBg = new GradientDrawable();
        updBg.setColor(Color.parseColor("#0f172a"));
        updBg.setCornerRadius(10 * d);
        updBg.setStroke((int) (1 * d), Color.parseColor("#1e3a8a"));
        updateBtn.setBackground(updBg);
        LinearLayout.LayoutParams updLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        updLp.topMargin = (int) (12 * d);
        updateBtn.setLayoutParams(updLp);
        updateBtn.setOnClickListener(v -> {
            checkOnlineStatus();
            checkForUpdates(true);
        });
        card.addView(updateBtn);

        int maxCardW = Math.min(getResources().getDisplayMetrics().widthPixels - pad * 2, (int) (520 * d));
        container.addView(card, new LinearLayout.LayoutParams(
                maxCardW,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(container);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        return outer;
    }

    private void checkOnlineStatus() {
        if (onlineBadge == null) return;
        new Thread(() -> {
            HttpURLConnection conn = null;
            boolean online = false;
            try {
                conn = (HttpURLConnection) new URL(CLOUD_UPDATE_URL).openConnection();
                conn.setConnectTimeout(3500);
                conn.setReadTimeout(3500);
                conn.setRequestMethod("HEAD");
                online = conn.getResponseCode() == 200;
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            boolean isOnline = online;
            runOnUiThread(() -> {
                if (onlineBadge != null) {
                    onlineBadge.setText(isOnline ? "Online" : "Offline");
                    onlineBadge.setTextColor(Color.parseColor(isOnline ? "#4ade80" : "#f87171"));
                }
            });
        }).start();
    }

    private long getCurrentVersionCode() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return info.getLongVersionCode();
            }
            @SuppressWarnings("deprecation")
            long code = info.versionCode;
            return code;
        } catch (Exception e) {
            return 1L;
        }
    }

    private String getCurrentVersionName() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName != null ? info.versionName : "2.1";
        } catch (Exception e) {
            return "2.1";
        }
    }

    private String getBaseUrl(String endpoint) {
        if (endpoint == null || endpoint.isEmpty()) return "";
        try {
            Uri uri = Uri.parse(endpoint);
            if (uri.getScheme() == null || uri.getHost() == null) return "";
            int port = uri.getPort();
            return uri.getScheme() + "://" + uri.getHost() + (port != -1 ? ":" + port : "");
        } catch (Exception e) {
            return "";
        }
    }

    private static final String CLOUD_UPDATE_URL =
            "https://raw.githubusercontent.com/Adande017/greyskull-remote-android/main/app-version.json";

    private void checkForUpdates(boolean userInitiated) {
        String endpoint = urlInput != null && !urlInput.getText().toString().trim().isEmpty()
                ? urlInput.getText().toString().trim()
                : loadEndpoint();
        String base = getBaseUrl(endpoint);
        if (userInitiated) {
            Toast.makeText(this, "Checking for updates...", Toast.LENGTH_SHORT).show();
        }
        new Thread(() -> {
            String[] feeds = base.isEmpty()
                    ? new String[]{CLOUD_UPDATE_URL}
                    : new String[]{base + "/app-version.json", CLOUD_UPDATE_URL};
            long currentCode = getCurrentVersionCode();
            String lastErr = null;
            for (String feedUrl : feeds) {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(feedUrl).openConnection();
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(4000);
                    conn.setReadTimeout(6000);
                    conn.setRequestMethod("GET");
                    if (conn.getResponseCode() != 200) continue;

                    BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();

                    JSONObject json = new JSONObject(sb.toString());
                    long remoteCode = json.optLong("versionCode", 0);
                    String remoteName = json.optString("versionName", String.valueOf(remoteCode));
                    String apkUrl = json.optString("apkUrl", "");
                    if (apkUrl.startsWith("/") && !base.isEmpty()) {
                        apkUrl = base + apkUrl;
                    }
                    String notes = json.optString("notes", "");
                    boolean force = json.optBoolean("forceUpdate", false);
                    if (remoteCode > currentCode && !apkUrl.isEmpty()) {
                        String finalApkUrl = apkUrl;
                        runOnUiThread(() -> showUpdateDialog(remoteName, notes, finalApkUrl, force));
                        return;
                    } else if (userInitiated) {
                        runOnUiThread(() -> Toast.makeText(this, "You're on the latest version (v" + getCurrentVersionName() + ").", Toast.LENGTH_SHORT).show());
                        return;
                    } else {
                        return;
                    }
                } catch (Exception e) {
                    lastErr = e.getMessage();
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
            if (userInitiated) {
                String msg = lastErr != null ? "Update check failed: " + lastErr : "No update feed reachable.";
                runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private void showUpdateDialog(String versionName, String notes, String apkUrl, boolean force) {
        if (isFinishing()) return;
        String msg = (notes != null && !notes.isEmpty() ? notes + "\n\n" : "")
                + "Download and install GREYSKULL Remote v" + versionName + " now?";
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(force ? "Required Update (v" + versionName + ")" : "Update Available (v" + versionName + ")")
                .setMessage(msg)
                .setCancelable(!force)
                .setPositiveButton("Update Now", (d, w) -> startUpdateInstall(apkUrl));
        if (!force) {
            b.setNegativeButton("Later", null);
        }
        b.show();
    }

    private void startUpdateInstall(String apkUrl) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingApkUrl = apkUrl;
            Toast.makeText(this, "Allow 'Install unknown apps' for GREYSKULL Remote, then return.", Toast.LENGTH_LONG).show();
            Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(permIntent);
            return;
        }
        downloadAndInstallApk(apkUrl);
    }

    private void downloadAndInstallApk(String apkUrl) {
        Toast.makeText(this, "Downloading update...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(apkUrl).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(45000);
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_TEMP || code == HttpURLConnection.HTTP_MOVED_PERM || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = (HttpURLConnection) new URL(loc).openConnection();
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(45000);
                    code = conn.getResponseCode();
                }
                if (code != 200) {
                    int errCode = code;
                    runOnUiThread(() -> Toast.makeText(this, "Download failed (HTTP " + errCode + ")", Toast.LENGTH_LONG).show());
                    return;
                }
                File outFile = new File(getCacheDir(), "greyskull-update.apk");
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                }
                runOnUiThread(() -> {
                    Intent install = new Intent(Intent.ACTION_VIEW);
                    install.setDataAndType(ApkFileProvider.getUpdateApkUri(), "application/vnd.android.package-archive");
                    install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(install);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Update download error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void showSetup(String msg) {
        statusText.setText(msg);
        statusText.setTextColor(Color.parseColor("#94a3b8"));
        retryBtn.setVisibility(View.GONE);
        webView.setVisibility(View.GONE);
        setupPanel.setVisibility(View.VISIBLE);
    }

    private void showError(String msg) {
        statusText.setText(msg);
        statusText.setTextColor(Color.parseColor("#f87171"));
        retryBtn.setVisibility(View.VISIBLE);
        webView.setVisibility(View.GONE);
        setupPanel.setVisibility(View.VISIBLE);
    }

    private void loadUrlSafely(String url) {
        try {
            Uri uri = Uri.parse(url);
            configuredHost = uri.getHost() != null ? uri.getHost() : "";
        } catch (Exception ignored) {
            configuredHost = "";
        }
        statusText.setText("Connecting to " + url + "...");
        statusText.setTextColor(Color.parseColor("#94a3b8"));
        retryBtn.setVisibility(View.GONE);
        setupPanel.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        webView.loadUrl(url);
    }

    private String loadEndpoint() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String b64 = prefs.getString(KEY_URL_OBF, "");
        if (b64 == null || b64.isEmpty()) return "";
        try {
            return new String(Base64.decode(b64, Base64.NO_WRAP), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private void saveEndpoint(String url) {
        String b64 = Base64.encodeToString(url.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL_OBF, b64).apply();
    }

    private void promptForEndpoint() {
        String saved = loadEndpoint();
        if (!saved.isEmpty()) {
            urlInput.setText(saved);
        }
        showSetup("Update your Tailscale HTTPS URL or tap Connect:");
        retryBtn.setVisibility(saved.isEmpty() ? View.GONE : View.VISIBLE);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.getVisibility() == View.VISIBLE && webView.canGoBack()) {
            webView.goBack();
        } else if (setupPanel.getVisibility() == View.GONE) {
            promptForEndpoint();
        } else {
            super.onBackPressed();
        }
    }
}

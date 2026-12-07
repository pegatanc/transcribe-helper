package dev.transcribehelper.camera;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.view.PreviewView;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import java.io.IOException;
import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLException;

public final class MainActivity extends ComponentActivity implements NotebookCamera.Listener {
    private static final int BACK = 0xff131921;
    private static final int PANEL = 0xff212c37;
    private static final int VIEWFINDER = 0xff10161d;
    private static final int TEXT = 0xfff2f5f7;
    private static final int MUTED = 0xffb9c9d6;
    private static final int ACCENT = 0xffb6f4e6;
    private static final int INK = 0xff153432;
    private static final int WARN = 0xffffcf8d;
    private static final long FRAME_INTERVAL_MS = 330;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newCachedThreadPool();
    private final Runnable pump = this::requestFrame;
    private NotebookCamera camera;
    private PreviewView preview;
    private View standby, guides, cameraControls;
    private TextView connection, headline, detail;
    private Button connect, start, light, lens;
    private ProgressBar progressBar;
    private SharedPreferences settings;
    private URI address;
    private ServerClient watch, frames;
    private ServerClient.Progress progress;
    private boolean visible, connecting, reconnecting, ready, starting, sending, hasFlash, torch;
    private boolean hasUltraWide, ultraWide, changingLens, requestedUltraWide, restoreTorch, changingLight;
    private int lightRevision;
    private String connectionIssue, cameraIssue, uploadIssue;

    private final ActivityResultLauncher<String> permission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted && visible && progress != null) openCamera();
                else if (!granted) {
                    cameraIssue = "Allow camera access to show your notebook. No photos are sent without it.";
                    render();
                }
            });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        settings = getSharedPreferences("connection", MODE_PRIVATE);
        String saved = settings.getString("address", null);
        if (saved != null) {
            try { address = ServerClient.address(saved); }
            catch (IllegalArgumentException ignored) { address = null; }
        }
        buildScreen();
        camera = new NotebookCamera(this, preview, this);
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (address != null) connectTo(address, false);
    }

    @Override protected void onStop() {
        visible = false;
        stopCamera();
        disconnect();
        super.onStop();
    }

    @Override protected void onDestroy() {
        camera.close();
        main.removeCallbacksAndMessages(null);
        network.shutdown();
        super.onDestroy();
    }

    private void connectTo(URI target, boolean retry) {
        disconnect();
        address = target;
        connecting = true;
        reconnecting = retry;
        connectionIssue = null;
        render();
        ServerClient client = new ServerClient(target);
        watch = client;
        network.execute(() -> {
            try {
                client.watch(update -> main.post(() -> {
                    if (client != watch || !visible) return;
                    boolean first = progress == null;
                    boolean wasActive = !first && progress.active();
                    progress = update;
                    connecting = false;
                    reconnecting = false;
                    if (first) {
                        settings.edit().putString("address", target.toString()).apply();
                        if (ready) openFrameChannel();
                    }
                    if (first || wasActive != update.active()) {
                        uploadIssue = null;
                        syncCapture();
                    }
                    render();
                }));
            } catch (IOException e) {
                main.post(() -> connectionLost(client, target, e instanceof SSLException));
            }
        });
    }

    private void disconnect() {
        ServerClient old = watch;
        watch = null;
        cancel(old);
        closeFrameChannel();
        progress = null;
        connecting = false;
        if (camera != null) syncCapture();
    }

    private void connectionLost(ServerClient client, URI target, boolean tls) {
        if (client != watch || !visible) return;
        boolean retry = !tls && (progress != null || reconnecting);
        disconnect();
        connectionIssue = tls
                ? "This link doesn’t have a trusted certificate. Use the Tailscale HTTPS link from your PC."
                : "Check that Transcribe Helper is running on your PC and Tailscale is connected.";
        render();
        if (retry) {
            main.postDelayed(() -> {
                if (visible && watch == null && target.equals(address)) connectTo(target, true);
            }, 3_000);
        }
    }

    private void openFrameChannel() {
        closeFrameChannel();
        frames = new ServerClient(address);
    }

    private void closeFrameChannel() {
        main.removeCallbacks(pump);
        sending = false;
        ServerClient old = frames;
        frames = null;
        cancel(old);
    }

    private void cancel(ServerClient client) {
        if (client == null) return;
        client.cancel();
        network.execute(client::close);
    }

    private void handleStart() {
        if (starting || ready) {
            stopCamera();
            render();
            return;
        }
        if (progress == null) {
            if (address == null) editConnection();
            else if (!connecting) connectTo(address, false);
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        } else if (settings.getBoolean("askedCamera", false)
                && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            new AlertDialog.Builder(this).setTitle("Allow camera access")
                    .setMessage("In Android settings, open Permissions and allow Camera. Then return and tap Start camera.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Open settings", (dialog, which) ->
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", getPackageName(), null))))
                    .show();
        } else {
            settings.edit().putBoolean("askedCamera", true).apply();
            permission.launch(Manifest.permission.CAMERA);
        }
    }

    private void openCamera() {
        openCamera(false);
    }

    private void openCamera(boolean wide) {
        cameraIssue = null;
        uploadIssue = null;
        requestedUltraWide = wide;
        starting = true;
        camera.start(wide);
        render();
    }

    private void stopCamera() {
        starting = ready = hasFlash = torch = false;
        hasUltraWide = ultraWide = changingLens = restoreTorch = changingLight = false;
        lightRevision++;
        camera.stop();
        closeFrameChannel();
        uploadIssue = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override public void onReady(boolean flash, boolean supportsWide, boolean wide) {
        if (!visible || !starting) return;
        starting = false;
        ready = true;
        hasUltraWide = supportsWide;
        ultraWide = wide;
        hasFlash = flash;
        if (changingLens && wide != requestedUltraWide) {
            Toast.makeText(this, "Couldn’t switch lenses.", Toast.LENGTH_SHORT).show();
        }
        changingLens = false;
        if (restoreTorch) {
            restoreTorch = false;
            if (flash) toggleLight();
            else Toast.makeText(this, "Light is unavailable on this lens.", Toast.LENGTH_SHORT).show();
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (progress != null) openFrameChannel();
        syncCapture();
        render();
    }

    private void toggleLens() {
        if (!ready || !hasUltraWide || changingLight) return;
        boolean wide = !ultraWide;
        restoreTorch = torch;
        changingLens = true;
        ready = torch = false;
        lightRevision++;
        camera.setAnalyzing(false);
        camera.stop();
        closeFrameChannel();
        openCamera(wide);
    }

    @Override public void onError() {
        if (!visible || !(ready || starting)) return;
        stopCamera();
        cameraIssue = "Check that no other app is using the camera, then try again.";
        render();
    }

    private boolean canSend() {
        return visible && ready && frames != null && progress != null && progress.active();
    }

    private void syncCapture() {
        camera.setAnalyzing(canSend());
        requestFrame();
    }

    private void requestFrame() {
        if (canSend() && !sending) camera.requestFrame();
    }

    @Override public void onFrame(byte[] jpeg) {
        if (!canSend() || sending) return;
        ServerClient channel = frames;
        sending = true;
        long began = SystemClock.uptimeMillis();
        network.execute(() -> {
            ServerClient.FrameReply reply;
            try { reply = channel.send(jpeg); }
            catch (IOException e) { reply = null; }
            ServerClient.FrameReply result = reply;
            main.post(() -> {
                if (channel != frames || !visible) return;
                sending = false;
                if (result == ServerClient.FrameReply.WAITING || result == ServerClient.FrameReply.DONE) {
                    // If live progress is late, get a fresh snapshot instead of probing with more photos.
                    if (canSend()) connectTo(address, true);
                    return;
                }
                long next = began + FRAME_INTERVAL_MS;
                if (result == null) {
                    uploadIssue = "Couldn’t send a frame. Check Tailscale and keep this screen open.";
                    next = SystemClock.uptimeMillis() + 2_000;
                } else if (result == ServerClient.FrameReply.MODEL_ERROR) {
                    uploadIssue = "The handwriting service isn’t responding. Check the server log on your PC.";
                    next = SystemClock.uptimeMillis() + 2_000;
                } else if (result != ServerClient.FrameReply.STALE) {
                    uploadIssue = null;
                }
                render();
                main.removeCallbacks(pump);
                if (canSend()) main.postAtTime(pump, next);
            });
        });
    }

    private void toggleLight() {
        if (!ready || !hasFlash || changingLight) return;
        changingLight = true;
        render();
        boolean wanted = !torch;
        int request = ++lightRevision;
        camera.setTorch(wanted, ok -> {
            if (!ready || request != lightRevision) return;
            changingLight = false;
            if (ok) {
                torch = wanted;
            } else {
                Toast.makeText(this, "The camera couldn’t change the light.", Toast.LENGTH_SHORT).show();
            }
            render();
        });
    }

    private void editConnection() {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(dp(24), dp(10), dp(24), dp(8));
        TextView hint = label("On your PC, open the Transcribe Helper tray menu and choose Copy phone link. Paste it here.", 15, MUTED);
        block.addView(hint);
        EditText input = new EditText(this);
        input.setTextSize(16);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("https://your-pc.tailnet.ts.net/");
        input.setContentDescription("Transcribe Helper server HTTPS link");
        if (address != null) input.setText(address.toString());
        block.addView(input, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Connect to your PC")
                .setView(block)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Connect", null)
                .setNeutralButton(address == null ? "Paste link" : "Copy display link", null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    URI target = ServerClient.address(input.getText().toString());
                    dialog.dismiss();
                    stopCamera();
                    connectTo(target, false);
                } catch (IllegalArgumentException e) {
                    input.setError(e.getMessage());
                }
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                if (address != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Display link", address.toString()));
                    if (android.os.Build.VERSION.SDK_INT < 33) {
                        Toast.makeText(this, "Display link copied.", Toast.LENGTH_SHORT).show();
                    }
                } else {
                    ClipData clip = clipboard.getPrimaryClip();
                    if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                        input.setText(clip.getItemAt(0).getText());
                    } else input.setError("No link on the clipboard. Type or paste the server link.");
                }
            });
        });
        dialog.show();
    }

    private void render() {
        boolean online = progress != null;
        String linkState = online ? "Connected to PC" : connecting ? "Connecting…" : "Not connected";
        setText(connection, linkState);
        connection.setTextColor(online ? ACCENT : MUTED);
        setText(connect, address == null ? "Set link" : "Connection");
        setText(start, ready ? "Stop camera" : starting ? "Cancel camera" : online ? "Start camera"
                : connecting ? "Checking link…" : address == null ? "Connect to PC" : "Retry connection");
        start.setEnabled(!connecting || ready || starting);
        setText(light, torch ? "Light on" : "Light off");
        light.setContentDescription(torch ? "Turn light off" : "Turn light on");
        light.setVisibility(hasFlash ? View.VISIBLE : View.GONE);
        light.setEnabled(ready && !changingLight);
        setText(lens, ultraWide ? "Ultra-wide on" : "Ultra-wide");
        lens.setSelected(ultraWide);
        lens.setContentDescription(ultraWide ? "Ultra-wide on. Switch to standard lens" : "Switch to ultra-wide lens");
        lens.setEnabled(ready && !changingLight);
        lens.setVisibility(hasUltraWide ? View.VISIBLE : View.GONE);
        cameraControls.setVisibility((ready || changingLens) && (hasFlash || hasUltraWide)
                ? View.VISIBLE : View.GONE);
        standby.setVisibility(ready ? View.GONE : View.VISIBLE);
        guides.setVisibility(ready ? View.VISIBLE : View.GONE);

        String title, message;
        boolean warning = false;
        if (connecting) {
            title = "Checking connection";
            message = "Looking for Transcribe Helper on your PC.";
        } else if (connectionIssue != null) {
            title = "Can’t reach your PC";
            message = connectionIssue;
            warning = true;
        } else if (!online) {
            title = "Connect to your PC";
            message = "Use your PC’s Tailscale address to link this camera to the display.";
        } else if (cameraIssue != null) {
            title = "Camera unavailable";
            message = cameraIssue;
            warning = true;
        } else if (starting) {
            title = changingLens ? "Switching lenses" : "Opening camera";
            message = changingLens ? "Frame sharing pauses while the lens changes." : "Getting the rear camera ready.";
        } else if (progress.total() == 0) {
            title = "Waiting for a paragraph";
            message = "Paste your text on the display and tap Start.";
        } else if (!progress.active()) {
            title = "Paragraph complete";
            message = "Start new text on the display to keep writing.";
        } else if (uploadIssue != null) {
            title = "Reading paused";
            message = uploadIssue;
            warning = true;
        } else if (!ready) {
            title = "Ready to write";
            message = "Start the camera to follow your writing.";
        } else {
            title = "Following your writing";
            message = "Word " + (progress.position() + 1) + " of " + progress.total();
        }
        setText(headline, title);
        headline.setTextColor(warning ? WARN : TEXT);
        setText(detail, message);
        boolean showProgress = online && progress.total() > 0;
        progressBar.setVisibility(showProgress ? View.VISIBLE : View.GONE);
        if (showProgress) {
            progressBar.setMax(progress.total());
            progressBar.setProgress(progress.position());
            progressBar.setContentDescription(progress.position() + " of " + progress.total() + " words complete");
        }
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACK);
        FrameLayout page = new FrameLayout(this);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams content = new FrameLayout.LayoutParams(-1, -1, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        page.addView(column, content);
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (view, insets) -> {
            var edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom);
            return insets;
        });
        scroll.addOnLayoutChangeListener((view, left, top, right, bottom, a, b, c, d) -> {
            int width = Math.min(right - left - scroll.getPaddingLeft() - scroll.getPaddingRight(), dp(620));
            if (width > 0 && content.width != width) {
                content.width = width;
                column.setLayoutParams(content);
            }
        });
        column.setPadding(dp(18), dp(14), dp(18), dp(18));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.VERTICAL);
        header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        TextView title = label("Notebook camera", 27, TEXT);
        title.setTypeface(Typeface.create("serif", Typeface.NORMAL));
        title.setAccessibilityHeading(true);
        brand.addView(title);
        connection = label("", 14, MUTED);
        brand.addView(connection);
        connect = button("Connection", false);
        connect.setOnClickListener(v -> editConnection());
        header.addView(connect);
        column.addView(header, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(shape(VIEWFINDER, 20, 0xff384957));
        frame.setClipToOutline(true);
        frame.setMinimumHeight(dp(220));
        preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FIT_CENTER);
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        guides = new Guides();
        frame.addView(guides, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout empty = new LinearLayout(this);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(20), dp(20), dp(20), dp(20));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_notebook);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        empty.addView(icon, new LinearLayout.LayoutParams(dp(54), dp(54)));
        TextView emptyTitle = label("Your notebook goes here", 19, TEXT);
        emptyTitle.setGravity(Gravity.CENTER);
        add(empty, emptyTitle, 12);
        TextView emptyHint = label("Keep the writing line in view, with as little shadow as possible.", 15, MUTED);
        emptyHint.setGravity(Gravity.CENTER);
        add(empty, emptyHint, 5);
        standby = empty;
        frame.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(-1, dp(220), 1);
        previewParams.topMargin = dp(14);
        column.addView(frame, previewParams);

        LinearLayout options = new LinearLayout(this);
        cameraControls = options;
        lens = button("Ultra-wide", false);
        lens.setOnClickListener(v -> toggleLens());
        options.addView(lens, new LinearLayout.LayoutParams(0, -2, 1));
        light = button("Light off", false);
        light.setOnClickListener(v -> toggleLight());
        options.addView(light, new LinearLayout.LayoutParams(0, -2, 1));
        options.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        var gap = shape(BACK, 0, 0);
        gap.setSize(dp(8), 1);
        options.setDividerDrawable(gap);
        add(column, options, 10);

        LinearLayout status = new LinearLayout(this);
        status.setOrientation(LinearLayout.VERTICAL);
        status.setPadding(dp(14), dp(12), dp(14), dp(12));
        status.setBackground(shape(PANEL, 14, 0));
        headline = label("", 18, TEXT);
        headline.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        headline.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.addView(headline);
        detail = label("", 15, MUTED);
        add(status, detail, 3);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xff4a5d6d));
        add(status, progressBar, 4);
        add(column, status, 12);

        start = button("", true);
        start.setOnClickListener(v -> handleStart());
        add(column, start, 12);

        TextView privacy = label("Camera frames are sent only while reading a paragraph.", 13, MUTED);
        add(column, privacy, 8);
        setContentView(scroll);
    }

    private final class Guides extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Guides() {
            super(MainActivity.this);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setColor(0xbab6f4e6);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(Paint.Cap.ROUND);
        }
        @Override protected void onDraw(Canvas canvas) {
            float inset = dp(17), arm = dp(18);
            float right = getWidth() - inset, bottom = getHeight() - inset;
            corner(canvas, inset, inset, arm, arm);
            corner(canvas, right, inset, -arm, arm);
            corner(canvas, inset, bottom, arm, -arm);
            corner(canvas, right, bottom, -arm, -arm);
        }
        private void corner(Canvas canvas, float x, float y, float dx, float dy) {
            canvas.drawLine(x, y, x + dx, y, paint);
            canvas.drawLine(x, y, x, y + dy, paint);
        }
    }

    private TextView label(String text, float size, int color) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private Button button(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(primary ? 17 : 15);
        b.setAllCaps(false);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinHeight(dp(50));
        b.setMinimumHeight(dp(50));
        b.setMinWidth(dp(48));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{MUTED, primary ? INK : TEXT}));
        var panel = new android.graphics.drawable.StateListDrawable();
        panel.addState(new int[]{-android.R.attr.state_enabled}, shape(PANEL, 13, 0));
        panel.addState(new int[]{android.R.attr.state_focused}, shape(primary ? ACCENT : PANEL, 13, primary ? INK : ACCENT));
        panel.addState(new int[]{android.R.attr.state_selected}, shape(0xff17383a, 13, ACCENT));
        panel.addState(new int[]{}, shape(primary ? ACCENT : PANEL, 13, primary ? 0 : 0xff405260));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x30153432 : 0x30b6f4e6),
                panel, null));
        return b;
    }

    private GradientDrawable shape(int color, int radius, int outline) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        if (outline != 0) shape.setStroke(dp(1), outline);
        return shape;
    }

    private void add(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(child, params);
    }

    private static void setText(TextView view, String text) {
        if (!TextUtils.equals(view.getText(), text)) view.setText(text);
    }

    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}

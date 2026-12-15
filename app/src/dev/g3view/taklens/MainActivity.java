package dev.g3view.taklens;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * TAK Lens on an Android handheld or phone: a TAK client that puts the team's picture into DJI Goggles 3.
 * The server side is TakClient (CoT over TCP on Wi-Fi), the goggles side is USB: the same adb link and start
 * steps as G3AR (Goggles.java), then "tak ..." lines down one g3feed stream and status.txt read back once a
 * second. Engine holds the logic between the two. Nothing touches the goggles until Start is pressed, and the USB
 * link is used only while this screen is in front, as the other goggles apps do.
 */
public final class MainActivity extends Activity {
    static final String ACTION_PERM = "dev.g3view.taklens.USB_PERMISSION";
    static final int HUD_SECS = 1200;
    static final int BG = 0xFF0B100E, PANEL = 0xFF121A17, CARD = 0xFF1A2420, TEXT = 0xFFE6F0EC, DIM = 0xFF8FA39B, GREEN = 0xFF38FF70,
            AMBER = 0xFFFFC040, RED = 0xFFFF5A4C;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Link link;
    private Engine eng;
    private TakClient client;
    private MapView map;
    private SharedPreferences prefs;
    private float dp;
    private volatile boolean alive, resumed, gogglesOn, busy, hudRunning, otherDisplay;
    private volatile Link.Conn usbState = Link.Conn.NONE;
    private volatile String serverDetail = "off", lastLog = "";
    private volatile long launchedAt;
    private boolean startAfterPermission, serverOn;
    private Thread pollThread, feedThread;
    private final LinkedBlockingDeque<String> feedQ = new LinkedBlockingDeque<>(256);
    private final List<String> logLines = new ArrayList<>();
    private TextView gogglesTv, serverTv, droneTv, chatTv, logTv, detailTv;
    private Button primary, connectBtn, followBtn, satBtn, shareBtn, detailBtn;
    private LinearLayout detailCard, listBox;
    private String selected;                              // the contact whose details are open
    private final boolean[] collapsed = new boolean[Engine.GROUPS.length];
    private final List<LinearLayout> rows = new ArrayList<>(); // the contacts list, reused from one refresh to the next
    static final int LIST_MAX = 60;                       // rows per group before "+n more"
    private EditText serverEt, callEt, chatEt;

    // ================================================================ life cycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // the link lives while this screen is on
        dp = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("taklens", MODE_PRIVATE);
        String uid = prefs.getString("uid", null);
        if (uid == null) {
            uid = "TAKLENS-" + java.util.UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.US);
            prefs.edit().putString("uid", uid).apply();
        }
        link = new Link((UsbManager) getSystemService(USB_SERVICE));
        eng = new Engine(uid, new Engine.Out() {
            @Override public void feed(String line) { if (hudRunning) { while (!feedQ.offerLast(line)) feedQ.pollFirst(); } }
            @Override public boolean send(String xml) { return client != null && client.send(xml); }
            @Override public void log(String s) { MainActivity.this.log(s); }
        });
        eng.callsign = prefs.getString("callsign", "G3-DRONE");
        eng.shareDrone = prefs.getBoolean("share", true);
        client = new TakClient(uid, new TakClient.Listener() {
            @Override public void onEvent(Cot.Event e) { eng.onCot(e, System.currentTimeMillis()); }
            @Override public void onState(int s, String detail) {
                eng.onLink(s);
                serverDetail = detail;
                log("server: " + detail);
            }
        });
        alive = true;
        buildUi();
        registerReceiver(permReceiver, new IntentFilter(ACTION_PERM));
        serverOn = prefs.getBoolean("serverOn", false);
        if (serverOn) connectServer();
        ui.post(refresh);
        log("TAK Lens ready. Set the server, then Start goggles HUD.");
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        pollThread = new Thread(this::pollLoop, "taklens-poll");
        pollThread.start();
        feedThread = new Thread(this::feedLoop, "taklens-feed");
        feedThread.start();
    }

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        if (pollThread != null) pollThread.interrupt();
        if (feedThread != null) feedThread.interrupt();
        new Thread(link::close, "taklens-close").start(); // may wait for the adb lock: never on the UI thread
    }

    @Override protected void onDestroy() {
        alive = false;
        unregisterReceiver(permReceiver);
        client.stop();
        new Thread(link::close, "taklens-close").start();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        buildUi();
    }

    private final BroadcastReceiver permReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            log(ok ? "USB access allowed" : "USB access refused");
            if (ok && startAfterPermission) startHud();
            startAfterPermission = false;
        }
    };

    // ================================================================ the screen

    private void buildUi() {
        boolean wide = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        FrameLayout mapBox = new FrameLayout(this);
        boolean follow = map == null || map.follow, sat = map == null ? prefs.getBoolean("sat", true) : map.imagery;
        MapView old = map;
        map = new MapView(this, eng);
        if (old != null) { map.cLat = old.cLat; map.cLon = old.cLon; map.zoom = old.zoom; map.placed = old.placed; }
        map.follow = follow;
        map.imagery = sat;
        map.detail = prefs.getInt("detail", Engine.AUTO);
        map.selected = selected;
        map.onLongPress = this::markDialog;
        map.onTap = this::mapTapped;
        mapBox.addView(map, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(wide ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL); // a row in portrait, clear of the details card
        tools.addView(small("+", v -> map.zoomBy(1)));
        tools.addView(small("−", v -> map.zoomBy(-1)));
        followBtn = small("FOLLOW", v -> { map.follow = !map.follow; map.invalidate(); });
        tools.addView(followBtn);
        satBtn = small("SAT", v -> { map.imagery = !map.imagery; prefs.edit().putBoolean("sat", map.imagery).apply(); map.invalidate(); });
        tools.addView(satBtn);
        detailBtn = small(Engine.DETAIL[map.detail], v -> {
            map.detail = (map.detail + 1) % Engine.DETAIL.length;
            prefs.edit().putInt("detail", map.detail).apply();
            detailBtn.setText(Engine.DETAIL[map.detail]);
            map.invalidate();
        });
        tools.addView(detailBtn);
        if (!wide) for (int i = 0; i < tools.getChildCount(); i++) {
            LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) tools.getChildAt(i).getLayoutParams();
            p.bottomMargin = 0;
            p.rightMargin = d(6);
        }
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        tl.setMargins(d(10), d(10), 0, 0);
        mapBox.addView(tools, tl);
        map.chrome.add(tools);
        // the details of a tapped contact, over the bottom of the map
        detailTv = text("", 13, TEXT);
        LinearLayout brow = new LinearLayout(this);
        brow.addView(big("CENTRE", v -> centreOn(selected)), new LinearLayout.LayoutParams(0, d(42), 1));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, d(42), 1);
        cl.leftMargin = d(8);
        brow.addView(big("CLOSE", v -> select(null)), cl);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-1, -2);
        bl.topMargin = d(8);
        brow.setLayoutParams(bl);
        detailCard = card(detailTv, brow);
        ((GradientDrawable) detailCard.getBackground()).setColor(0xFF1A2420);
        detailCard.setClickable(true); // a tap on the card is not a tap on the map under it
        ((GradientDrawable) detailCard.getBackground()).setStroke(d(1), 0x60FFFFFF);
        // it sits outside the map (top of the side panel in landscape, between map and panel in portrait), so it covers nothing
        detailCard.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        map.insetTop = wide ? 0 : d(66);
        detailCard.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> {
            if (reveal != null) { String u = reveal; reveal = null; ui.post(() -> revealNow(u)); } // after the map has its new size too
        });
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(-1, -2);
        dl.setMargins(d(8), d(8), d(8), d(2));
        detailCard.setLayoutParams(dl);
        TextView hint = text("tap a symbol for details, long-press the map to drop a marker", 11, 0xC0FFFFFF);
        hint.setShadowLayer(4, 0, 0, 0xFF000000);
        hint.setGravity(Gravity.END);
        FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        hl.setMargins(wide ? d(84) : d(10), wide ? d(8) : d(64), d(10), 0); // clear of the map buttons
        mapBox.addView(hint, hl);
        map.chrome.add(hint);
        ui.postDelayed(() -> { hint.setVisibility(View.GONE); map.invalidate(); }, 15000);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(PANEL);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(d(14), d(12), d(14), d(16));
        scroll.addView(col);

        TextView title = text("TAK LENS", 20, GREEN);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.12f);
        col.addView(title);
        col.addView(text("team picture in DJI Goggles 3", 12, DIM));

        gogglesTv = text("", 14, TEXT);
        serverTv = text("", 14, TEXT);
        droneTv = text("", 14, TEXT);
        col.addView(card(gogglesTv, serverTv, droneTv));

        primary = big("START GOGGLES HUD", v -> onPrimary());
        col.addView(primary, lp(-1, d(54), 10));

        serverEt = field(prefs.getString("server", "192.168.1.10:8088"), "TAK server  host:port", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        callEt = field(eng.callsign, "Callsign", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        connectBtn = big("CONNECT", v -> { serverOn = !serverOn; prefs.edit().putBoolean("serverOn", serverOn).apply(); if (serverOn) connectServer(); else { client.stop(); log("server: disconnected"); } });
        shareBtn = big("", v -> { synchronized (eng) { eng.shareDrone = !eng.shareDrone; } prefs.edit().putBoolean("share", eng.shareDrone).apply(); });
        col.addView(label("TAK SERVER"));
        col.addView(serverEt, lp(-1, d(48), 4));
        col.addView(callEt, lp(-1, d(48), 6));
        LinearLayout row = new LinearLayout(this);
        row.addView(connectBtn, new LinearLayout.LayoutParams(0, d(48), 1));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, d(48), 1);
        sl.leftMargin = d(8);
        row.addView(shareBtn, sl);
        col.addView(row, lp(-1, -2, 6));

        col.addView(label("CONTACTS  (tap one for details)"));
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        rows.clear();
        col.addView(card(listBox));

        col.addView(label("CHAT"));
        chatTv = text("", 13, TEXT);
        col.addView(card(chatTv));
        chatEt = field("", "Message to All Chat Rooms", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        chatEt.setImeOptions(EditorInfo.IME_ACTION_SEND);
        chatEt.setOnEditorActionListener((v, a, e) -> { sendChat(); return true; });
        LinearLayout crow = new LinearLayout(this);
        crow.addView(chatEt, new LinearLayout.LayoutParams(0, d(48), 1));
        Button send = big("SEND", v -> sendChat());
        LinearLayout.LayoutParams sdl = new LinearLayout.LayoutParams(d(84), d(48));
        sdl.leftMargin = d(8);
        crow.addView(send, sdl);
        col.addView(crow, lp(-1, -2, 6));

        col.addView(label("LOG"));
        logTv = text("", 11, DIM);
        logTv.setTypeface(Typeface.MONOSPACE);
        col.addView(card(logTv));

        if (wide) {
            root.addView(mapBox, new LinearLayout.LayoutParams(0, -1, 1));
            LinearLayout side = new LinearLayout(this);
            side.setOrientation(LinearLayout.VERTICAL);
            side.setBackgroundColor(PANEL);
            side.addView(detailCard);
            side.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
            root.addView(side, new LinearLayout.LayoutParams(d(Math.min(360, getResources().getConfiguration().screenWidthDp * 2 / 5)), -1));
        } else {
            root.addView(mapBox, new LinearLayout.LayoutParams(-1, 0, 0.9f));
            root.addView(detailCard);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.1f));
        }
        setContentView(root);
        primary.requestFocus();
        renderLog();
    }

    private int d(float v) { return Math.round(v * dp); }

    private LinearLayout.LayoutParams lp(int w, int h, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = d(top);
        return p;
    }

    private TextView text(String s, float sp, int col) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(col);
        return t;
    }

    private TextView label(String s) {
        TextView t = text(s, 11, DIM);
        t.setLetterSpacing(0.14f);
        t.setPadding(0, d(14), 0, d(2));
        return t;
    }

    private LinearLayout card(View... kids) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(d(12), d(9), d(12), d(9));
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(d(10));
        c.setBackground(g);
        for (View k : kids) c.addView(k);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = d(6);
        c.setLayoutParams(p);
        return c;
    }

    /** A button with a visible focus ring, for the handheld's D-pad. */
    private StateListDrawable buttonBg(int fill, float radius) {
        StateListDrawable s = new StateListDrawable();
        GradientDrawable f = new GradientDrawable(), n = new GradientDrawable();
        f.setColor(fill); f.setCornerRadius(radius); f.setStroke(d(3), 0xFFFFFFFF);
        n.setColor(fill); n.setCornerRadius(radius); n.setStroke(d(1), 0x40FFFFFF);
        s.addState(new int[]{android.R.attr.state_focused}, f);
        s.addState(new int[]{android.R.attr.state_pressed}, f);
        s.addState(new int[0], n);
        return s;
    }

    private Button big(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(TEXT);
        b.setPadding(d(6), 0, d(6), 0);
        b.setBackground(buttonBg(0xFF24332D, d(10)));
        b.setOnClickListener(l);
        return b;
    }

    private Button small(String s, View.OnClickListener l) {
        Button b = big(s, l);
        b.setTextSize(s.length() > 1 ? 11 : 20);
        b.setMaxLines(1);
        b.setPadding(d(3), 0, d(3), 0);
        b.setAutoSizeTextTypeUniformWithConfiguration(7, s.length() > 1 ? 11 : 20, 1, android.util.TypedValue.COMPLEX_UNIT_SP); // big fonts: shrink, never wrap
        b.setBackground(buttonBg(0xD0121A17, d(8)));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(d(64), d(46));
        p.bottomMargin = d(6);
        b.setLayoutParams(p);
        return b;
    }

    private EditText field(String value, String hint, int type) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setHintTextColor(0xFF5F726A);
        e.setTextColor(TEXT);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setPadding(d(12), 0, d(12), 0);
        e.setBackground(buttonBg(0xFF0E1512, d(8)));
        return e;
    }

    private void setBtn(Button b, String s, int fill) {
        if (!s.contentEquals(b.getText())) b.setText(s);
        if (!Integer.valueOf(fill).equals(b.getTag())) { b.setTag(fill); b.setBackground(buttonBg(fill, d(10))); }
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!alive) return;
            render();
            ui.postDelayed(this, 500);
        }
    };

    private void render() {
        // the goggles line and the big button
        String g;
        int gc = DIM;
        if (!gogglesOn) g = "Goggles: not started";
        else if (busy) { g = "Goggles: " + lastLog; gc = AMBER; }
        else if (usbState == Link.Conn.NONE) { g = "Goggles: not on USB"; gc = RED; }
        else if (usbState == Link.Conn.NO_PERMISSION) { g = "Goggles: allow USB access"; gc = AMBER; }
        else if (hudRunning) { g = "Goggles: HUD running"; gc = GREEN; }
        else if (otherDisplay) { g = "Goggles: another display app is running"; gc = AMBER; }
        else if (SystemClock.elapsedRealtime() - launchedAt < 25000) { g = "Goggles: starting (10 beeps, then the HUD)"; gc = AMBER; }
        else g = "Goggles: connected, HUD off";
        gogglesTv.setText(g);
        gogglesTv.setTextColor(gc);
        if (hudRunning) setBtn(primary, "STOP GOGGLES HUD", 0xFF5A2620);
        else setBtn(primary, busy ? "WORKING…" : "START GOGGLES HUD", 0xFF1F5A38);
        int st = client.state;
        serverTv.setText(st == 2 ? "Server: linked  (" + client.rxEvents + " in, " + client.txEvents + " out)" : st == 1 ? "Server: " + serverDetail : "Server: off");
        serverTv.setTextColor(st == 2 ? GREEN : st == 1 ? AMBER : DIM);
        setBtn(connectBtn, serverOn ? "DISCONNECT" : "CONNECT", serverOn ? 0xFF3A3320 : 0xFF24332D);
        setBtn(followBtn, "FOLLOW", map.follow ? 0xD01F5A38 : 0xD0121A17);
        setBtn(satBtn, "SAT", map.imagery ? 0xD01F5A38 : 0xD0121A17);
        SpannableStringBuilder cs = new SpannableStringBuilder(), ch = new SpannableStringBuilder();
        synchronized (eng) {
            setBtn(shareBtn, eng.shareDrone ? "SHARING DRONE" : "DRONE HIDDEN", eng.shareDrone ? 0xFF1F5A38 : 0xFF24332D);
            if (eng.droneOk) {
                droneTv.setText(String.format(Locale.US, "Drone: GPS ok, %.0f m up, %.0f m/s, heading %03.0f%s", eng.dUp, Math.hypot(eng.dVn, eng.dVe), eng.dHdg,
                        eng.sos ? "  BEACON ON" : ""));
                droneTv.setTextColor(eng.sos ? 0xFFFF48D8 : GREEN);
            } else {
                droneTv.setText(hudRunning ? "Drone: no GPS fix yet (is the drone on?)" : "Drone: no data (HUD off)");
                droneTv.setTextColor(DIM);
            }
            renderList(st);
            renderDetails();
            int from = Math.max(0, eng.chat.size() - 7);
            for (int i = from; i < eng.chat.size(); i++) {
                Engine.Chat m = eng.chat.get(i);
                int a = ch.length();
                ch.append(m.from).append(": ");
                ch.setSpan(new ForegroundColorSpan(m.ours ? GREEN : 0xFF8FC0FF), a, ch.length(), 0);
                ch.append(m.text).append(i + 1 < eng.chat.size() ? "\n" : "");
            }
            if (eng.chat.isEmpty()) ch.append("no messages yet");
        }
        chatTv.setText(ch);
        map.invalidate();
    }

    // ================================================================ the contacts list and a contact's details

    /** Grouped: alerts, hostile, friendly (echelon high to low), unknown, neutral, markers; a header with a count each. Called with eng locked. */
    private void renderList(int serverState) {
        List<Engine.Contact> list = new ArrayList<>(eng.contacts.values());
        list.sort(Engine.LIST_ORDER);
        int[] count = new int[Engine.GROUPS.length];
        for (Engine.Contact c : list) count[Engine.group(c)]++;
        int used = 0, g = -1, inGroup = 0;
        if (list.isEmpty()) used = setRow(used, null, serverState == 2 ? "none yet" : "connect to a TAK server to see the team", "", DIM, false);
        for (Engine.Contact c : list) {
            int cg = Engine.group(c);
            if (cg != g) {
                g = cg;
                inGroup = 0;
                used = setRow(used, cg, (collapsed[cg] ? "▸ " : "▾ ") + Engine.GROUPS[cg] + "  " + count[cg], collapsed[cg] ? "tap to show" : "", DIM, true);
            }
            if (collapsed[cg]) continue;
            if (++inGroup > LIST_MAX) { if (inGroup == LIST_MAX + 1) used = setRow(used, null, "  +" + (count[cg] - LIST_MAX) + " more", "", DIM, false); continue; }
            String info = Engine.shortKind(c) + (c.dist >= 0 ? "  " + MapView.dist(c.dist) : "");
            used = setRow(used, c.uid, (c.uid.equals(selected) ? "▶ " : "") + c.callsign, info, MapView.colour(c), c.uid.equals(selected));
        }
        for (int i = used; i < rows.size(); i++) rows.get(i).setVisibility(View.GONE);
    }

    /** Row i of the list: tag a uid (a contact), an Integer (a group header) or null (just text). */
    private int setRow(int i, Object tag, String name, String info, int col, boolean bold) {
        if (i >= rows.size()) {
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(d(4), d(5), d(4), d(5));
            r.setMinimumHeight(d(34));
            TextView a = text("", 13, TEXT), b = text("", 12, DIM);
            a.setSingleLine(true);
            a.setEllipsize(android.text.TextUtils.TruncateAt.END);
            b.setSingleLine(true);
            b.setPadding(d(8), 0, 0, 0);
            r.addView(a, new LinearLayout.LayoutParams(0, -2, 1));
            r.addView(b, new LinearLayout.LayoutParams(-2, -2));
            StateListDrawable s = new StateListDrawable();
            GradientDrawable f = new GradientDrawable();
            f.setColor(0x30FFFFFF); f.setCornerRadius(d(6)); f.setStroke(d(2), 0xFFFFFFFF);
            s.addState(new int[]{android.R.attr.state_focused}, f);
            s.addState(new int[]{android.R.attr.state_pressed}, f);
            r.setBackground(s);
            r.setOnClickListener(v -> rowClicked(v.getTag()));
            rows.add(r);
            listBox.addView(r);
        }
        LinearLayout r = rows.get(i);
        r.setVisibility(View.VISIBLE);
        r.setTag(tag);
        r.setFocusable(tag != null);
        r.setClickable(tag != null);
        TextView a = (TextView) r.getChildAt(0), b = (TextView) r.getChildAt(1);
        if (!name.contentEquals(a.getText())) a.setText(name);
        if (!info.contentEquals(b.getText())) b.setText(info);
        a.setTextColor(col);
        a.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        a.setLetterSpacing(tag instanceof Integer ? 0.1f : 0);
        if (tag instanceof Integer) r.setPadding(d(4), d(i == 0 ? 2 : 10), d(4), d(3)); else r.setPadding(d(4), d(5), d(4), d(5));
        return i + 1;
    }

    private void rowClicked(Object tag) {
        if (tag instanceof Integer) { int g = (Integer) tag; collapsed[g] = !collapsed[g]; render(); return; }
        if (!(tag instanceof String)) return;
        select((String) tag);
        centreOn((String) tag);
    }

    private String reveal; // selected from the map while the card was closed: once the card is laid out, keep the symbol in sight

    private void select(String uid) {
        boolean wasOpen = detailCard.getVisibility() == View.VISIBLE;
        selected = uid;
        map.selected = uid;
        if (uid == null) map.insetBottom = 0;
        detailCard.setVisibility(uid == null ? View.GONE : View.VISIBLE);
        render();
        if (uid != null) { if (wasOpen) revealNow(uid); else reveal = uid; }
    }

    private void revealNow(String uid) {
        synchronized (eng) {
            Engine.Contact c = eng.contacts.get(uid);
            if (c != null && map.hidden(c.lat, c.lon)) centreOn(uid);
        }
    }

    private void centreOn(String uid) {
        if (uid == null) return;
        synchronized (eng) {
            Engine.Contact c = eng.contacts.get(uid);
            if (c == null) return;
            map.follow = false;
            map.centreAbove(c.lat, c.lon);
        }
    }

    /** A tap on the map: one symbol opens its details, a group asks which; the empty map closes the details. */
    private void mapTapped(String uid, List<String> group) {
        if (uid == null) { if (selected != null) select(null); return; }
        if (group == null || group.size() < 2) { select(uid); return; }
        final List<String> uids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        synchronized (eng) {
            List<Engine.Contact> cs = new ArrayList<>();
            for (String u : group) { Engine.Contact c = eng.contacts.get(u); if (c != null) cs.add(c); }
            cs.sort(Engine.LIST_ORDER);
            for (Engine.Contact c : cs) {
                uids.add(c.uid);
                String k = Engine.shortKind(c);
                names.add(c.callsign + (k.isEmpty() ? "" : "  ·  " + k) + (c.dist >= 0 ? "  ·  " + MapView.dist(c.dist) : ""));
            }
        }
        if (uids.isEmpty()) return;
        new AlertDialog.Builder(this).setTitle(uids.size() + " here")
                .setItems(names.toArray(new String[0]), (d, i) -> select(uids.get(i)))
                .setNegativeButton("Cancel", null).show();
    }

    /** Called with eng locked. */
    private void renderDetails() {
        if (selected == null || detailTv == null) return;
        Engine.Contact c = eng.contacts.get(selected);
        SpannableStringBuilder b = new SpannableStringBuilder();
        if (c == null) b.append("No longer on the map (expired or deleted).");
        else {
            String d = eng.describe(c, System.currentTimeMillis());
            int nl = d.indexOf('\n');
            b.append(d);
            b.setSpan(new ForegroundColorSpan(MapView.colour(c)), 0, nl, 0);
            b.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), 0, nl, 0);
            b.setSpan(new android.text.style.RelativeSizeSpan(1.15f), 0, nl, 0);
        }
        detailTv.setText(b);
    }

    private void log(String s) {
        android.util.Log.i("TAKLENS", s);
        lastLog = s;
        synchronized (logLines) {
            logLines.add(String.format(Locale.US, "%tT %s", System.currentTimeMillis(), s));
            while (logLines.size() > 60) logLines.remove(0);
        }
        ui.post(this::renderLog);
    }

    private void renderLog() {
        if (logTv == null) return;
        StringBuilder b = new StringBuilder();
        synchronized (logLines) {
            for (int i = Math.max(0, logLines.size() - 9); i < logLines.size(); i++) b.append(logLines.get(i)).append(i + 1 < logLines.size() ? "\n" : "");
        }
        logTv.setText(b);
    }

    // ================================================================ the server, chat, markers

    private void connectServer() {
        String s = serverEt.getText().toString().trim(), cs = callEt.getText().toString().trim();
        if (!cs.isEmpty()) synchronized (eng) { eng.callsign = cs; }
        String host = s;
        int port = 8087; // the usual TAK streaming port when none is given
        int c = s.lastIndexOf(':');
        if (c > 0) {
            host = s.substring(0, c);
            try { port = Integer.parseInt(s.substring(c + 1)); } catch (NumberFormatException e) { port = -1; }
        }
        if (host.isEmpty() || port < 1 || port > 65535) {
            log("server: write it as host:port, for example 192.168.1.10:8088");
            serverOn = false;
            return;
        }
        prefs.edit().putString("server", s).putString("callsign", eng.callsign).apply();
        client.callsign = eng.callsign;
        client.start(host, port);
    }

    private void sendChat() {
        String s = chatEt.getText().toString();
        if (s.trim().isEmpty()) return;
        eng.sendChat(s, System.currentTimeMillis());
        chatEt.setText("");
    }

    private void markDialog(double lat, double lon) {
        final char[] kinds = {'p', 'h', 'f', 'n', 'u'};
        new AlertDialog.Builder(this).setTitle("Drop a marker here")
                .setItems(new String[]{"Spot marker", "Hostile", "Friendly", "Neutral", "Unknown"},
                        (d, i) -> eng.mapMark(kinds[i], lat, lon, System.currentTimeMillis()))
                .setNegativeButton("Cancel", null).show();
    }

    // ================================================================ the goggles: start and stop

    static final String WHAT_START_DOES = "TAK Lens draws over your goggles' view: contacts, a heading tape, a radar and chat.\n\n"
            + "Start does this to the goggles, over USB: the root command (until they restart), SELinux permissive (checked first), "
            + "its files into /data/local/tmp/taklens, one restart of DJI's glasses service to read the drone's position (the screen blinks), "
            + "then 10 beeps and the HUD for 20 minutes. Stop, or the 20 minutes, brings DJI's screen back as it was. Nothing is written to the firmware.\n\n"
            + "Keep flying by the DJI view. The overlay can be wrong or late: don't navigate or avoid obstacles by it. Not made or supported by DJI.";

    private void onPrimary() {
        if (busy) return;
        if (hudRunning) {
            new AlertDialog.Builder(this).setTitle("Stop the goggles HUD?").setMessage("TAK Lens stops drawing and DJI's normal screen comes back.")
                    .setPositiveButton("Stop HUD", (d, w) -> new Thread(() -> {
                        try {
                            log(link.sh("for P in $(pidof g3ar); do case \"$(readlink /proc/$P/exe)\" in " + Goggles.DIR + "/*) kill $P; echo stop sent;; esac; done", 5000).trim());
                        } catch (Exception e) { log("stop: " + e.getMessage()); }
                    }, "taklens-stop").start()).setNegativeButton("Cancel", null).show();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Start the goggles HUD").setMessage(WHAT_START_DOES)
                .setPositiveButton("Start", (d, w) -> { gogglesOn = true; startHud(); }).setNegativeButton("Cancel", null).show();
    }

    /** G3AR's start sequence (g3arapp MainActivity.startAr): root if stock, SELinux, deploy, start. */
    private void startHud() {
        if (busy) return;
        UsbDevice dev = Goggles.find(link.usb);
        if (dev == null) { log("Goggles not found on USB. Plug them into the handheld and turn them on."); return; }
        if (!link.usb.hasPermission(dev)) {
            startAfterPermission = true;
            Intent pi = new Intent(ACTION_PERM).setPackage(getPackageName());
            link.usb.requestPermission(dev, PendingIntent.getBroadcast(this, 0, pi, PendingIntent.FLAG_MUTABLE));
            log("Allow USB access on the handheld's dialog");
            return;
        }
        busy = true;
        new Thread(() -> {
            try {
                UsbDevice g = dev;
                if (AdbUsb.findAdbInterface(g) == null) {
                    log("1/4 root: goggles are stock, sending the root command");
                    link.close();
                    if (!Goggles.sendRoot(link.usb, g, this::log)) { log("could not unlock the goggles: " + lastLog); return; }
                    g = null;
                    for (int i = 0; i < 40 && g == null; i++) { // wait for them to come back with adb
                        Thread.sleep(500);
                        UsbDevice n = Goggles.find(link.usb);
                        if (n != null && AdbUsb.findAdbInterface(n) != null) g = n;
                    }
                    if (g == null) { log("the goggles did not come back after the root command (20 s): re-plug them and try again"); return; }
                    if (!link.usb.hasPermission(g)) {
                        startAfterPermission = true;
                        Intent pi = new Intent(ACTION_PERM).setPackage(getPackageName());
                        link.usb.requestPermission(g, PendingIntent.getBroadcast(this, 0, pi, PendingIntent.FLAG_MUTABLE));
                        log("Allow USB access again (the goggles re-connected)");
                        return;
                    }
                } else log("1/4 root: already rooted");
                String owner = link.sh("for p in g3view g3st3d g3ar; do for P in $(pidof $p); do readlink /proc/$P/exe; done; done", 5000).trim();
                if (owner.startsWith(Goggles.DIR + "/")) { log("the HUD is already running: attached"); return; }
                if (!owner.isEmpty()) { log("not starting: another display app has the goggles screen (" + owner + "). Stop it first."); return; }
                log("2/4 SELinux");
                boolean ok;
                synchronized (link.lock) { link.sh("true", 3000); ok = Goggles.selinuxPermissive(link.adb, this::log); }
                if (!ok) { log("not started: " + lastLog); return; }
                log("3/4 copying TAK Lens to the goggles");
                synchronized (link.lock) { Goggles.deploy(link.adb, getAssets(), null, this::log); }
                log("4/4 start");
                synchronized (link.lock) { Goggles.start(link.adb, HUD_SECS, this::log); }
                launchedAt = SystemClock.elapsedRealtime();
            } catch (Exception e) {
                log("ERROR: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
                link.close();
            } finally {
                busy = false;
            }
        }, "taklens-start").start();
    }

    // ================================================================ the goggles: status in, commands out

    /**
     * While this screen is in front: is our HUD running, its status.txt, and the engine's tick (twice a second).
     * Every question to the goggles starts programs there, which takes time from the HUD, so while our HUD is up
     * they are asked little: status.txt once a second (a shell and a cat), and who holds the display (seven
     * programs) only every 10 s or when status.txt is gone.
     */
    private void pollLoop() {
        Thread me = Thread.currentThread();
        int pass = 0, sinceWho = 0;
        boolean askWho = true;
        while (alive && resumed && pollThread == me) {
            long now = System.currentTimeMillis();
            boolean running = false, other = false;
            String status = null;
            usbState = gogglesOn ? link.state() : Link.Conn.NONE;
            boolean ask = gogglesOn && usbState == Link.Conn.ADB && !busy;
            boolean who = !hudRunning || askWho || sinceWho >= 10;
            if (ask && !who && (pass++ & 1) == 1) { running = true; ask = false; } // the pass between two reads: the tick only
            if (ask) {
                try {
                    String out = link.sh((who ? "for p in g3view g3st3d g3ar; do for P in $(pidof $p); do readlink /proc/$P/exe; done; done; " : "")
                            + "echo ==; cat " + Goggles.DIR + "/status.txt 2>/dev/null", 3000);
                    int cut = out.indexOf("==");
                    String st = cut < 0 ? "" : out.substring(cut + 2);
                    if (who) {
                        String name = cut < 0 ? "" : out.substring(0, cut).trim();
                        running = name.startsWith(Goggles.DIR + "/");
                        other = !running && !name.isEmpty();
                        askWho = false;
                        sinceWho = 0;
                    } else {
                        running = true;                     // as the last full check said; the HUD removes status.txt when it ends
                        askWho = st.trim().isEmpty();
                        sinceWho++;
                    }
                    if (running && !st.trim().isEmpty()) status = st;
                } catch (Exception e) { askWho = true; /* the link reconnects on the next pass */ }
            }
            if (running && !hudRunning) log("goggles HUD is up");
            if (!running && hudRunning) log("goggles HUD stopped: DJI's screen is back");
            hudRunning = running;
            otherDisplay = other;
            if (status != null) eng.onStatus(status, now);
            eng.tick(now, running);
            try { Thread.sleep(500); } catch (InterruptedException e) { break; }
        }
    }

    /** One g3feed stream to the goggles; the queued "tak ..." lines go down it a batch at a time (G3AR's feed). */
    private void feedLoop() {
        Thread me = Thread.currentThread();
        AdbUsb.Stream s = null;
        AdbUsb on = null;
        final boolean[] ended = {false};
        try {
            while (alive && resumed && feedThread == me) {
                String first;
                try { first = feedQ.poll(500, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { break; }
                if (first == null) continue;
                StringBuilder b = new StringBuilder(first).append('\n');
                int n = 1;
                for (String l; b.length() < 3500 && (l = feedQ.pollFirst()) != null; n++) b.append(l).append('\n');
                if (!hudRunning || usbState != Link.Conn.ADB) continue; // nowhere to go: dropped, the engine sends it all again
                byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
                try {
                    synchronized (link.lock) {
                        if (s == null || ended[0] || link.adb == null || link.adb != on) {
                            if (s != null && !ended[0] && link.adb != null && link.adb == on) link.adb.unlisten(s);
                            s = null;
                            link.sh("true", 3000);
                            on = link.adb;
                            on.shell("for P in $(pidof g3feed); do case \"$(readlink /proc/$P/exe)\" in " + Goggles.DIR + "/*) kill $P;; esac; done", 3000);
                            ended[0] = false;
                            s = on.listen("exec:" + Goggles.DIR + "/g3feed", data -> {
                                if (data == null) ended[0] = true;
                                else log(new String(data, StandardCharsets.UTF_8).trim());
                            });
                        }
                        on.write(s, bytes, 0, bytes.length, null);
                    }
                } catch (Exception e) {
                    log("feed: " + e.getMessage() + " (" + n + " line(s) lost, sending again)");
                    eng.refeed();
                    s = null;
                    try { Thread.sleep(1000); } catch (InterruptedException x) { break; }
                }
            }
        } finally {
            synchronized (link.lock) { if (s != null && !ended[0] && link.adb != null && link.adb == on) link.adb.unlisten(s); }
        }
    }
}

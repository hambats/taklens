package dev.g3view.taklens;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The tactical map on the handheld: satellite imagery (Esri World Imagery tiles over Wi-Fi, kept on disk; a plain
 * grid without them), the drone with its view cone and trail, and every contact in its affiliation frame. Drag to
 * pan, pinch or the buttons to zoom, long-press to drop a marker. It follows the drone until the map is dragged.
 */
final class MapView extends View {
    interface OnLongPress { void at(double lat, double lon); }
    /** A tap on a symbol: its uid, and when others are grouped under it, all of their uids (it first); null uid for empty map. */
    interface OnTap { void tapped(String uid, List<String> group); }

    // Satellite tiles. Default: USGS The National Map imagery (public domain, US only, sharp to about zoom 16).
    // To use another source, put its {z}/{y}/{x} template here as a printf with three %d (z, y, x) and set TILES_MAXZ
    // to how deep it has imagery. Esri World Imagery, for one, needs an ArcGIS subscription and is not set here.
    static String TILES = "https://basemap.nationalmap.gov/arcgis/rest/services/USGSImageryOnly/MapServer/tile/%d/%d/%d";
    static int TILES_MAXZ = 16; // the deepest zoom the source actually has; beyond it the app upscales
    private final Engine eng;
    private final float dp;
    /** Views laid over the map in the same box (the buttons, the hint): labels keep out from under them. */
    public final List<android.view.View> chrome = new ArrayList<>();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), tp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final LruCache<Long, Bitmap> cache = new LruCache<Long, Bitmap>(48 * 1024 * 1024) {
        @Override protected int sizeOf(Long k, Bitmap b) { return b.getByteCount(); }
    };
    private final Set<Long> loading = Collections.synchronizedSet(new HashSet<>());
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final File dir;
    double cLat = 35.7796, cLon = -78.6382, zoom = 16; // until the first position arrives
    boolean follow = true, imagery = true;
    boolean placed;
    OnLongPress onLongPress;
    OnTap onTap;
    String selected;                 // the contact whose details are open: always drawn, ringed
    int detail = Engine.AUTO;        // Engine.ALL / PLT_UP / CO_UP / AUTO
    int minRank;                     // what the last frame used
    int hiddenN, groupedN;
    // where the last frame drew each symbol, for taps: x, y, then the uids (the first is the symbol, the rest its group)
    private final List<float[]> hitXY = new ArrayList<>();
    private final List<List<String>> hitUids = new ArrayList<>();
    private final ScaleGestureDetector pinch;
    private final GestureDetector touch;

    MapView(Context c, Engine eng) {
        super(c);
        this.eng = eng;
        dp = c.getResources().getDisplayMetrics().density;
        dir = new File(c.getCacheDir(), "tiles");
        dir.mkdirs();
        setBackgroundColor(0xFF0B100E);
        pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                zoomBy(Math.log(d.getScaleFactor()) / Math.log(2));
                return true;
            }
        });
        touch = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }

            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                double s = scale();
                cLon = unX(mx(cLon) + dx / s);
                cLat = unY(my(cLat) + dy / s);
                follow = false;
                invalidate();
                return true;
            }

            @Override public void onLongPress(MotionEvent e) {
                if (onLongPress == null) return;
                double s = scale();
                onLongPress.at(unY(my(cLat) + (e.getY() - getHeight() / 2f) / s), unX(mx(cLon) + (e.getX() - getWidth() / 2f) / s));
            }

            @Override public boolean onDoubleTap(MotionEvent e) { zoomBy(1); return true; }

            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (onTap == null) return false;
                int best = -1;
                float bd = 26 * dp;
                for (int i = 0; i < hitXY.size(); i++) {
                    float d = (float) Math.hypot(hitXY.get(i)[0] - e.getX(), hitXY.get(i)[1] - e.getY());
                    if (d < bd) { bd = d; best = i; }
                }
                if (best < 0) onTap.tapped(null, null);
                else onTap.tapped(hitUids.get(best).get(0), hitUids.get(best));
                return true;
            }
        });
    }

    void zoomBy(double d) { zoom = Math.max(3, Math.min(19.5, zoom + d)); invalidate(); }

    void centre(double lat, double lon) { cLat = lat; cLon = lon; invalidate(); }

    float insetBottom, insetTop; // px of the map hidden under the details card (bottom) and the row of map buttons (top)

    /** Centre it in the part of the map that is not under the details card or the buttons. */
    void centreAbove(double lat, double lon) { cLon = lon; cLat = unY(my(lat) - (insetTop - insetBottom) / 2 / scale()); invalidate(); }

    /** Is this place under the details card, under the buttons or off the map? */
    boolean hidden(double lat, double lon) {
        float x = sx(lon), y = sy(lat);
        return x < 0 || x > getWidth() || y < insetTop + 20 * dp || y > getHeight() - insetBottom - 24 * dp;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        pinch.onTouchEvent(e);
        if (!pinch.isInProgress()) touch.onTouchEvent(e);
        return true;
    }

    // Web Mercator, in "world pixels" of a 256 px map at zoom 0
    private static double mx(double lon) { return (lon + 180) / 360 * 256; }
    private static double my(double lat) {
        double s = Math.sin(Math.toRadians(Math.max(-85, Math.min(85, lat))));
        return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * 256;
    }
    private static double unX(double x) { return x / 256 * 360 - 180; }
    private static double unY(double y) { return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y / 256)))); }
    private double scale() { return Math.pow(2, zoom); }
    private float sx(double lon) { return (float) ((mx(lon) - mx(cLon)) * scale() + getWidth() / 2.0); }
    private float sy(double lat) { return (float) ((my(lat) - my(cLat)) * scale() + getHeight() / 2.0); }

    @Override protected void onDraw(Canvas cv) {
        int w = getWidth(), h = getHeight();
        synchronized (eng) {
            if (eng.droneOk && (follow || !placed)) { cLat = eng.dLat; cLon = eng.dLon; placed = true; }
            else if (!placed && !eng.contacts.isEmpty()) { // no drone yet: start in the middle of the contacts
                double la = 0, lo = 0;
                for (Engine.Contact c : eng.contacts.values()) { la += c.lat; lo += c.lon; }
                cLat = la / eng.contacts.size(); cLon = lo / eng.contacts.size(); placed = true;
            }
            if (imagery) tiles(cv, w, h); else grid(cv, w, h);
            overlay(cv, w, h);
        }
    }

    private void tiles(Canvas cv, int w, int h) {
        int z = (int) Math.max(3, Math.min(TILES_MAXZ, Math.round(zoom - 0.35))); // clamp to what the source has; the scale below upscales
        double ts = 256 * Math.pow(2, zoom - z), n = Math.pow(2, z);
        double x0 = mx(cLon) / 256 * n - w / 2.0 / ts, y0 = my(cLat) / 256 * n - h / 2.0 / ts;
        for (int ty = (int) Math.floor(y0); ty <= (int) Math.floor(y0 + h / ts); ty++)
            for (int tx = (int) Math.floor(x0); tx <= (int) Math.floor(x0 + w / ts); tx++) {
                if (ty < 0 || ty >= n) continue;
                int wx = (int) (((tx % n) + n) % n);
                float l = (float) ((tx - x0) * ts), t = (float) ((ty - y0) * ts);
                Bitmap b = tile(z, wx, ty);
                if (b != null) cv.drawBitmap(b, null, new RectF(l, t, (float) (l + ts + 0.5), (float) (t + ts + 0.5)), tp);
            }
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x38000000); // a touch darker, so the symbols read
        cv.drawRect(0, 0, w, h, p);
    }

    private Bitmap tile(int z, int x, int y) {
        final long key = ((long) z << 48) | ((long) x << 24) | y;
        Bitmap b = cache.get(key);
        if (b != null || !loading.add(key)) return b;
        pool.execute(() -> {
            try {
                File f = new File(dir, z + "_" + x + "_" + y + ".jpg");
                byte[] data;
                if (f.length() > 0) data = Files.readAllBytes(f.toPath());
                else {
                    HttpURLConnection c = (HttpURLConnection) new URL(String.format(Locale.US, TILES, z, y, x)).openConnection();
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(8000);
                    c.setRequestProperty("User-Agent", "TAKLens/0.1 (+https://github.com/hambats/taklens)");
                    try (InputStream in = c.getInputStream()) {
                        ByteArrayOutputStream o = new ByteArrayOutputStream();
                        byte[] buf = new byte[16384];
                        for (int k; (k = in.read(buf)) > 0; ) o.write(buf, 0, k);
                        data = o.toByteArray();
                    }
                    Files.write(f.toPath(), data);
                }
                Bitmap bm = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (bm != null) { cache.put(key, bm); postInvalidate(); }
                loading.remove(key);
            } catch (Exception e) {
                // offline or no such tile: try again in a while, not on every frame
                postDelayed(() -> loading.remove(key), 15000);
            }
        });
        return null;
    }

    private void grid(Canvas cv, int w, int h) {
        double mpp = 156543.03 * Math.cos(Math.toRadians(cLat)) / scale(), step = 10;
        for (double s : new double[]{10, 50, 100, 500, 1000, 5000, 10000, 50000, 100000}) { step = s; if (s / mpp > 60 * dp) break; }
        float px = (float) (step / mpp);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1);
        p.setColor(0xFF1C2823);
        for (float x = w / 2f % px; x < w; x += px) cv.drawLine(x, 0, x, h, p);
        for (float y = h / 2f % px; y < h; y += px) cv.drawLine(0, y, w, y, p);
    }

    private void overlay(Canvas cv, int w, int h) {
        // the drone's trail
        if (eng.trail.size() > 1) {
            path.rewind();
            for (int i = 0; i < eng.trail.size(); i++) {
                double[] q = eng.trail.get(i);
                if (i == 0) path.moveTo(sx(q[1]), sy(q[0])); else path.lineTo(sx(q[1]), sy(q[0]));
            }
            stroke(0xC0FFFFFF, 1.6f * dp);
            cv.drawPath(path, p);
        }
        // drawn lines (the front line): a dark casing, then dashes; their names go on with the labels
        List<Object[]> lineNames = new ArrayList<>();
        for (Engine.Shape sh : new ArrayList<>(eng.shapes.values())) {
            if (sh.pts.size() < 2) continue;
            path.rewind();
            float lx0 = 0, ly0 = 0, best = -1;
            for (int i = 0; i < sh.pts.size(); i++) {
                float x = sx(sh.pts.get(i)[1]), y = sy(sh.pts.get(i)[0]);
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
                float in = Math.min(Math.min(x, w - x), Math.min(y, h - y)); // the point deepest inside the view takes the name
                if (in > best) { best = in; lx0 = x; ly0 = y; }
            }
            // front line red dots, perimeter blue and solid, wire green dots, a gun's fire line thin orange dashes
            char kd = sh.kind;
            int lc = kd == 'f' ? 0xFFFF5A4C : kd == 'p' ? 0xFF6EC6FF : kd == 'w' ? 0xFF7BFC6A : kd == 'r' ? 0xFFFF9A3C : 0xFFFFD24A;
            float lw = (kd == 'r' ? 2 : 3) * dp;
            stroke(0xC0000000, lw + 3 * dp);
            cv.drawPath(path, p);
            stroke(lc, lw);
            if (kd != 'p') p.setPathEffect(new android.graphics.DashPathEffect(kd == 'r' ? new float[]{12 * dp, 7 * dp} : kd == 'w' ? new float[]{2 * dp, 7 * dp} : new float[]{3 * dp, 9 * dp}, 0));
            cv.drawPath(path, p);
            p.setPathEffect(null);
            if (best > 20 * dp && kd != 'r') lineNames.add(new Object[]{sh.name, lx0, ly0, lc}); // a fire line is named by its gun's mark
        }
        // contacts: the detail setting hides the small units, then what still overlaps spreads or groups
        float s = 11 * dp;
        double mppNow = 156543.03 * Math.cos(Math.toRadians(cLat)) / scale();
        minRank = Engine.minRank(detail, 2.8 * s * mppNow);
        List<Engine.Contact> cs = new ArrayList<>();
        hiddenN = 0;
        for (Engine.Contact c : eng.contacts.values()) {
            float x = sx(c.lon), y = sy(c.lat);
            if (x < -60 * dp || x > w + 60 * dp || y < -60 * dp || y > h + 60 * dp) continue;
            if (!c.uid.equals(selected) && !Engine.shows(c, minRank, detail)) { hiddenN++; continue; }
            cs.add(c);
        }
        cs.sort(Engine.MAP_ORDER);
        for (int i = 0; i < cs.size(); i++) if (cs.get(i).uid.equals(selected)) { cs.add(0, cs.remove(i)); break; }
        int n = cs.size();
        float[] tx = new float[n], ty = new float[n], hw = new float[n], up = new float[n], dn = new float[n];
        for (int i = 0; i < n; i++) {
            Engine.Contact c = cs.get(i);
            tx[i] = sx(c.lon); ty[i] = sy(c.lat);
            hw[i] = 1.45f * s; up[i] = (c.ech != 0 ? 1.8f : 1.25f) * s; dn[i] = (c.hq ? 1.9f : 1.25f) * s;
        }
        Engine.Declutter dc = new Engine.Declutter(tx, ty, hw, up, dn, w, h);
        hitXY.clear();
        hitUids.clear();
        List<List<String>> groups = new ArrayList<>();
        groupedN = 0;
        for (int i = 0; i < n; i++) groups.add(null);
        for (int i = 0; i < n; i++)
            if (dc.into[i] >= 0) {
                if (groups.get(dc.into[i]) == null) { groups.set(dc.into[i], new ArrayList<>()); groups.get(dc.into[i]).add(cs.get(dc.into[i]).uid); }
                groups.get(dc.into[i]).add(cs.get(i).uid);
                groupedN++;
            }
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        List<RectF> taken = new ArrayList<>();
        // no label under what sits over the map: its buttons, the hint while it shows, and the scale and count line at the bottom
        for (android.view.View v : chrome) if (v.getVisibility() == VISIBLE && v.getWidth() > 0) taken.add(new RectF(v.getLeft(), v.getTop(), v.getRight(), v.getBottom()));
        taken.add(new RectF(0, h - 30 * dp, w, h));
        for (int i = 0; i < n; i++) if (dc.moved[i]) { // a leader line from the true place to the moved symbol
            stroke(0xC0000000, 3.2f * dp);
            cv.drawLine(tx[i], ty[i], dc.x[i], dc.y[i], p);
            stroke(colour(cs.get(i)), 1.4f * dp);
            cv.drawLine(tx[i], ty[i], dc.x[i], dc.y[i], p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF000000);
            cv.drawCircle(tx[i], ty[i], 3.6f * dp, p);
            p.setColor(colour(cs.get(i)));
            cv.drawCircle(tx[i], ty[i], 2.4f * dp, p);
        }
        for (int i = n - 1; i >= 0; i--) { // the most important last, on top
            if (dc.into[i] >= 0) continue;
            Engine.Contact c = cs.get(i);
            float x = dc.x[i], y = dc.y[i];
            int col = colour(c);
            if (c.speed > 0.5 && c.course >= 0) { // a course line
                double a = Math.toRadians(c.course);
                stroke(0xA0000000, 3.6f * dp);
                cv.drawLine(x, y, x + (float) Math.sin(a) * 30 * dp, y - (float) Math.cos(a) * 30 * dp, p);
                stroke(col, 2 * dp);
                cv.drawLine(x, y, x + (float) Math.sin(a) * 30 * dp, y - (float) Math.cos(a) * 30 * dp, p);
            }
            symbol(cv, x, y, s, c.aff, c.dim, col);
            unitDetail(cv, x, y, s, c, col);
            if (c.uid.equals(selected)) {
                stroke(0xE0000000, 5 * dp);
                cv.drawCircle(x, y, 2.1f * s, p);
                stroke(0xFFFFFFFF, 2.5f * dp);
                cv.drawCircle(x, y, 2.1f * s, p);
            }
            taken.add(new RectF(x - hw[i], y - up[i], x + hw[i], y + dn[i]));
            List<String> g = groups.get(i);
            if (g != null) { // "+n": more under this one; a tap lists them
                float bx = x + 1.35f * s, by = y - 0.95f * s, br = 0.78f * s;
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xF0101010);
                cv.drawCircle(bx, by, br, p);
                stroke(0xFFFFFFFF, 1.4f * dp);
                cv.drawCircle(bx, by, br, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFFFFFFFF);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize((g.size() - 1 > 9 ? 8.5f : 10f) * dp);
                cv.drawText("+" + (g.size() - 1), bx, by + 3.5f * dp, p);
                taken.add(new RectF(bx - br, by - br, bx + br, by + br));
            }
            hitXY.add(new float[]{x, y});
            hitUids.add(g != null ? g : Collections.singletonList(c.uid));
        }
        Collections.reverse(hitXY); // the most important first, so a tap between two picks it
        Collections.reverse(hitUids);
        // the labels after every symbol, each on a dark plate (the HUD's look): line names first, then the contacts, the
        // most important first, each in the first free place
        p.setTextSize(12.5f * dp);
        p.setTextAlign(Paint.Align.CENTER);
        for (Object[] ln : lineNames) {
            String name = (String) ln[0];
            float x = (Float) ln[1], y = (Float) ln[2], th = 14 * dp, tw = p.measureText(name) / 2 + 6 * dp;
            float[][] spots = {{x + tw + 4 * dp, y - 8 * dp}, {x - tw - 4 * dp, y - 8 * dp}, {x + tw + 4 * dp, y + th + 6 * dp}, {x - tw - 4 * dp, y + th + 6 * dp},
                    {x, y - 2.2f * th}, {x, y + 2.6f * th}};
            for (float[] q : spots) {
                RectF r = new RectF(q[0] - tw, q[1] - th + 1 * dp, q[0] + tw, q[1] + 4 * dp);
                boolean free = r.left > 0 && r.right < w && r.top > 0 && r.bottom < h;
                for (RectF t : taken) if (RectF.intersects(r, t)) { free = false; break; }
                if (!free) continue;
                taken.add(r);
                plate(cv, r);
                p.setStyle(Paint.Style.FILL);
                p.setColor((Integer) ln[3]);
                cv.drawText(name, q[0], q[1], p);
                break;
            }
        }
        for (int i = 0; i < n; i++) {
            if (dc.into[i] >= 0) continue;
            Engine.Contact c = cs.get(i);
            float x = dc.x[i], y = dc.y[i], th = 14 * dp;
            String lab = c.callsign + (c.dist >= 0 ? "  " + dist(c.dist) : "");
            float tw = p.measureText(lab) / 2 + 6 * dp;
            float top = up[i], bot = dn[i] - 0.05f * s;
            float[][] spots = {{x, y + bot + th + 2 * dp}, {x, y - top - 7 * dp}, {x + 1.6f * s + tw, y + 5 * dp}, {x - 1.6f * s - tw, y + 5 * dp},
                    {x, y + bot + 2.3f * th + 2 * dp}, {x, y - top - 7 * dp - 1.3f * th}};
            RectF box = null;
            float lx = 0, ly = 0;
            for (float[] q : spots) {
                RectF r = new RectF(q[0] - tw, q[1] - th + 1 * dp, q[0] + tw, q[1] + 4 * dp);
                boolean free = true;
                for (RectF t : taken) if (RectF.intersects(r, t)) { free = false; break; }
                if (free) { box = r; lx = q[0]; ly = q[1]; break; }
            }
            if (box == null) continue; // a crowd: the symbol stays, the list has the name
            taken.add(box);
            plate(cv, box);
            p.setStyle(Paint.Style.FILL);
            p.setColor(colour(c));
            cv.drawText(lab, lx, ly, p);
        }
        // the drone: its view cone and an arrow along the heading
        if (eng.droneOk) {
            float x = sx(eng.dLon), y = sy(eng.dLat);
            cv.save();
            cv.rotate((float) eng.dHdg, x, y);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x30FFFFFF);
            cv.drawArc(new RectF(x - 90 * dp, y - 90 * dp, x + 90 * dp, y + 90 * dp), -90 - 55, 110, true, p);
            path.rewind();
            path.moveTo(x, y - 15 * dp); path.lineTo(x + 10 * dp, y + 11 * dp); path.lineTo(x, y + 5 * dp); path.lineTo(x - 10 * dp, y + 11 * dp);
            path.close();
            p.setColor(0xFFFFFFFF);
            cv.drawPath(path, p);
            stroke(0xFF000000, 1.5f * dp);
            cv.drawPath(path, p);
            cv.restore();
        }
        // scale bar, bottom left
        double mpp = 156543.03 * Math.cos(Math.toRadians(cLat)) / scale(), len = 10;
        for (double q : new double[]{10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 50000, 100000, 500000}) { len = q; if (q / mpp > 70 * dp) break; }
        float bx = 14 * dp, by = h - 16 * dp, bw = (float) (len / mpp);
        stroke(0xFF000000, 5 * dp);
        cv.drawLine(bx, by, bx + bw, by, p);
        stroke(0xFFFFFFFF, 2.5f * dp);
        cv.drawLine(bx, by, bx + bw, by, p);
        p.setStyle(Paint.Style.FILL);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTextSize(12 * dp);
        p.setColor(0xFFFFFFFF);
        p.setShadowLayer(3 * dp, 0, 0, 0xFF000000);
        cv.drawText(dist(len), bx + bw + 8 * dp, by + 4 * dp, p);
        // what the detail setting left out, bottom right
        String st = (minRank == 0 ? "all units" : minRank == 4 ? "platoon and up" : "company and up") + (detail == Engine.AUTO ? " (auto)" : "")
                + (hiddenN > 0 ? ", " + hiddenN + " hidden" : "") + (groupedN > 0 ? ", " + groupedN + " grouped" : "");
        float free = w - 12 * dp - (bx + bw + 8 * dp + p.measureText(dist(len)) + 14 * dp);
        p.setTextAlign(Paint.Align.RIGHT);
        p.setTextSize(11.5f * dp);
        if (p.measureText(st) > free) st = (hiddenN > 0 ? hiddenN + " hidden" : "") + (groupedN > 0 ? (hiddenN > 0 ? ", " : "") + groupedN + " grouped" : "");
        cv.drawText(st, w - 12 * dp, p.measureText(st) > free ? by - 18 * dp : by + 4 * dp, p); // no room beside the scale: above it
        p.clearShadowLayer();
    }

    /** The dark plate behind a label: the same glass the goggles HUD puts behind its text. */
    private void plate(Canvas cv, RectF r) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xB8050A10);
        cv.drawRoundRect(r, 5 * dp, 5 * dp, p);
        stroke(0x38C8DCF0, 1 * dp);
        cv.drawRoundRect(r, 5 * dp, 5 * dp, p);
    }

    private void stroke(int col, float width) {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(width);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(col);
    }

    static int colour(Engine.Contact c) {
        switch (c.aff) {
            case 'f': return 0xFF58A6FF;
            case 'h': return 0xFFFF4444;
            case 'n': return 0xFF48E070;
            case 'u': return 0xFFFFE248;
            case 'a': return 0xFFFF48D8;
            default: return c.inGoggles ? 0xFF48E8FF : 0xFFFF9C40;
        }
    }

    static String dist(double m) {
        return m < 995 ? String.format(Locale.US, "%.0f m", m) : String.format(Locale.US, m < 9950 ? "%.1f km" : "%.0f km", m / 1000);
    }

    /** The same frames as the goggles: rectangle friendly, diamond hostile, square neutral, quatrefoil unknown, ring a marker. */
    /** What a ground unit is (inside the frame), its echelon (above it) and the headquarters staff. */
    private void unitDetail(Canvas cv, float x, float y, float s, Engine.Contact c, int col) {
        if (c.dim == 'A' || c.aff == 'p' || c.aff == 'a') return;
        float w = c.aff == 'f' ? 1.35f * s : c.aff == 'h' ? 0.57f * s : c.aff == 'n' ? 0.95f * s : 0.7f * s;
        float hh = c.aff == 'f' ? 0.9f * s : c.aff == 'h' ? 0.57f * s : c.aff == 'n' ? 0.95f * s : 0.7f * s;
        stroke(0xFFFFFFFF, 1.5f * dp);
        if (c.fn == 'i') { cv.drawLine(x - w, y - hh, x + w, y + hh, p); cv.drawLine(x - w, y + hh, x + w, y - hh, p); }
        else if (c.fn == 'r') cv.drawLine(x - w, y + hh, x + w, y - hh, p);
        else if (c.fn == 'd') { cv.drawLine(x, y - hh, x, y + hh, p); cv.drawLine(x - w, y, x + w, y, p); }
        else if (c.fn == 'm') {
            cv.drawLine(x, y + 0.45f * s, x, y - 0.5f * s, p);
            cv.drawLine(x - 0.25f * s, y - 0.2f * s, x, y - 0.5f * s, p);
            cv.drawLine(x + 0.25f * s, y - 0.2f * s, x, y - 0.5f * s, p);
            cv.drawCircle(x, y + 0.45f * s, 0.17f * s, p);
        } else if (c.fn == 'a') cv.drawRoundRect(new RectF(x - 0.6f * s, y - 0.3f * s, x + 0.6f * s, y + 0.3f * s), 0.3f * s, 0.3f * s, p);
        else if (c.fn == 'v') {
            cv.drawLine(x - 0.5f * s, y + 0.1f * s, x + 0.5f * s, y + 0.1f * s, p);
            p.setStyle(Paint.Style.FILL);
            cv.drawCircle(x - 0.3f * s, y + 0.35f * s, 0.14f * s, p);
            cv.drawCircle(x + 0.3f * s, y + 0.35f * s, 0.14f * s, p);
        }
        float top = y - (c.aff == 'h' ? 1.15f : c.aff == 'f' ? 0.9f : 0.95f) * s - 0.2f * s, g = 0.42f * s;
        for (int pass = 0; pass < 2; pass++) { // a dark casing, then the colour
            int ink = pass == 0 ? 0xE0000000 : col;
            float extra = pass == 0 ? 1.2f * dp : 0;
            if (c.ech == 'A') {
                stroke(ink, 1.6f * dp + 2 * extra);
                cv.drawCircle(x, top - 0.24f * s, 0.24f * s, p);
                cv.drawLine(x - 0.3f * s, top + 0.06f * s, x + 0.3f * s, top - 0.54f * s, p);
            } else if (c.ech >= 'B' && c.ech <= 'D') {
                int n = c.ech - 'A';
                p.setStyle(Paint.Style.FILL);
                p.setColor(ink);
                for (int i = 0; i < n; i++) cv.drawCircle(x + (i - (n - 1) / 2f) * g, top - 0.16f * s, 0.16f * s + extra, p);
            } else if (c.ech >= 'E' && c.ech <= 'G') {
                int n = c.ech - 'D';
                stroke(ink, 2.2f * dp + 2 * extra);
                for (int i = 0; i < n; i++) cv.drawLine(x + (i - (n - 1) / 2f) * g * 0.8f, top, x + (i - (n - 1) / 2f) * g * 0.8f, top - 0.45f * s, p);
            } else if (c.ech == 'H') {
                stroke(ink, 2 * dp + 2 * extra);
                cv.drawLine(x - 0.22f * s, top, x + 0.22f * s, top - 0.44f * s, p);
                cv.drawLine(x - 0.22f * s, top - 0.44f * s, x + 0.22f * s, top, p);
            }
            if (c.hq) {
                float hx = c.aff == 'f' ? x - 1.35f * s : c.aff == 'h' ? x - 1.15f * s : x - 0.95f * s, hy = c.aff == 'h' ? y : y + 0.9f * s;
                stroke(ink, 2.2f * dp + 2 * extra);
                cv.drawLine(hx, hy, hx, hy + 0.9f * s, p);
            }
        }
    }

    private void symbol(Canvas cv, float x, float y, float s, char aff, char dim, int col) {
        boolean air = dim == 'A';
        path.rewind();
        if (aff == 'f' && !air) path.addRect(x - 1.35f * s, y - 0.9f * s, x + 1.35f * s, y + 0.9f * s, Path.Direction.CW);
        else if (aff == 'f') { path.moveTo(x - 1.1f * s, y + 0.9f * s); path.lineTo(x - 1.1f * s, y - 0.1f * s);
            path.arcTo(new RectF(x - 1.1f * s, y - 0.95f * s, x + 1.1f * s, y + 0.75f * s), 180, 180); path.lineTo(x + 1.1f * s, y + 0.9f * s); }
        else if (aff == 'h' && !air) { path.moveTo(x, y - 1.15f * s); path.lineTo(x + 1.15f * s, y); path.lineTo(x, y + 1.15f * s); path.lineTo(x - 1.15f * s, y); path.close(); }
        else if (aff == 'h') { path.moveTo(x - 1.1f * s, y + 0.9f * s); path.lineTo(x - 1.1f * s, y + 0.15f * s); path.lineTo(x, y - 1.1f * s);
            path.lineTo(x + 1.1f * s, y + 0.15f * s); path.lineTo(x + 1.1f * s, y + 0.9f * s); }
        else if (aff == 'n') path.addRect(x - 0.95f * s, y - 0.95f * s, x + 0.95f * s, y + 0.95f * s, Path.Direction.CW);
        else if (aff == 'u') for (int l = 0; l < 4; l++) {
            float cx = x + 0.56f * s * (float) Math.cos(l * Math.PI / 2), cy = y + 0.56f * s * (float) Math.sin(l * Math.PI / 2);
            path.addArc(new RectF(cx - 0.56f * s, cy - 0.56f * s, cx + 0.56f * s, cy + 0.56f * s), l * 90 - 90, 180);
        } else path.addCircle(x, y, (aff == 'a' ? 1.0f : 0.8f) * s, Path.Direction.CW);
        p.setStyle(Paint.Style.FILL);
        p.setColor((col & 0xFFFFFF) | 0x50000000);
        cv.drawPath(path, p);
        stroke(0xE0000000, 4.2f * dp);
        cv.drawPath(path, p);
        stroke(col, 2.2f * dp);
        cv.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);
        if (aff == 'p') cv.drawCircle(x, y, 2.5f * dp, p);
        if (aff == 'a') { p.setTextSize(15 * dp); p.setTextAlign(Paint.Align.CENTER); cv.drawText("!", x, y + 5 * dp, p); }
    }
}

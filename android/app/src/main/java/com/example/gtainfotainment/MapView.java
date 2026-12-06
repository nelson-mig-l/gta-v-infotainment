package com.example.gtainfotainment;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.text.Html;
import android.text.method.LinkMovementMethod;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.util.LruCache;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Live GTA V navigation view.
 *
 * <p>Renders the gtaDb.org map tiles shipped in {@code assets/map/} around {@code (worldX, worldY)},
 * rotating heading-up. Tiles are named {@code <layer>/<zoom>/<zoom>,<y>,<x>.jpg}, are 256x256 px, and
 * cover the world rectangle {@code -16384..16384} on both axes north-up, at 1 px/m on zoom 5.
 * The tileset is chosen with {@link #cycleLayer()}; a dark automotive radar grid is drawn underneath
 * while tiles decode, and stays visible outside the shipped area.
 */
public final class MapView extends View {
    private static final String TAG = "GtaInfotainment";
    /** Tilesets shipped in {@code assets/map}, in the order the layer button cycles through them. */
    private static final String[] LAYERS = {"hybrid", "roadmap", "radar", "satellite", "terrain"};

    private static final int TILE_PX = 256;
    /** Tiles span {@code -WORLD_HALF..WORLD_HALF} in GTA V world units on both axes. */
    private static final float WORLD_HALF = 16384f;
    private static final float DEFAULT_SPAN_UNITS = 1400f;
    /**
     * Bitmap budget for loaded tiles. A turned viewport at the low zooms shows 70-120 tiles at
     * once, so a small count-based cache evicts tiles that are still on screen and they get
     * decoded again every frame (visible flicker); this holds ~192 256x256 tiles.
     */
    private static final int TILE_CACHE_BYTES = 48 * 1024 * 1024;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint northBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path arrowPath = new Path();
    private final Path clipPath = new Path();
    private final Path pinTailPath = new Path();
    private final RectF bounds = new RectF();
    private final Rect tileSrc = new Rect(0, 0, TILE_PX, TILE_PX);
    private final RectF tileDst = new RectF();

    private final LruCache<String, Bitmap> tileCache = new LruCache<String, Bitmap>(TILE_CACHE_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final Set<String> pendingTiles = new HashSet<>();
    private final Set<String> missingTiles = new HashSet<>();

    /** POI overlay (category 462) loaded from {@code assets/map/poi-462.json}. */
    private static final class Poi {
        final int id;
        final float x;
        final float y;
        final String title;
        final String description;
        Poi(int id, float x, float y, String title, String description) {
            this.id = id;
            this.x = x;
            this.y = y;
            this.title = title;
            this.description = description;
        }
    }
    private final LruCache<String, List<Poi>> poiTileCache = new LruCache<String, List<Poi>>(256) {
        @Override
        protected int sizeOf(String key, List<Poi> value) {
            return 1;
        }
    };
    private final Set<String> pendingPoiTiles = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<String> missingPoiTiles = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ExecutorService poiTileLoader = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "GtaMapPoiTiles");
        thread.setDaemon(true);
        return thread;
    });

    private Poi pressedPoi = null;

    /** Callback invoked when the user asks to navigate to a POI. */
    public interface OnPoiNavigateListener {
        void onNavigate(float x, float y, String title);
    }

    private OnPoiNavigateListener onPoiNavigateListener;

    public void setOnPoiNavigateListener(OnPoiNavigateListener listener) {
        this.onPoiNavigateListener = listener;
    }

    private final Map<Integer, Integer> poiCategory = new HashMap<>();
    /** category id -> category group name, loaded from {@code assets/map/categories.csv}. */
    private final Map<Integer, String> categoryGroup = new HashMap<>();
    private Set<Integer> enabledCategories = null;
    private final Paint pinPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pinStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint iconBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint routePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private volatile List<float[]> routePoints = new ArrayList<>();
    private final Map<String, String> poiIconFile = new ConcurrentHashMap<>();
    private final Map<String, Bitmap> poiIcons = new ConcurrentHashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService tileLoader = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "GtaMapTiles");
        thread.setDaemon(true);
        return thread;
    });

    private String layer = LAYERS[0];

    private float density;
    private float worldX = 0f;
    private float worldY = 0f;
    private float heading = 0f;
    private float zoom = 1f;

    public MapView(Context context) {
        super(context);
        init(context);
    }

    public MapView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public MapView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        density = context.getResources().getDisplayMetrics().density;

        pinPaint.setColor(0xFFFF3B30);
        pinStrokePaint.setStrokeWidth(Math.max(1f, 1.5f * density));

        // Load POI -> category mapping off the UI thread.
        new Thread(() -> {
            Map<Integer, Integer> loaded = new HashMap<>();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    context.getAssets().open("map/poi-categories.csv"), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                boolean first = true;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    if (first) {
                        first = false;
                        if (trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("poi_id,")) continue;
                    }
                    String[] fields = trimmed.split(",", -1);
                    if (fields.length < 2) continue;
                    try {
                        loaded.put(Integer.parseInt(fields[0].trim()), Integer.parseInt(fields[1].trim()));
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (java.io.IOException ignored) {
            }
            mainHandler.post(() -> {
                poiCategory.clear();
                poiCategory.putAll(loaded);
                invalidate();
            });
        }, "GtaMapPoiCategories").start();

        // Load category -> group mapping for per-group pin coloring.
        new Thread(() -> {
            Map<Integer, String> loaded = new HashMap<>();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    context.getAssets().open("map/categories.csv"), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                boolean first = true;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    if (first) {
                        first = false;
                        if (trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("category_id,")) continue;
                    }
                    String[] fields = trimmed.split(",", -1);
                    if (fields.length < 2) continue;
                    try {
                        int id = Integer.parseInt(fields[0].trim());
                        String group = fields[1].trim();
                        loaded.put(id, group);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (java.io.IOException ignored) {
            }
            mainHandler.post(() -> {
                categoryGroup.clear();
                categoryGroup.putAll(loaded);
                invalidate();
            });
        }, "GtaMapPoiGroups").start();

        // Load POI icon mapping (title -> icon file) and the icon bitmaps.
        new Thread(() -> {
            Map<String, String> loadedMap = new HashMap<>();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    context.getAssets().open("map/poi-icons.csv"), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                boolean first = true;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    if (first) {
                        first = false;
                        if (trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("title,")) continue;
                    }
                    String[] fields = trimmed.split(",", -1);
                    if (fields.length < 2) continue;
                    String title = fields[0].trim();
                    String icon = fields[1].trim();
                    if (!title.isEmpty() && !icon.isEmpty()) {
                        loadedMap.put(title.toLowerCase(java.util.Locale.ROOT), icon);
                    }
                }
            } catch (java.io.IOException ignored) {
            }

            Map<String, Bitmap> loadedIcons = new HashMap<>();
            for (String iconFile : new java.util.HashSet<>(loadedMap.values())) {
                try (java.io.InputStream in = context.getAssets().open("map/icons/" + iconFile)) {
                    Bitmap bmp = BitmapFactory.decodeStream(in);
                    if (bmp != null) {
                        int maxDim = 128;
                        float s = Math.min(1f, Math.min((float) maxDim / bmp.getWidth(), (float) maxDim / bmp.getHeight()));
                        int w = Math.max(1, Math.round(bmp.getWidth() * s));
                        int h = Math.max(1, Math.round(bmp.getHeight() * s));
                        Bitmap scaled = (w == bmp.getWidth() && h == bmp.getHeight())
                                ? bmp : Bitmap.createScaledBitmap(bmp, w, h, true);
                        if (scaled != bmp) bmp.recycle();
                        loadedIcons.put(iconFile, scaled);
                    }
                } catch (java.io.IOException ignored) {
                }
            }

            mainHandler.post(() -> {
                poiIconFile.clear();
                poiIconFile.putAll(loadedMap);
                poiIcons.clear();
                poiIcons.putAll(loadedIcons);
                invalidate();
            });
        }, "GtaMapPoiIcons").start();

        bgPaint.setColor(0xFF0D131A);
        bgPaint.setStyle(Paint.Style.FILL);

        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(Math.max(1f, density));
        gridPaint.setColor(0xFF1F2A36);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(Math.max(1f, 1.5f * density));
        ringPaint.setColor(0xFF2B3E50);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, 2f * density));
        borderPaint.setColor(0xFF2F4256);

        arrowPaint.setStyle(Paint.Style.FILL);
        arrowPaint.setColor(0x80FFFFFF);

        arrowBorderPaint.setStyle(Paint.Style.STROKE);
        arrowBorderPaint.setColor(0xFF000000);
        arrowBorderPaint.setStrokeWidth(Math.max(1f, 2f * density));

        pinPaint.setStyle(Paint.Style.FILL);
        pinPaint.setColor(0xFFFF3B30);
        pinStrokePaint.setStyle(Paint.Style.STROKE);
        pinStrokePaint.setColor(0xFFFFFFFF);
        pinStrokePaint.setStrokeWidth(Math.max(1f, 1.5f * density));

        textPaint.setColor(0xFFB8C7D9);
        textPaint.setTextSize(12f * density);
        textPaint.setAntiAlias(true);
        northBgPaint.setColor(0xFF000000);
        northBgPaint.setStyle(Paint.Style.FILL);

        routePaint.setStyle(Paint.Style.STROKE);
        routePaint.setColor(0xFFE040FB);
        routePaint.setStrokeWidth(Math.max(4f, 8f * density));
        routePaint.setStrokeCap(Paint.Cap.ROUND);
        routePaint.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setTelemetry(float worldX, float worldY, float heading) {
        setTelemetry(worldX, worldY, heading, null);
    }

    public void setTelemetry(float worldX, float worldY, float heading, List<float[]> route) {
        this.worldX = worldX;
        this.worldY = worldY;
        this.heading = heading;
        this.routePoints = (route == null) ? new ArrayList<>() : new ArrayList<>(route);
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressedPoi = findPoiAt(event.getX(), event.getY());
                return pressedPoi != null;
            case MotionEvent.ACTION_UP:
                if (pressedPoi != null) {
                    Poi hit = findPoiAt(event.getX(), event.getY());
                    if (hit == pressedPoi) {
                        showPoiPopup(pressedPoi);
                    }
                }
                pressedPoi = null;
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressedPoi = null;
                break;
            default:
                break;
        }
        return super.onTouchEvent(event);
    }

    private Poi findPoiAt(float touchX, float touchY) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return null;
        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float minDim = Math.min(w, h);
        float spanUnits = DEFAULT_SPAN_UNITS / zoom;
        float pxPerUnit = minDim / spanUnits;
        double hRad = Math.toRadians(heading);
        float cosH = (float) Math.cos(hRad);
        float sinH = (float) Math.sin(hRad);
        float threshold = 36f * density;
        float bestDist = threshold;
        Poi best = null;

        int poiZ = Math.max(3, Math.min(5, tileZoomFor(pxPerUnit)));
        float tileUnits = TILE_PX * unitsPerTilePixel(poiZ);
        int tilesPerAxis = 1 << (poiZ + 2);
        float halfViewUnits = (float) Math.hypot(w, h) * 0.5f / pxPerUnit;
        int firstX = Math.max(0, tileIndexX(worldX - halfViewUnits, tileUnits) - 1);
        int lastX = Math.min(tilesPerAxis - 1, tileIndexX(worldX + halfViewUnits, tileUnits) + 1);
        int firstY = Math.max(0, tileIndexY(worldY + halfViewUnits, tileUnits) - 1);
        int lastY = Math.min(tilesPerAxis - 1, tileIndexY(worldY - halfViewUnits, tileUnits) + 1);

        for (int ty = firstY; ty <= lastY; ty++) {
            for (int tx = firstX; tx <= lastX; tx++) {
                String key = poiZ + "," + ty + "," + tx;
                List<Poi> tilePois = poiTileCache.get(key);
                if (tilePois == null) {
                    continue;
                }
                for (Poi poi : tilePois) {
                    if (!isPoiEnabled(poi)) continue;
                    float sx = (poi.x - worldX) * pxPerUnit;
                    float sy = -(poi.y - worldY) * pxPerUnit;
                    // screen position after heading rotation
                    float screenX = cx + (sx * cosH - sy * sinH);
                    float screenY = cy + (sx * sinH + sy * cosH);
                    float dx = screenX - touchX;
                    float dy = screenY - touchY;
                    float dist = (float) Math.hypot(dx, dy);
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = poi;
                    }
                }
            }
        }
        return best;
    }

    private void showPoiPopup(Poi poi) {
        String title = (poi.title == null || poi.title.trim().isEmpty()) ? "POI" : poi.title;
        String desc = (poi.description == null || poi.description.trim().isEmpty())
                ? "No description" : poi.description;

        TextView textView = new TextView(getContext());
        int pad = Math.round(12f * density);
        textView.setPadding(pad, pad, pad, pad);
        textView.setText(Html.fromHtml(markdownToHtml(desc), Html.FROM_HTML_MODE_LEGACY));
        textView.setMovementMethod(LinkMovementMethod.getInstance());

        ScrollView scroll = new ScrollView(getContext());
        scroll.addView(textView);

        new AlertDialog.Builder(getContext())
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("OK", null)
                .setNeutralButton("Navigate", (dialog, which) -> {
                    if (onPoiNavigateListener != null) {
                        onPoiNavigateListener.onNavigate(poi.x, poi.y, title);
                    }
                })
                .show();
    }

    /** Converts a small subset of Markdown (bold, italic, links, lists, headings) to HTML. */
    private static String markdownToHtml(String md) {
        if (md == null) return "";
        md = md.replace("\r\n", "\n").replace("\r", "\n");
        // Escape HTML special characters first.
        md = md.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        String[] lines = md.split("\n", -1);
        StringBuilder html = new StringBuilder();
        boolean inList = false;
        boolean inParagraph = false;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                if (inList) { html.append("</ul>"); inList = false; }
                if (inParagraph) { html.append("</p>"); inParagraph = false; }
                html.append("<br>");
                continue;
            }
            if (line.startsWith("#")) {
                if (inList) { html.append("</ul>"); inList = false; }
                if (inParagraph) { html.append("</p>"); inParagraph = false; }
                String text = line.replaceFirst("^#{1,6}\\s*", "");
                html.append("<p><b>").append(inlineMarkdown(text)).append("</b></p>");
                continue;
            }
            if (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("+ ")) {
                if (inParagraph) { html.append("</p>"); inParagraph = false; }
                if (!inList) { html.append("<ul>"); inList = true; }
                html.append("<li>").append(inlineMarkdown(line.substring(2))).append("</li>");
                continue;
            }
            if (line.matches("^\\d+\\.\\s.*")) {
                if (inParagraph) { html.append("</p>"); inParagraph = false; }
                if (!inList) { html.append("<ul>"); inList = true; }
                html.append("<li>").append(inlineMarkdown(line.replaceFirst("^\\d+\\.\\s*", ""))).append("</li>");
                continue;
            }
            if (!inParagraph) {
                if (inList) {
                    // Close whichever list type was opened.
                    html.append("</ul>");
                    inList = false;
                }
                html.append("<p>");
                inParagraph = true;
            } else {
                html.append("<br>");
            }
            html.append(inlineMarkdown(line));
        }
        if (inList) html.append("</ul>");
        if (inParagraph) html.append("</p>");
        return html.toString();
    }

    private static String inlineMarkdown(String text) {
        // Images -> link.
        text = text.replaceAll("!\\[([^\\]]*)\\]\\(([^)]+)\\)", "<a href=\"$2\">[image: $1]</a>");
        // Links.
        text = text.replaceAll("\\[([^\\]]+)\\]\\(([^)]+)\\)", "<a href=\"$2\">$1</a>");
        // Bold.
        text = text.replaceAll("\\*\\*(.+?)\\*\\*", "<b>$1</b>");
        text = text.replaceAll("__(.+?)__", "<b>$1</b>");
        // Italic.
        text = text.replaceAll("(?<!\\*)\\*(?!\\*)(.+?)(?<!\\*)\\*(?!\\*)", "<i>$1</i>");
        text = text.replaceAll("(?<!_)_(?!_)(.+?)(?<!_)_(?!_)", "<i>$1</i>");
        // Inline code.
        text = text.replaceAll("`([^`]+)`", "<tt>$1</tt>");
        return text;
    }

    /** Draws the active GPS route polyline in world space, rotated with the map. */
    private void drawRoute(Canvas canvas, float pxPerUnit) {
        List<float[]> pts = routePoints;
        if (pts == null || pts.size() < 2) return;
        Path path = new Path();
        boolean first = true;
        for (float[] point : pts) {
            if (point == null || point.length < 2) continue;
            float sx = (point[0] - worldX) * pxPerUnit;
            float sy = -(point[1] - worldY) * pxPerUnit;
            if (first) {
                path.moveTo(sx, sy);
                first = false;
            } else {
                path.lineTo(sx, sy);
            }
        }
        if (!first) {
            canvas.drawPath(path, routePaint);
        }
    }

    /** Switches to another shipped tileset, dropping tiles cached for the previous one. */
    public void setLayer(String name) {
        for (String candidate : LAYERS) {
            if (!candidate.equals(name) || candidate.equals(layer)) {
                continue;
            }
            layer = candidate;
            tileCache.evictAll();
            pendingTiles.clear();
            missingTiles.clear();
            invalidate();
            return;
        }
    }

    /** Advances to the next tileset and returns its name. */
    public String cycleLayer() {
        int next = 0;
        for (int i = 0; i < LAYERS.length; i++) {
            if (LAYERS[i].equals(layer)) {
                next = (i + 1) % LAYERS.length;
                break;
            }
        }
        setLayer(LAYERS[next]);
        return layer;
    }

    public String getLayer() {
        return layer;
    }

    public void setEnabledCategories(Set<Integer> categories) {
        enabledCategories = (categories == null) ? null : new HashSet<>(categories);
        invalidate();
    }

    private boolean isPoiEnabled(Poi poi) {
        if (enabledCategories == null) return true;
        Integer category = poiCategory.get(poi.id);
        if (category == null) return true;
        return enabledCategories.contains(category);
    }

    /** Distinct color for each POI category group. */
    private static int colorForGroup(String group) {
        if (group == null) return 0xFFFF3B30;
        switch (group) {
            case "Locations": return 0xFF4FC3F7;
            case "Activities": return 0xFF81C784;
            case "Missions": return 0xFFFFB74D;
            case "Collectibles": return 0xFFCE93D8;
            case "Items": return 0xFFFFF176;
            case "Other": return 0xFF90A4AE;
            case "Online": return 0xFFF48FB1;
            default: return 0xFFFF3B30;
        }
    }

    public void zoomIn() {
        zoom = Math.min(4.0f, zoom * 1.25f);
        invalidate();
    }

    public void zoomOut() {
        zoom = Math.max(0.35f, zoom / 1.25f);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float minDim = Math.min(w, h);
        float spanUnits = DEFAULT_SPAN_UNITS / zoom;
        float pxPerUnit = minDim / spanUnits;

        float radius = 12f * density;
        bounds.set(0f, 0f, w, h);
        canvas.save();
        clipPath.reset();
        clipPath.addRoundRect(bounds, radius, radius, Path.Direction.CW);
        canvas.clipPath(clipPath);
        canvas.drawRect(bounds, bgPaint);

        // Heading-up rotation: GTA V heading increases counter-clockwise from North (+Y).
        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(heading);

        drawTiles(canvas, w, h, pxPerUnit);
        drawPois(canvas, pxPerUnit);
        drawRoute(canvas, pxPerUnit);

        float ringR = minDim * 0.38f;
        canvas.drawCircle(0f, 0f, ringR, ringPaint);
        canvas.drawCircle(0f, 0f, ringR * 0.5f, ringPaint);
        float northY = -ringR - 6f * density;
        float northR = 12f * density;
        canvas.drawCircle(0f, northY, northR, northBgPaint);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(0xFFFFFFFF);
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        textPaint.setTextSize(12f * density);
        Paint.FontMetrics northFm = textPaint.getFontMetrics();
        canvas.drawText("N", 0f, northY - (northFm.ascent + northFm.descent) / 2f, textPaint);
        // Restore text paint for coordinate readout.
        textPaint.setColor(0xFFB8C7D9);
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(12f * density);

        canvas.restore();

        // (icon border paint configured lazily in draw)

        // Fixed player navigation arrow pointing up (heading-up).
        float arrowSize = Math.max(12f * density, minDim * 0.065f) * 0.67f;
        float halfLength = arrowSize * 0.89f; // half of the arrow's vertical extent
        arrowPath.reset();
        arrowPath.moveTo(cx, cy - arrowSize + halfLength);
        arrowPath.lineTo(cx + arrowSize * 0.72f, cy + arrowSize * 0.78f + halfLength);
        arrowPath.lineTo(cx, cy + arrowSize * 0.38f + halfLength);
        arrowPath.lineTo(cx - arrowSize * 0.72f, cy + arrowSize * 0.78f + halfLength);
        arrowPath.close();
        canvas.drawPath(arrowPath, arrowPaint);
        canvas.drawPath(arrowPath, arrowBorderPaint);

        // Coordinate readout.
        textPaint.setTextAlign(Paint.Align.LEFT);
        String coords = String.format(
                Locale.US,
                "X %.0f  Y %.0f  HDG %.0f°",
                worldX, worldY, ((heading % 360f) + 360f) % 360f);
        canvas.drawText(coords, 12f * density, h - 12f * density, textPaint);

        canvas.restore();

        float halfStroke = borderPaint.getStrokeWidth() * 0.5f;
        bounds.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke);
        canvas.drawRoundRect(bounds, radius, radius, borderPaint);
    }

    /** Draws POI pins from spatially loaded tiles, rotated with the map. */
    private void drawPois(Canvas canvas, float pxPerUnit) {
        int poiZ = Math.max(3, Math.min(5, tileZoomFor(pxPerUnit)));
        float tileUnits = TILE_PX * unitsPerTilePixel(poiZ);
        int tilesPerAxis = 1 << (poiZ + 2);
        float halfViewUnits = (float) Math.hypot(getWidth(), getHeight()) * 0.5f / pxPerUnit;
        int firstX = Math.max(0, tileIndexX(worldX - halfViewUnits, tileUnits));
        int lastX = Math.min(tilesPerAxis - 1, tileIndexX(worldX + halfViewUnits, tileUnits));
        int firstY = Math.max(0, tileIndexY(worldY + halfViewUnits, tileUnits));
        int lastY = Math.min(tilesPerAxis - 1, tileIndexY(worldY - halfViewUnits, tileUnits));

        // Expand by one tile so edge pins remain visible and tappable.
        firstX = Math.max(0, firstX - 1);
        lastX = Math.min(tilesPerAxis - 1, lastX + 1);
        firstY = Math.max(0, firstY - 1);
        lastY = Math.min(tilesPerAxis - 1, lastY + 1);

        float reach = (float) Math.hypot(getWidth(), getHeight()) * 0.5f;
        float sizeOnScreen = tileUnits * pxPerUnit;
        float halfTile = sizeOnScreen * 0.5f;
        float maxCenterDist = reach + halfTile * 1.4143f;
        float maxCenterDistSq = maxCenterDist * maxCenterDist;

        float pinR = Math.max(4f * density, 6f * density);
        for (int ty = firstY; ty <= lastY; ty++) {
            for (int tx = firstX; tx <= lastX; tx++) {
                float left = (-WORLD_HALF + tx * tileUnits - worldX) * pxPerUnit;
                float top = (worldY - (WORLD_HALF - ty * tileUnits)) * pxPerUnit;
                float centerX = left + halfTile;
                float centerY = top + halfTile;
                if (centerX * centerX + centerY * centerY > maxCenterDistSq) {
                    continue;
                }
                List<Poi> tilePois = poiTileFor(poiZ, tx, ty);
                if (tilePois == null) {
                    continue;
                }
                for (Poi poi : tilePois) {
                    if (!isPoiEnabled(poi)) continue;
                    float sx = (poi.x - worldX) * pxPerUnit;
                    float sy = -(poi.y - worldY) * pxPerUnit;
                    if (Math.abs(sx) > reach + pinR * 2f || Math.abs(sy) > reach + pinR * 2f) {
                        continue;
                    }
                    // Color each pin by its category group.
                    Integer categoryId = poiCategory.get(poi.id);
                    String group = (categoryId == null) ? null : categoryGroup.get(categoryId);
                    String iconFile = (poi.title == null) ? null
                            : poiIconFile.get(poi.title.trim().toLowerCase(java.util.Locale.ROOT));
                    Bitmap icon = (iconFile == null) ? null : poiIcons.get(iconFile);
                    if (icon != null) {
                        float iconSize = pinR * 6.0f;
                        float iconCenterX = sx;
                        float iconCenterY = sy - iconSize * 0.5f - pinR * 0.2f;
                        float bmpW = icon.getWidth();
                        float bmpH = icon.getHeight();
                        float scale = Math.min(iconSize / bmpW, iconSize / bmpH);
                        float drawW = bmpW * scale;
                        float drawH = bmpH * scale;
                        canvas.save();
                        canvas.translate(iconCenterX, iconCenterY);
                        canvas.rotate(-heading);
                        RectF dst = new RectF(-drawW * 0.5f, -drawH * 0.5f,
                                drawW * 0.5f, drawH * 0.5f);
                        float pad = 2f * density;
                        RectF border = new RectF(dst.left - pad, dst.top - pad,
                                dst.right + pad, dst.bottom + pad);
                        iconBorderPaint.setStyle(Paint.Style.STROKE);
                        iconBorderPaint.setStrokeWidth(Math.max(1.5f, 2f * density));
                        iconBorderPaint.setColor(colorForGroup(group));
                        canvas.drawRoundRect(border, 4f * density, 4f * density, iconBorderPaint);
                        canvas.drawBitmap(icon, null, dst, iconPaint);
                        canvas.restore();
                    } else {
                        pinPaint.setColor(colorForGroup(group));
                        canvas.drawCircle(sx, sy - pinR * 0.6f, pinR, pinPaint);
                        canvas.drawCircle(sx, sy - pinR * 0.6f, pinR, pinStrokePaint);
                        pinTailPath.reset();
                        pinTailPath.moveTo(sx - pinR * 0.55f, sy - pinR * 0.3f);
                        pinTailPath.lineTo(sx + pinR * 0.55f, sy - pinR * 0.3f);
                        pinTailPath.lineTo(sx, sy + pinR * 0.9f);
                        pinTailPath.close();
                        canvas.drawPath(pinTailPath, pinPaint);
                    }
                }
            }
        }
    }

    /** Returns a cached POI tile, or schedules it for loading. */
    private List<Poi> poiTileFor(int z, int tx, int ty) {
        String key = z + "," + ty + "," + tx;
        List<Poi> cached = poiTileCache.get(key);
        if (cached != null) {
            return cached;
        }
        if (missingPoiTiles.contains(key) || pendingPoiTiles.contains(key)) {
            return null;
        }
        pendingPoiTiles.add(key);
        poiTileLoader.execute(() -> {
            List<Poi> loaded = decodePoiTile(z, tx, ty);
            mainHandler.post(() -> {
                pendingPoiTiles.remove(key);
                if (loaded != null) {
                    poiTileCache.put(key, loaded);
                } else {
                    missingPoiTiles.add(key);
                }
                invalidate();
            });
        });
        return null;
    }

    /** Decodes one POI tile from assets. */
    private List<Poi> decodePoiTile(int z, int tx, int ty) {
        String key = z + "," + ty + "," + tx;
        String assetPath = "map/poi/" + z + "/" + key + ".json";
        try (InputStream in = getContext().getAssets().open(assetPath)) {
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                sb.append(new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8));
            }
            JSONArray arr = new JSONArray(sb.toString());
            List<Poi> result = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                int id = o.optInt("poi_id", 0);
                float x = (float) o.optDouble("x", 0.0);
                float y = (float) o.optDouble("y", 0.0);
                String title = o.optString("title", "");
                String description = o.optString("description", "");
                result.add(new Poi(id, x, y, title, description));
            }
            return result;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    /** Draws every cached tile covering the viewport on top of a radar grid base, queueing the rest. */
    private void drawTiles(Canvas canvas, int w, int h, float pxPerUnit) {
        drawRadarGrid(canvas, w, h, pxPerUnit);
        int z = tileZoomFor(pxPerUnit);
        float tileUnits = TILE_PX * unitsPerTilePixel(z);
        // Half of the viewport diagonal in world units, so rotated corners stay covered.
        float halfViewUnits = (float) Math.hypot(w, h) * 0.5f / pxPerUnit;

        int tilesPerAxis = 1 << (z + 2);
        int firstX = Math.max(0, tileIndexX(worldX - halfViewUnits, tileUnits));
        int lastX = Math.min(tilesPerAxis - 1, tileIndexX(worldX + halfViewUnits, tileUnits));
        int firstY = Math.max(0, tileIndexY(worldY + halfViewUnits, tileUnits));
        int lastY = Math.min(tilesPerAxis - 1, tileIndexY(worldY - halfViewUnits, tileUnits));

        // The canvas is translated to the view centre, so these bounds are centre-relative. A
        // rotated viewport needs the half diagonal, not the half width/height, or the corners are
        // never drawn (and, because queuing happens here, never loaded either).
        float reach = (float) Math.hypot(w, h) * 0.5f;
        float sizeOnScreen = tileUnits * pxPerUnit;
        // Cull by tile centre against the viewport circle: the square viewport only shows tiles
        // within half its diagonal of the player, so corner tiles need not be loaded at all.
        float halfTile = sizeOnScreen * 0.5f;
        float maxCenterDist = reach + halfTile * 1.4143f;
        float maxCenterDistSq = maxCenterDist * maxCenterDist;
        for (int ty = firstY; ty <= lastY; ty++) {
            for (int tx = firstX; tx <= lastX; tx++) {
                float left = (-WORLD_HALF + tx * tileUnits - worldX) * pxPerUnit;
                float top = (worldY - (WORLD_HALF - ty * tileUnits)) * pxPerUnit;
                float centerX = left + halfTile;
                float centerY = top + halfTile;
                if (centerX * centerX + centerY * centerY > maxCenterDistSq) {
                    continue;
                }
                Bitmap tile = tileFor(z, tx, ty);
                if (tile == null) {
                    continue;
                }
                tileDst.set(left, top, left + sizeOnScreen, top + sizeOnScreen);
                canvas.drawBitmap(tile, tileSrc, tileDst, mapPaint);
            }
        }
    }

    /** Tile zoom whose native resolution is the closest one at or above {@code pxPerUnit}. */
    private int tileZoomFor(float pxPerUnit) {
        int maxZoom = maxTileZoom();
        int z = 0;
        while (z < maxZoom && nativePixelsPerUnit(z) < pxPerUnit) {
            z++;
        }
        return z;
    }

    /** Deepest zoom shipped for the current layer: gtaDb has 0-5 for hybrid/roadmap, 0-6 otherwise. */
    private int maxTileZoom() {
        return layer.equals("hybrid") || layer.equals("roadmap") ? 5 : 6;
    }

    /** Screen pixels per world unit of the tile images themselves: 2^(z-5), i.e. 1 px/m on zoom 5. */
    private static float nativePixelsPerUnit(int z) {
        return (float) Math.pow(2, z - 5);
    }

    /** World units covered by one tile pixel: 2^(5-z). */
    private static float unitsPerTilePixel(int z) {
        return (float) Math.pow(2, 5 - z);
    }

    private static int tileIndexX(float x, float tileUnits) {
        return (int) Math.floor((x + WORLD_HALF) / tileUnits);
    }

    private static int tileIndexY(float y, float tileUnits) {
        return (int) Math.floor((WORLD_HALF - y) / tileUnits);
    }

    /** Bitmap for one tile, or null while it decodes or when that tile was not shipped. */
    private Bitmap tileFor(int z, int tx, int ty) {
        String key = z + "," + ty + "," + tx;
        Bitmap cached = tileCache.get(key);
        if (cached != null) {
            return cached;
        }
        if (missingTiles.contains(key) || pendingTiles.contains(key)) {
            return null;
        }
        pendingTiles.add(key);
        String assetPath = "map/" + layer + "/" + z + "/" + key + ".jpg";
        tileLoader.execute(() -> {
            Bitmap bitmap = decodeTile(assetPath);
            mainHandler.post(() -> {
                pendingTiles.remove(key);
                if (bitmap != null) {
                    tileCache.put(key, bitmap);
                } else {
                    missingTiles.add(key);
                }
                invalidate();
            });
        });
        return null;
    }

    private Bitmap decodeTile(String assetPath) {
        try (InputStream in = getContext().getAssets().open(assetPath)) {
            Bitmap bitmap = BitmapFactory.decodeStream(in);
            if (bitmap != null) {
                return bitmap;
            }
        } catch (IOException ignored) {
            // tile outside the shipped area
        }
        Log.w(TAG, "Missing map tile " + assetPath);
        return null;
    }

    private void drawRadarGrid(Canvas canvas, int w, int h, float pxPerUnit) {
        float stepUnits = 250f;
        float maxR = (float) Math.hypot(w, h);
        float startX = (float) Math.floor((worldX - maxR / pxPerUnit) / stepUnits) * stepUnits;
        float endX = worldX + maxR / pxPerUnit;
        for (float gx = startX; gx <= endX; gx += stepUnits) {
            float sx = (gx - worldX) * pxPerUnit;
            canvas.drawLine(sx, -maxR, sx, maxR, gridPaint);
        }
        float startY = (float) Math.floor((worldY - maxR / pxPerUnit) / stepUnits) * stepUnits;
        float endY = worldY + maxR / pxPerUnit;
        for (float gy = startY; gy <= endY; gy += stepUnits) {
            float sy = -(gy - worldY) * pxPerUnit;
            canvas.drawLine(-maxR, sy, maxR, sy, gridPaint);
        }
    }
}

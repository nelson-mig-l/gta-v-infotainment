package com.example.gtainfotainment;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ScrollView;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Native-UI Android infotainment screen for GTA V.
 *
 * <p>Connects to {@code 127.0.0.1:7878} over {@code adb reverse}, renders live telemetry into
 * {@link MapView} and status labels, and sends {@code set_radio} and {@code open_phone} commands
 * when a station or the phone button is tapped.
 */
public final class MainActivity extends Activity {
    private static final String TAG = "GtaInfotainment";
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 7888;
    private static final int MAX_FRAME = 1_000_000;
    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final int RETRY_DELAY_MS = 1000;

    private static final int IDLE_BG = 0xFF1A232E;
    private static final int IDLE_BORDER = 0xFF2E3E50;
    private static final int ACTIVE_BG = 0xFF0D47A1;
    private static final int ACTIVE_BORDER = 0xFF00E5FF;

    /** CSV shipped in the APK assets: {@code id,name,icon} per radio station. */
    private static final String STATIONS_CSV = "radio/radioStations.csv";
    /** Side of one station tile in the picker row, in dp. */
    private static final int STATION_TILE_DP = 96;

    /** Phone theme each protagonist carries in GTA V. */
    private static final class PhoneTheme {
        final String character;
        final int iconRes;
        final String label;

        PhoneTheme(String character, int iconRes, String label) {
            this.character = character;
            this.iconRes = iconRes;
            this.label = label;
        }
    }

    private static final PhoneTheme[] PHONE_THEMES = {
            new PhoneTheme("franklin", R.drawable.bittersweet_logo, "Bittersweet"),
            new PhoneTheme("michael", R.drawable.fruit_gtav_logo, "iFruit"),
            new PhoneTheme("trevor", R.drawable.facade_logo, "Facade"),
    };

    /** One radio station button: its GTA name, display label, and logo (0 when it has none). */
    private static final class Station {
        final String id;
        final String label;
        final int iconRes;

        Station(String id, String label, int iconRes) {
            this.id = id;
            this.label = label;
            this.iconRes = iconRes;
        }
    }

    /** One POI category from assets/map/categories.csv. */
    private static final class Category {
        final int id;
        final String group;
        final String name;

        Category(int id, String group, String name) {
            this.id = id;
            this.group = group;
            this.name = name;
        }
    }

    private MapView mapView;
    private TextView tvRadio;
    private TextView tvStatus;
    private ImageView ivRadioIcon;
    private ImageView ivPhoneIcon;
    private View radioChip;
    private View phoneButton;
    private GridLayout phoneGrid;
    private View poiMenu;
    private LinearLayout poiCategoryList;
    private View radioMenu;
    private final List<Station> stations = new ArrayList<>();
    private final List<Category> categories = new ArrayList<>();
    private final Set<Integer> selectedCategories = new HashSet<>();
    private final Map<String, View> stationTiles = new LinkedHashMap<>();
    private final BlockingQueue<byte[]> outgoing = new LinkedBlockingQueue<>();

    private float density;
    private volatile boolean running = false;
    private Thread networkThread;
    private String activeStation = "";
    private String activeCharacter = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        density = getResources().getDisplayMetrics().density;
        mapView = findViewById(R.id.map_view);
        mapView.setOnPoiNavigateListener((x, y, title) -> sendNavigate(x, y));
        tvRadio = findViewById(R.id.tv_radio);
        tvStatus = findViewById(R.id.tv_status);
        ivRadioIcon = findViewById(R.id.iv_radio_icon);
        ivPhoneIcon = findViewById(R.id.iv_phone_icon);
        radioChip = findViewById(R.id.radio_chip);
        phoneButton = findViewById(R.id.phone_button);
        phoneGrid = findViewById(R.id.phone_grid);
        radioMenu = findViewById(R.id.radio_menu);
        poiMenu = findViewById(R.id.poi_menu);
        poiCategoryList = findViewById(R.id.poi_category_list);

        // The chip shows the current station; tapping it swaps in the station picker row.
        radioChip.setOnClickListener(v -> showRadioMenu(true));
        phoneButton.setOnClickListener(v -> {
            sendOpenPhone();
            // Swap the phone button for the 3x4 app grid.
            phoneButton.setVisibility(View.GONE);
            phoneGrid.setVisibility(View.VISIBLE);
        });
        Button poiButton = findViewById(R.id.btn_poi);
        poiButton.setOnClickListener(v -> togglePoiMenu());
        buildPhoneGrid();

        Button zoomIn = findViewById(R.id.btn_zoom_in);
        Button zoomOut = findViewById(R.id.btn_zoom_out);
        zoomIn.setOnClickListener(v -> mapView.zoomIn());
        zoomOut.setOnClickListener(v -> mapView.zoomOut());

        Button mapLayer = findViewById(R.id.btn_map_layer);
        mapLayer.setText(layerLabel());
        mapLayer.setOnClickListener(v -> {
            mapView.cycleLayer();
            mapLayer.setText(layerLabel());
        });

        LinearLayout row = findViewById(R.id.station_row);
        stations.clear();
        stations.addAll(loadStations());

        categories.clear();
        categories.addAll(loadCategories());
        selectedCategories.clear();
        Set<Integer> saved = loadSelectedCategories();
        if (saved == null) {
            Set<Integer> defaults = loadDefaultCategories();
            if (defaults == null) {
                for (Category category : categories) {
                    selectedCategories.add(category.id);
                }
            } else {
                selectedCategories.addAll(defaults);
            }
        } else {
            selectedCategories.addAll(saved);
        }
        buildPoiCategoryList();
        applyPoiCategorySelection();

        for (Station station : stations) {
            FrameLayout cell = new SquareCell(this);
            View tile = createStationTile(station);
            FrameLayout.LayoutParams tileParams = new FrameLayout.LayoutParams(0, 0);
            tileParams.gravity = Gravity.CENTER;
            cell.addView(tile, tileParams);
            cell.setOnClickListener(v -> {
                sendSetRadio(station.id);
                showRadioMenu(false);
            });
            row.addView(cell, stationRowParams());
            stationTiles.put(station.id, tile);
        }

        setRadioDisplay(null, "", "");
    }

    @Override
    public void onBackPressed() {
        if (radioMenu.getVisibility() == View.VISIBLE) {
            showRadioMenu(false);
            return;
        }
        super.onBackPressed();
    }

    /** Shows or hides the station picker; the chip is hidden while the picker is up. */
    private void showRadioMenu(boolean show) {
        radioMenu.setVisibility(show ? View.VISIBLE : View.GONE);
        radioChip.setVisibility(show ? View.GONE : View.VISIBLE);
        if (show) {
            phoneButton.setVisibility(View.GONE);
            phoneGrid.setVisibility(View.GONE);
        } else {
            setPhoneDisplay(activeCharacter);
            phoneGrid.setVisibility(View.GONE);
        }
    }

    /** Distinct color for each POI category group. */
    private static int groupColor(String group) {
        if (group == null) return 0xFFFFFFFF;
        switch (group) {
            case "Locations": return 0xFF4FC3F7;
            case "Activities": return 0xFF81C784;
            case "Missions": return 0xFFFFB74D;
            case "Collectibles": return 0xFFCE93D8;
            case "Items": return 0xFFFFF176;
            case "Other": return 0xFF90A4AE;
            case "Online": return 0xFFF48FB1;
            default: return 0xFFFFFFFF;
        }
    }

    /** Parses {@code assets/map/categories.csv} into categories. */
    private List<Category> loadCategories() {
        List<Category> parsed = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getAssets().open("map/categories.csv"), StandardCharsets.UTF_8))) {
            String line;
            boolean firstLine = true;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                if (firstLine) {
                    firstLine = false;
                    if (trimmed.toLowerCase(Locale.ROOT).startsWith("category_id,")) continue;
                }
                String[] fields = trimmed.split(",", 3);
                if (fields.length < 3) continue;
                try {
                    int id = Integer.parseInt(fields[0].trim());
                    String group = fields[1].trim();
                    String name = fields[2].trim();
                    parsed.add(new Category(id, group, name));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (IOException error) {
            Log.w(TAG, "Could not read categories.csv", error);
        }
        return parsed;
    }

    /** Shows a category picker grouped by category group. */
    private void showPoiCategoryDialog() {
        // Group categories while preserving a stable group order.
        Map<String, List<Category>> grouped = new LinkedHashMap<>();
        for (Category category : categories) {
            grouped.computeIfAbsent(category.group, k -> new ArrayList<>()).add(category);
        }
        for (List<Category> groupCategories : grouped.values()) {
            groupCategories.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        }

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(12f * density);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        Button selectAll = new Button(this);
        selectAll.setText("All");
        selectAll.setOnClickListener(v -> setAllCategoryBoxes(root, true));
        buttonRow.addView(selectAll);
        Button selectNone = new Button(this);
        selectNone.setText("None");
        selectNone.setOnClickListener(v -> setAllCategoryBoxes(root, false));
        buttonRow.addView(selectNone);
        root.addView(buttonRow);

        final List<CheckBox> boxes = new ArrayList<>();
        for (Map.Entry<String, List<Category>> entry : grouped.entrySet()) {
            String group = entry.getKey();
            List<Category> groupCategories = entry.getValue();

            // Group header with select-all checkbox and expand/collapse toggle.
            LinearLayout headerRow = new LinearLayout(this);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            headerRow.setPadding(0, Math.round(6f * density), 0, Math.round(2f * density));

            TextView expandToggle = new TextView(this);
            expandToggle.setText("\u25BE");
            expandToggle.setTextColor(0xFFFFFFFF);
            expandToggle.setTextSize(44f);
            expandToggle.setPadding(0, 0, Math.round(10f * density), 0);
            headerRow.addView(expandToggle);

            CheckBox groupBox = new CheckBox(this);
            boolean allSelected = true;
            for (Category category : groupCategories) {
                if (!selectedCategories.contains(category.id)) {
                    allSelected = false;
                    break;
                }
            }
            groupBox.setChecked(allSelected);
            groupBox.setTextColor(groupColor(group));
            groupBox.setTextSize(15f);
            groupBox.setTypeface(null, android.graphics.Typeface.BOLD);
            headerRow.addView(groupBox);

            TextView groupLabel = new TextView(this);
            groupLabel.setText(group);
            groupLabel.setTextColor(groupColor(group));
            groupLabel.setTextSize(15f);
            groupLabel.setTypeface(null, android.graphics.Typeface.BOLD);
            groupLabel.setPadding(Math.round(4f * density), 0, 0, 0);
            headerRow.addView(groupLabel);
            root.addView(headerRow);

            LinearLayout childContainer = new LinearLayout(this);
            childContainer.setOrientation(LinearLayout.VERTICAL);
            root.addView(childContainer);

            List<CheckBox> childBoxes = new ArrayList<>();
            final boolean[] updating = {false};
            groupBox.setOnCheckedChangeListener((button, isChecked) -> {
                if (updating[0]) return;
                updating[0] = true;
                for (CheckBox child : childBoxes) {
                    child.setChecked(isChecked);
                }
                updating[0] = false;
            });

            expandToggle.setOnClickListener(v -> {
                boolean visible = childContainer.getVisibility() == View.VISIBLE;
                childContainer.setVisibility(visible ? View.GONE : View.VISIBLE);
                expandToggle.setText(visible ? "\u25B8" : "\u25BE");
            });

            for (Category category : groupCategories) {
                CheckBox box = new CheckBox(this);
                box.setText(category.name);
                box.setTextColor(0xFFFFFFFF);
                box.setChecked(selectedCategories.contains(category.id));
                box.setTag(category.id);
                boxes.add(box);
                childBoxes.add(box);

                box.setOnCheckedChangeListener((button, isChecked) -> {
                    if (updating[0]) return;
                    updating[0] = true;
                    boolean all = true;
                    for (CheckBox child : childBoxes) {
                        if (!child.isChecked()) {
                            all = false;
                            break;
                        }
                    }
                    groupBox.setChecked(all);
                    updating[0] = false;
                });

                childContainer.addView(box);
            }
        }
        scroll.addView(root);

        new AlertDialog.Builder(this)
                .setTitle("POI Categories")
                .setView(scroll)
                .setPositiveButton("Apply", (dialog, which) -> {
                    selectedCategories.clear();
                    for (CheckBox box : boxes) {
                        if (box.isChecked()) {
                            selectedCategories.add((Integer) box.getTag());
                        }
                    }
                    applyPoiCategorySelection();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Checks or unchecks every category checkbox in the dialog. */
    private void setAllCategoryBoxes(LinearLayout root, boolean checked) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof CheckBox) {
                ((CheckBox) child).setChecked(checked);
            } else if (child instanceof LinearLayout) {
                setAllCategoryBoxes((LinearLayout) child, checked);
            } else if (child instanceof ScrollView) {
                // no-op
            }
        }
    }

    private void togglePoiMenu() {
        if (poiMenu == null) return;
        boolean show = poiMenu.getVisibility() != View.VISIBLE;
        poiMenu.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show && poiCategoryList.getChildCount() == 0) {
            buildPoiCategoryList();
        }
    }

    private void buildPoiCategoryList() {
        if (poiCategoryList == null) return;
        poiCategoryList.removeAllViews();

        Map<String, List<Category>> grouped = new LinkedHashMap<>();
        for (Category category : categories) {
            grouped.computeIfAbsent(category.group, k -> new ArrayList<>()).add(category);
        }
        for (List<Category> groupCategories : grouped.values()) {
            groupCategories.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        }

        for (Map.Entry<String, List<Category>> entry : grouped.entrySet()) {
            String group = entry.getKey();
            List<Category> groupCategories = entry.getValue();

            LinearLayout headerRow = new LinearLayout(this);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            headerRow.setPadding(0, Math.round(6f * density), 0, Math.round(2f * density));

            TextView expandToggle = new TextView(this);
            expandToggle.setText("\u25BE");
            expandToggle.setTextColor(0xFFFFFFFF);
            expandToggle.setTextSize(44f);
            expandToggle.setPadding(0, 0, Math.round(10f * density), 0);
            headerRow.addView(expandToggle);

            CheckBox groupBox = new CheckBox(this);
            boolean allSelected = true;
            for (Category category : groupCategories) {
                if (!selectedCategories.contains(category.id)) {
                    allSelected = false;
                    break;
                }
            }
            groupBox.setChecked(allSelected);
            groupBox.setTextColor(groupColor(group));
            groupBox.setTextSize(15f);
            groupBox.setTypeface(null, android.graphics.Typeface.BOLD);
            headerRow.addView(groupBox);

            TextView groupLabel = new TextView(this);
            groupLabel.setText(group);
            groupLabel.setTextColor(groupColor(group));
            groupLabel.setTextSize(15f);
            groupLabel.setTypeface(null, android.graphics.Typeface.BOLD);
            groupLabel.setPadding(Math.round(4f * density), 0, 0, 0);
            headerRow.addView(groupLabel);
            poiCategoryList.addView(headerRow);

            LinearLayout childContainer = new LinearLayout(this);
            childContainer.setOrientation(LinearLayout.VERTICAL);
            int childIndent = Math.round(32f * density);
            childContainer.setPadding(childIndent, 0, Math.round(12f * density), 0);
            poiCategoryList.addView(childContainer);

            List<CheckBox> childBoxes = new ArrayList<>();
            final boolean[] updating = {false};
            groupBox.setOnCheckedChangeListener((button, isChecked) -> {
                if (updating[0]) return;
                updating[0] = true;
                for (CheckBox child : childBoxes) {
                    child.setChecked(isChecked);
                }
                updating[0] = false;
                collectSelectedCategories(poiCategoryList);
                applyPoiCategorySelection();
            });

            expandToggle.setOnClickListener(v -> {
                boolean visible = childContainer.getVisibility() == View.VISIBLE;
                childContainer.setVisibility(visible ? View.GONE : View.VISIBLE);
                expandToggle.setText(visible ? "\u25B8" : "\u25BE");
            });

            for (Category category : groupCategories) {
                CheckBox box = new CheckBox(this);
                box.setText(category.name);
                box.setTextColor(0xFFFFFFFF);
                box.setChecked(selectedCategories.contains(category.id));
                box.setTag(category.id);
                box.setPadding(0, Math.round(-2f * density), 0, Math.round(-2f * density));
                box.setMinimumHeight(0);
                childBoxes.add(box);

                box.setOnCheckedChangeListener((button, isChecked) -> {
                    if (updating[0]) return;
                    updating[0] = true;
                    selectedCategories.clear();
                    // Rebuild selected set from all boxes in this panel.
                    collectSelectedCategories(poiCategoryList);
                    boolean all = true;
                    for (CheckBox child : childBoxes) {
                        if (!child.isChecked()) {
                            all = false;
                            break;
                        }
                    }
                    groupBox.setChecked(all);
                    updating[0] = false;
                    applyPoiCategorySelection();
                });

                childContainer.addView(box);
            }
        }
    }

    private void collectSelectedCategories(View root) {
        selectedCategories.clear();
        collectSelectedCategoriesRecursive(root);
    }

    private void collectSelectedCategoriesRecursive(View view) {
        if (view instanceof CheckBox) {
            CheckBox box = (CheckBox) view;
            Object tag = box.getTag();
            if (tag instanceof Integer && box.isChecked()) {
                selectedCategories.add((Integer) tag);
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectSelectedCategoriesRecursive(group.getChildAt(i));
            }
        }
    }

    private void applyPoiCategorySelection() {
        if (selectedCategories.size() == categories.size()) {
            mapView.setEnabledCategories(null);
        } else {
            mapView.setEnabledCategories(new HashSet<>(selectedCategories));
        }
        saveSelectedCategories();
    }

    private static final String PREFS_NAME = "gta_infotainment";
    private static final String KEY_SELECTED_CATEGORIES = "selected_poi_categories";

    /** Persists the current POI category selection. */
    private void saveSelectedCategories() {
        StringBuilder sb = new StringBuilder();
        for (int id : selectedCategories) {
            if (sb.length() > 0) sb.append(',');
            sb.append(id);
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putString(KEY_SELECTED_CATEGORIES, sb.toString())
                .apply();
    }

    /** Loads default POI categories from {@code assets/map/default-categories.txt}, or null when none. */
    private Set<Integer> loadDefaultCategories() {
        Set<Integer> result = new HashSet<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getAssets().open("map/default-categories.txt"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                boolean matched = false;
                try {
                    int id = Integer.parseInt(line);
                    for (Category category : categories) {
                        if (category.id == id) { result.add(id); matched = true; break; }
                    }
                } catch (NumberFormatException ignored) {
                }
                if (matched) continue;
                for (Category category : categories) {
                    if (category.group.equalsIgnoreCase(line)) {
                        result.add(category.id);
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return result.isEmpty() ? null : result;
    }

    /** Loads the persisted POI category selection, or null when none is saved. */
    private Set<Integer> loadSelectedCategories() {
        String raw = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(KEY_SELECTED_CATEGORIES, null);
        if (raw == null || raw.trim().isEmpty()) return null;
        Set<Integer> result = new HashSet<>();
        for (String part : raw.split(",")) {
            try {
                result.add(Integer.parseInt(part.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return result.isEmpty() ? null : result;
    }

    private String layerLabel() {
        return mapView.getLayer().toUpperCase(Locale.ROOT);
    }

    /** Parses {@code assets/radio/radioStations.csv} into stations, resolving each logo drawable. */
    private List<Station> loadStations() {
        List<Station> parsed = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getAssets().open(STATIONS_CSV), StandardCharsets.UTF_8))) {
            String line;
            boolean firstLine = true;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (firstLine) {
                    firstLine = false;
                    if (trimmed.toLowerCase(Locale.ROOT).startsWith("id,")) {
                        continue; // header row
                    }
                }
                String[] fields = trimmed.split(",", -1);
                if (fields.length < 2) {
                    Log.w(TAG, "Skipping malformed station row: " + trimmed);
                    continue;
                }
                String id = fields[0].trim();
                String label = fields[1].trim();
                String icon = fields.length > 2 ? fields[2].trim() : "";
                if (id.isEmpty()) {
                    continue;
                }
                parsed.add(new Station(id, label.isEmpty() ? id : label, drawableFor(icon)));
            }
        } catch (IOException error) {
            Log.w(TAG, "Could not read " + STATIONS_CSV, error);
        }
        return parsed;
    }

    /** Drawable resource for a CSV icon file name such as {@code wctr_gtav_logo.png}; 0 if absent. */
    private int drawableFor(String iconFile) {
        if (iconFile.isEmpty()) {
            return 0;
        }
        String name = iconFile;
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return getResources().getIdentifier(name, "drawable", getPackageName());
    }

    private LinearLayout.LayoutParams stationRowParams() {
        int side = Math.round(STATION_TILE_DP * density);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(side, side);
        int margin = Math.round(4f * density);
        params.setMargins(margin, margin, margin, margin);
        return params;
    }

    /** Square station tile showing the station logo, or its name when it has no logo. */
    private View createStationTile(Station station) {
        View tile;
        if (station.iconRes != 0) {
            ImageView icon = new ImageView(this);
            icon.setImageResource(station.iconRes);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int padding = Math.round(6f * density);
            icon.setPadding(padding, padding, padding, padding);
            icon.setContentDescription(station.label);
            tile = icon;
        } else {
            TextView label = new TextView(this);
            label.setText(station.label);
            label.setAllCaps(false);
            label.setTextColor(Color.WHITE);
            label.setTextSize(13f);
            label.setGravity(Gravity.CENTER);
            label.setMaxLines(2);
            tile = label;
        }
        tile.setBackground(stationBackground(false));
        return tile;
    }

    /** FrameLayout that is as tall as it is wide and centres its single child in a square. */
    private static final class SquareCell extends FrameLayout {
        SquareCell(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            super.onMeasure(widthSpec, heightSpec);
            int side = getMeasuredWidth();
            if (side <= 0) {
                return;
            }
            int sideSpec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                getChildAt(i).measure(sideSpec, sideSpec);
            }
            setMeasuredDimension(side, side);
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            View child = getChildAt(0);
            if (child == null) {
                return;
            }
            int side = child.getMeasuredWidth();
            int x = (getWidth() - side) / 2;
            int y = (getHeight() - side) / 2;
            child.layout(x, y, x + side, y + side);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        running = true;
        networkThread = new Thread(this::networkLoop, "GtaInfotainmentNet");
        networkThread.start();
    }

    @Override
    protected void onStop() {
        running = false;
        if (networkThread != null) {
            networkThread.interrupt();
        }
        super.onStop();
    }

    private GradientDrawable stationBackground(boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(8f * density);
        bg.setColor(active ? ACTIVE_BG : IDLE_BG);
        bg.setStroke(Math.max(1, Math.round(2f * density)), active ? ACTIVE_BORDER : IDLE_BORDER);
        return bg;
    }

    private void sendSetRadio(String station) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "set_radio");
            obj.put("station", station);
            outgoing.offer(obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException ignored) {
        }
    }

    /** Asks the PC app to press the game's phone key; it owns the key press, not this app. */
    private void sendOpenPhone() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "open_phone");
            outgoing.offer(obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException ignored) {
        }
    }

    /** Asks the PC app to press Escape (e.g. to close the in-game phone). */
    private void sendEscape() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "escape");
            outgoing.offer(obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException ignored) {
        }
    }

    /** Asks the PC app to set the in-game GPS waypoint to the given world coordinates. */
    private void sendNavigate(float x, float y) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "navigate");
            obj.put("x", x);
            obj.put("y", y);
            outgoing.offer(obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException ignored) {
        }
    }

    /**
     * Updates the top-left chip with a station logo (or its name only) for {@code internal};
     * {@code null} means no telemetry has arrived yet.
     */
    private void setRadioDisplay(String internal, String artist, String track) {
        if (internal == null) {
            tvRadio.setText("Waiting for PC...");
            ivRadioIcon.setImageDrawable(null);
            ivRadioIcon.setVisibility(View.GONE);
            return;
        }
        String label = stationDisplayName(internal);
        if (label.isEmpty()) label = "Radio Off";
        String artistLine = (artist == null || artist.trim().isEmpty()) ? "\u2014" : artist.trim();
        String trackLine = (track == null || track.trim().isEmpty()) ? "\u2014" : track.trim();
        tvRadio.setText(label + "\n" + artistLine + "\n" + trackLine);
        int iconRes = 0;
        for (Station station : stations) {
            if (internal != null && station.id.equalsIgnoreCase(internal)) {
                iconRes = station.iconRes;
                break;
            }
        }
        if (iconRes != 0) {
            ivRadioIcon.setImageResource(iconRes);
            ivRadioIcon.setVisibility(View.VISIBLE);
        } else {
            ivRadioIcon.setImageDrawable(null);
            ivRadioIcon.setVisibility(View.GONE);
        }
    }

    /** Builds the 3x4 grid of placeholder phone buttons. Only the lower-right cell closes the grid. */
    private void buildPhoneGrid() {
        int sizePx = (int) (STATION_TILE_DP * getResources().getDisplayMetrics().density + 0.5f);
        int marginPx = (int) (4 * getResources().getDisplayMetrics().density + 0.5f);
        int total = 3 * 4;
        for (int i = 0; i < total; i++) {
            Button b = new Button(this);
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = sizePx;
            lp.height = sizePx;
            lp.setMargins(marginPx, marginPx, marginPx, marginPx);
            b.setLayoutParams(lp);
            b.setText("");
            b.setAllCaps(false);
            b.setBackground(getDrawable(R.drawable.bg_panel));
            b.setTextColor(0xFFFFFFFF);
            if (i == total - 1) {
                b.setOnClickListener(v -> {
                    sendEscape();
                    phoneGrid.setVisibility(View.GONE);
                    setPhoneDisplay(activeCharacter);
                });
            }
            phoneGrid.addView(b);
        }
    }

    /** Shows the phone logo of the active protagonist; hides it when unknown. */
    private void setPhoneDisplay(String character) {
        for (PhoneTheme theme : PHONE_THEMES) {
            if (theme.character.equalsIgnoreCase(character)) {
                ivPhoneIcon.setImageResource(theme.iconRes);
                ivPhoneIcon.setContentDescription(theme.label);
                phoneButton.setVisibility(View.VISIBLE);
                return;
            }
        }
        ivPhoneIcon.setImageDrawable(null);
        phoneButton.setVisibility(View.GONE);
    }

    private String stationDisplayName(String internal) {
        for (Station station : stations) {
            if (station.id.equalsIgnoreCase(internal)) {
                return station.label;
            }
        }
        return internal;
    }

    private void setConnectionStatus(String statusText) {
        runOnUiThread(() -> tvStatus.setText(statusText));
    }

    private void networkLoop() {
        while (running) {
            try (Socket socket = new Socket()) {
                setConnectionStatus("Status: Connecting to PC...");
                socket.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
                socket.setTcpNoDelay(true);
                outgoing.clear();
                setConnectionStatus("Status: Connected (waiting for GTA V)");

                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();

                Thread writer = new Thread(() -> writeLoop(socket, out), "GtaInfotainmentWriter");
                writer.start();

                DataInputStream dis = new DataInputStream(in);
                while (running && !socket.isClosed()) {
                    byte[] lenBuf = new byte[4];
                    dis.readFully(lenBuf);
                    int len = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    if (len < 0 || len > MAX_FRAME) {
                        throw new IOException("Invalid frame size: " + len);
                    }
                    byte[] payload = new byte[len];
                    dis.readFully(payload);
                    handleMessage(new String(payload, StandardCharsets.UTF_8));
                }
            } catch (IOException | JSONException ignored) {
            }

            if (running) {
                try {
                    Thread.sleep(RETRY_DELAY_MS);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    private void writeLoop(Socket socket, OutputStream out) {
        try {
            while (running && !socket.isClosed()) {
                byte[] json = outgoing.poll(250, TimeUnit.MILLISECONDS);
                if (json == null) continue;
                byte[] header = ByteBuffer.allocate(4)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(json.length)
                        .array();
                out.write(header);
                out.write(json);
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) {
        }
    }

    private void handleMessage(String raw) throws JSONException {
        JSONObject obj = new JSONObject(raw);
        String type = obj.optString("type", "");
        if ("telemetry".equals(type)) {
            final float x = (float) obj.optDouble("x", 0.0);
            final float y = (float) obj.optDouble("y", 0.0);
            final float heading = (float) obj.optDouble("heading", 0.0);
            final boolean inVehicle = obj.optBoolean("in_vehicle", false);
            final String radio = obj.optString("radio", "OFF");
            final String artist = obj.optString("artist", "");
            final String track = obj.optString("track", "");
            final String character = obj.optString("character", "");
            final List<float[]> route = new ArrayList<>();
            JSONArray routeArr = obj.optJSONArray("route");
            if (routeArr != null) {
                for (int i = 0; i < routeArr.length(); i++) {
                    JSONArray pt = routeArr.optJSONArray(i);
                    if (pt != null && pt.length() >= 2) {
                        route.add(new float[]{
                                (float) pt.optDouble(0, 0.0),
                                (float) pt.optDouble(1, 0.0)
                        });
                    }
                }
            }

            runOnUiThread(() -> {
                mapView.setTelemetry(x, y, heading, route);
                tvStatus.setText(inVehicle ? "Status: In Vehicle" : "Status: On Foot");
                if (!character.equalsIgnoreCase(activeCharacter)) {
                    activeCharacter = character;
                    setPhoneDisplay(character);
                }
                if (!radio.equalsIgnoreCase(activeStation)) {
                    activeStation = radio;
                    for (Map.Entry<String, View> entry : stationTiles.entrySet()) {
                        boolean isActive = entry.getKey().equalsIgnoreCase(radio);
                        entry.getValue().setBackground(stationBackground(isActive));
                    }
                }
                setRadioDisplay(radio, artist, track);
            });
        }
    }
}

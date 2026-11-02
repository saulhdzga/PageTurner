package dev.pageturner.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.pageturner.core.BookEntry;
import dev.pageturner.core.KindleClient;

/**
 * The library: what is on the Kindle, and what the CWA catalogue has that the
 * Kindle does not.
 *
 * <p>The two sides disagree about names. CWA knows a title and an author; the
 * device knows a file name, and this library is not even consistent about the
 * order inside it ("El bosque oscuro - Liu Cixin" is title - author, while
 * "Daniel Suárez - Daemon" is author - title). So the author is taken from the
 * catalogue when a book matches, and never parsed out of the file name.
 *
 * <p>Rows show a name and, when known, an author. File paths are available
 * behind the Paths toggle rather than shown by default.
 */
public class LibraryActivity extends Activity {

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";
    private static final String KEY_CWA_URL = "cwa_url";
    private static final String KEY_CWA_USER = "cwa_user";
    private static final String KEY_CWA_PASS = "cwa_pass";
    private static final String KEY_CF_ID = "cf_access_id";
    private static final String KEY_CF_SECRET = "cf_access_secret";
    private static final String KEY_SHOW_PATHS = "library_show_paths";
    private static final String KEY_GRID = "library_grid";
    private static final String KEY_SORT = "library_sort";
    private static final int SORT_TITLE = 0;
    private static final int SORT_AUTHOR = 1;
    private static final int SORT_DATE = 2;
    private static final int SORT_SERIES = 3;

    private static final int BG = 0xFF111111;
    private static final int CARD = 0xFF1C1C20;
    private static final int TEXT = 0xFFEEEEEE;
    private static final int MUTED = 0xFF888888;
    private static final int HEADER = 0xFF9BB4D0;
    private static final int BADGE = 0xFFD9A066;

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_BOOK = 1;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private String kindleHost;
    private boolean showPaths;
    private boolean gridMode;
    private int sortMode;
    private CoverLoader coverLoader;

    /** Raw results, kept so the Paths toggle never triggers a network call. */
    private List<BookEntry> installed;
    private List<CwaClient.CwaBook> catalog;
    private List<CwaClient.CwaBook> catalogMissing;
    private List<dev.pageturner.core.ProgressEntry> progressEntries;
    /** Series/index/pubdate by normalised title; empty when meta is unreachable. */
    private java.util.Map<String, CwaClient.MetaEntry> metaByTitle = new java.util.HashMap<>();

    private TextView statusLabel;
    private LibraryAdapter adapter;
    private GridAdapter gridAdapter;
    private ListView listView;
    private GridView gridView;
    private Button pathsButton;
    private Button sortButton;
    private Button viewButton;
    private TextView shelvesButton;

    /** Hash of what is on screen, so an unchanged refresh skips the re-render. */
    private String renderedHash;
    /** Cache identity of the account the screen was last loaded for. */
    private String loadedKey;
    private String loadedHost;
    /** Bumped per load; a slow response from an older load is ignored. */
    private int loadGeneration;

    /** Non-null when a shelf is being viewed instead of the whole library. */
    private List<CwaClient.CwaBook> shelfBooks;
    private String shelfName;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        kindleHost = prefs.getString(KEY_IP, null);
        showPaths = prefs.getBoolean(KEY_SHOW_PATHS, false);
        gridMode = prefs.getBoolean(KEY_GRID, true);
        sortMode = prefs.getInt(KEY_SORT, SORT_TITLE);
        CwaClient.debugDir = new java.io.File(getCacheDir(), "opds-debug");
        createCoverLoader();
        setContentView(buildUi());
        loadInitial();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Credentials and the Kindle address are edited on the settings screen.
        // Coming back with a different account means this list belongs to
        // someone else's library.
        kindleHost = prefs.getString(KEY_IP, null);
        String key = cacheKey();
        boolean accountChanged = loadedKey != null && !loadedKey.equals(key);
        boolean hostChanged = loadedHost == null
                ? kindleHost != null
                : !loadedHost.equals(kindleHost);
        if (accountChanged) {
            createCoverLoader();
            loadInitial();
        } else if (hostChanged) {
            reload();
        }
    }

    private void createCoverLoader() {
        if (coverLoader != null) {
            coverLoader.shutdown();
        }
        coverLoader = new CoverLoader(getCacheDir(),
                prefs.getString(KEY_CWA_USER, ""),
                prefs.getString(KEY_CWA_PASS, ""));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        net.shutdownNow();
        if (coverLoader != null) {
            coverLoader.shutdown();
        }
    }

    // ------------------------------------------------------------------ ui

    private View buildUi() {
        int pad = dp(16);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, dp(14), pad, dp(6));

        TextView title = new TextView(this);
        title.setText("Library");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView settings = new TextView(this);
        settings.setText("\u22ee");
        settings.setTextColor(HEADER);
        settings.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        settings.setPadding(dp(10), dp(4), 0, dp(6));
        settings.setOnClickListener(v -> showOverflowMenu());

        shelvesButton = new TextView(this);
        shelvesButton.setText("Browse");
        shelvesButton.setTextColor(HEADER);
        shelvesButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shelvesButton.setPadding(dp(8), dp(8), dp(8), dp(8));
        shelvesButton.setOnClickListener(v -> showBrowse());

        header.addView(shelvesButton);
        header.addView(settings);

        root.addView(header);

        LinearLayout controls = new LinearLayout(this);
        controls.setPadding(pad, 0, pad, dp(6));

        Button refresh = new Button(this);
        refresh.setText("Refresh");
        refresh.setAllCaps(false);
        refresh.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        refresh.setOnClickListener(v -> reload());
        controls.addView(refresh, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        viewButton = new Button(this);
        viewButton.setAllCaps(false);
        viewButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        viewButton.setOnClickListener(v -> {
            gridMode = !gridMode;
            prefs.edit().putBoolean(KEY_GRID, gridMode).apply();
            updateViewMode();
        });
        LinearLayout.LayoutParams viewParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        viewParams.leftMargin = dp(8);
        controls.addView(viewButton, viewParams);

        sortButton = new Button(this);
        sortButton.setAllCaps(false);
        sortButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        sortButton.setOnClickListener(v -> showSortMenu());
        LinearLayout.LayoutParams sortParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sortParams.leftMargin = dp(8);
        controls.addView(sortButton, sortParams);

        root.addView(controls);
        updatePathsButton();
        updateSortButton();

        statusLabel = new TextView(this);
        statusLabel.setTextColor(MUTED);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusLabel.setPadding(pad, 0, pad, dp(6));
        root.addView(statusLabel);

        listView = new ListView(this);
        listView.setDivider(null);
        adapter = new LibraryAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) ->
                handleRow(adapter.getItem(position)));
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            showActions(adapter.getItem(position));
            return true;
        });

        gridView = new GridView(this);
        gridView.setNumColumns(3);
        gridView.setHorizontalSpacing(dp(8));
        gridView.setVerticalSpacing(dp(12));
        gridView.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        gridAdapter = new GridAdapter();
        gridView.setAdapter(gridAdapter);
        gridView.setOnItemClickListener((parent, view, position, id) ->
                handleRow(gridAdapter.getItem(position)));
        gridView.setOnItemLongClickListener((parent, view, position, id) -> {
            showActions(gridAdapter.getItem(position));
            return true;
        });

        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(gridView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        updateViewMode();
        return root;
    }

    /** Long-press menu: what can be done to this row. */
    private void showActions(Row row) {
        if (row == null || row.isHeader) {
            return;
        }
        if (!row.onDevice) {
            // Only one thing a catalogue-only book can do, so ask directly
            // instead of showing a one-item menu.
            confirmDownload(row);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(row.title)
                .setItems(new String[]{"Open", "Delete from Kindle"}, (dialog, which) -> {
                    if (which == 0) {
                        openOnKindle(row);
                    } else {
                        confirmDelete(row);
                    }
                })
                .show();
    }

    private void confirmDownload(Row row) {
        final String filename = safeFileName(row.title) + ".epub";
        new AlertDialog.Builder(this)
                .setTitle("Download to Kindle")
                .setMessage(row.title + "\n\nSaved as \"" + filename + "\".\n\n"
                        + "The Kindle pulls it from CWA directly, over its own connection.")
                .setPositiveButton("Download", (d, w) -> doFetch(row.path, filename, row.title))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void doFetch(String url, String filename, String title) {
        statusLabel.setText("downloading " + filename + "…");
        net.execute(() -> {
            String message;
            try {
                KindleClient.fetch(kindleHost, url, filename);
                message = "downloaded " + filename;
            } catch (Exception e) {
                message = "download failed: " + e.getMessage();
            }
            final String finalMessage = message;
            ui.post(() -> {
                statusLabel.setText(finalMessage);
                Toast.makeText(this, finalMessage, Toast.LENGTH_LONG).show();
                reload();
            });
        });
    }

    private void confirmDelete(Row row) {
        new AlertDialog.Builder(this)
                .setTitle("Delete from Kindle")
                .setMessage(row.title + "\n\nRemoves the file and its reading position from the "
                        + "device. The copy in CWA is untouched and it can be downloaded again.")
                .setPositiveButton("Delete", (d, w) -> doDelete(row.path, row.title))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void doDelete(String path, String title) {
        statusLabel.setText("deleting " + title + "…");
        net.execute(() -> {
            String message;
            try {
                KindleClient.remove(kindleHost, path);
                message = "deleted " + title;
            } catch (Exception e) {
                message = "delete failed: " + e.getMessage();
            }
            final String finalMessage = message;
            ui.post(() -> {
                statusLabel.setText(finalMessage);
                Toast.makeText(this, finalMessage, Toast.LENGTH_LONG).show();
                reload();
            });
        });
    }

    /** Filename-safe title: the plugin rejects path separators. */
    static String safeFileName(String title) {
        String cleaned = (title == null ? "" : title)
                .replaceAll("[\\\\/:*?\"<>|]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.length() > 90) {
            cleaned = cleaned.substring(0, 90).trim();
        }
        return cleaned.isEmpty() ? "book" : cleaned;
    }

    private void handleRow(Row row) {
        if (row == null || row.isHeader) {
            return;
        }
        if (row.onDevice) {
            openOnKindle(row);
        } else {
            Toast.makeText(this, "not on the device yet — sync from CWA",
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void updateViewMode() {
        if (viewButton != null) {
            viewButton.setText(gridMode ? "View: Grid" : "View: List");
        }
        if (listView != null && gridView != null) {
            listView.setVisibility(gridMode ? View.GONE : View.VISIBLE);
            gridView.setVisibility(gridMode ? View.VISIBLE : View.GONE);
        }
    }

    /** Overflow: display toggles and the link to configuration. */
    private void showOverflowMenu() {
        String pathsLabel = showPaths ? "Hide file paths" : "Show file paths";
        new AlertDialog.Builder(this)
                .setItems(new String[]{pathsLabel, "Settings\u2026"}, (dialog, which) -> {
                    if (which == 0) {
                        showPaths = !showPaths;
                        prefs.edit().putBoolean(KEY_SHOW_PATHS, showPaths).apply();
                        renderRows();
                    } else {
                        // The CWA dialog used to live here. Configuration is one
                        // screen now, so the library only links to it.
                        startActivity(new android.content.Intent(this, SettingsActivity.class));
                    }
                })
                .show();
    }

    /** Browse entry point: authors, series, or CWA's own shelves. */
    private void showBrowse() {
        if (shelfBooks != null) {
            shelfBooks = null;
            shelfName = null;
            updateShelvesButton();
            statusLabel.setText("");
            renderRows();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Browse")
                .setItems(new String[]{"Authors", "Series", "Shelves"}, (dialog, which) -> {
                    if (which == 0) {
                        loadNavigation("author", "Authors");
                    } else if (which == 1) {
                        loadNavigation("series", "Series");
                    } else {
                        showShelves();
                    }
                })
                .show();
    }

    /** Lists a CWA navigation feed, then opens the chosen branch. */
    private void loadNavigation(String section, String label) {
        final String url = prefs.getString(KEY_CWA_URL, "");
        final String user = prefs.getString(KEY_CWA_USER, "");
        final String pass = prefs.getString(KEY_CWA_PASS, "");
        if (url.isEmpty()) {
            Toast.makeText(this, "configure CWA first", Toast.LENGTH_SHORT).show();
            return;
        }
        statusLabel.setText("loading " + label.toLowerCase() + "…");
        net.execute(() -> {
            List<CwaClient.CwaBook> items = null;
            String error = null;
            try {
                items = CwaClient.fetchNavigation(url, section, user, pass);
            } catch (Exception e) {
                error = e.getMessage();
            }
            final List<CwaClient.CwaBook> finalItems = items;
            final String finalError = error;
            ui.post(() -> {
                if (finalItems == null) {
                    statusLabel.setText(label.toLowerCase() + " unavailable: " + finalError);
                    return;
                }
                if (finalItems.isEmpty()) {
                    statusLabel.setText("no " + label.toLowerCase() + " in CWA");
                    return;
                }
                String[] names = new String[finalItems.size()];
                for (int i = 0; i < finalItems.size(); i++) {
                    names[i] = finalItems.get(i).title;
                }
                statusLabel.setText("");
                new AlertDialog.Builder(this)
                        .setTitle(label)
                        .setItems(names, (d, which) -> openShelf(finalItems.get(which)))
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        });
    }

    private void showShelves() {
        if (shelfBooks != null) {
            // Tapping again returns to the whole library.
            shelfBooks = null;
            shelfName = null;
            updateShelvesButton();
            statusLabel.setText("");
            renderRows();
            return;
        }
        final String url = prefs.getString(KEY_CWA_URL, "");
        final String user = prefs.getString(KEY_CWA_USER, "");
        final String pass = prefs.getString(KEY_CWA_PASS, "");
        if (url.isEmpty()) {
            Toast.makeText(this, "configure CWA first", Toast.LENGTH_SHORT).show();
            return;
        }
        statusLabel.setText("loading shelves…");
        net.execute(() -> {
            List<CwaClient.CwaBook> shelves = null;
            String error = null;
            try {
                shelves = CwaClient.fetchShelves(url, user, pass);
            } catch (Exception e) {
                error = e.getMessage();
            }
            final List<CwaClient.CwaBook> finalShelves = shelves;
            final String finalError = error;
            ui.post(() -> {
                if (finalShelves == null) {
                    statusLabel.setText("shelves unavailable: " + finalError);
                    return;
                }
                if (finalShelves.isEmpty()) {
                    statusLabel.setText("CWA has no shelves");
                    return;
                }
                String[] names = new String[finalShelves.size()];
                for (int i = 0; i < finalShelves.size(); i++) {
                    names[i] = finalShelves.get(i).title;
                }
                statusLabel.setText("");
                new AlertDialog.Builder(this)
                        .setTitle("Shelves")
                        .setItems(names, (d, which) -> openShelf(finalShelves.get(which)))
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        });
    }

    private void openShelf(CwaClient.CwaBook shelf) {
        openNode(shelf.href, shelf.title);
    }

    /**
     * Fetches a feed and, while it only offers more navigation, keeps asking.
     * CWA nests author and series indexes by letter before listing names.
     */
    private void openNode(String url, String label) {
        final String user = prefs.getString(KEY_CWA_USER, "");
        final String pass = prefs.getString(KEY_CWA_PASS, "");
        statusLabel.setText("loading " + label + "…");
        net.execute(() -> {
            CwaClient.Node node = null;
            String error = null;
            try {
                node = CwaClient.fetchNode(url, user, pass);
            } catch (Exception e) {
                error = e.getMessage();
            }
            final CwaClient.Node finalNode = node;
            final String finalError = error;
            ui.post(() -> {
                if (finalNode == null) {
                    statusLabel.setText("unavailable: " + finalError);
                    return;
                }
                if (!finalNode.books.isEmpty()) {
                    shelfBooks = finalNode.books;
                    shelfName = label;
                    updateShelvesButton();
                    statusLabel.setText(label + " · " + finalNode.books.size() + " books");
                    renderRows();
                    return;
                }
                if (finalNode.subsections.isEmpty()) {
                    statusLabel.setText(label + " is empty");
                    return;
                }
                String[] names = new String[finalNode.subsections.size()];
                for (int i = 0; i < names.length; i++) {
                    names[i] = finalNode.subsections.get(i).title;
                }
                statusLabel.setText("");
                new AlertDialog.Builder(this)
                        .setTitle(label)
                        .setItems(names, (d, which) -> {
                            CwaClient.CwaBook child = finalNode.subsections.get(which);
                            openNode(child.href, child.title);
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        });
    }

    private void updateShelvesButton() {
        if (shelvesButton != null) {
            shelvesButton.setText(shelfBooks == null ? "Browse" : "All books");
        }
    }

    /** The on-device file for a catalogue book, or null when not downloaded. */
    private BookEntry findInstalled(CwaClient.CwaBook book) {
        if (installed == null) {
            return null;
        }
        String title = normalize(book.title);
        if (title.isEmpty()) {
            return null;
        }
        // Smallest extra text wins, so "Casa Capitular Dune" prefers
        // "Casa Capitular Dune - Frank Herbert.epub" over anything looser.
        BookEntry best = null;
        int bestExtra = Integer.MAX_VALUE;
        for (BookEntry entry : installed) {
            String name = normalize(entry.baseName());
            if (name.isEmpty() || !name.contains(title)) {
                continue;
            }
            int extra = name.length() - title.length();
            if (extra < bestExtra) {
                bestExtra = extra;
                best = entry;
            }
        }
        return best;
    }

    /** Accent- and case-insensitive Spanish collation: "Última" sorts under U. */
    private static final java.text.Collator COLLATOR = buildCollator();

    private static java.text.Collator buildCollator() {
        java.text.Collator collator = java.text.Collator.getInstance(
                new java.util.Locale("es", "ES"));
        collator.setStrength(java.text.Collator.PRIMARY);
        return collator;
    }

    /** "Dune #3" for a series title, empty for a standalone one. */
    private String seriesTag(String title) {
        CwaClient.MetaEntry meta = metaFor(title);
        if (meta == null || meta.series == null || meta.series.isEmpty()) {
            return "";
        }
        if (meta.seriesIndex <= 0) {
            return meta.series;
        }
        double index = meta.seriesIndex;
        String position = index == Math.floor(index)
                ? String.valueOf((int) index)
                : String.valueOf(index);
        return meta.series + " #" + position;
    }

    /** Series name for grouping, or "" when the title belongs to none. */
    private String seriesOf(String title) {
        CwaClient.MetaEntry meta = metaFor(title);
        return meta == null || meta.series == null ? "" : meta.series;
    }

    /**
     * The group label for the ordering currently in force, or null when the
     * ordering needs none.
     *
     * <p>Headers follow the sort, so they never cut across it: authors under an
     * author sort, series under a series sort, years under a date sort. Title
     * order gets none, because an alphabetical list already reads as its own
     * grouping and a header per letter is noise in a small library.
     */
    private String sectionLabel(String title, String author, String updated) {
        switch (sortMode) {
            case SORT_SERIES: {
                // Without /ingest/meta every title looks standalone, which would
                // label the whole library with a confident lie.
                if (metaByTitle == null || metaByTitle.isEmpty()) {
                    return null;
                }
                String series = seriesOf(title);
                return series.isEmpty() ? "Standalone" : series.toUpperCase();
            }
            case SORT_AUTHOR:
                return author == null || author.isEmpty() ? "Unknown author" : author.toUpperCase();
            case SORT_DATE:
                return updated == null || updated.length() < 4 ? "No date" : updated.substring(0, 4);
            default:
                return null;
        }
    }

    /** Series/publication data for a title, or null when unknown. */
    private CwaClient.MetaEntry metaFor(String title) {
        return metaByTitle.get(normalize(title));
    }

    /**
     * Shared ordering for every section, so all lists agree.
     *
     * <p>Series position and publication date come from CWA's database via
     * /ingest/meta; OPDS exposes neither. When meta is unavailable the date
     * falls back to the feed's &lt;updated&gt; value.
     */
    private int compare(String aTitle, String aAuthor, String aUpdated,
                        String bTitle, String bAuthor, String bUpdated) {
        CwaClient.MetaEntry ma = metaFor(aTitle);
        CwaClient.MetaEntry mb = metaFor(bTitle);

        String aSeries = ma == null ? "" : ma.series;
        String bSeries = mb == null ? "" : mb.series;
        String aDate = ma != null && !ma.pubdate.isEmpty() ? ma.pubdate : (aUpdated == null ? "" : aUpdated);
        String bDate = mb != null && !mb.pubdate.isEmpty() ? mb.pubdate : (bUpdated == null ? "" : bUpdated);

        switch (sortMode) {
            case SORT_AUTHOR: {
                int byAuthor = COLLATOR.compare(
                        aAuthor == null ? "" : aAuthor, bAuthor == null ? "" : bAuthor);
                return byAuthor != 0 ? byAuthor : COLLATOR.compare(aTitle, bTitle);
            }
            case SORT_DATE: {
                int byDate = bDate.compareTo(aDate);   // newest first
                return byDate != 0 ? byDate : COLLATOR.compare(aTitle, bTitle);
            }
            case SORT_SERIES: {
                boolean aHas = !aSeries.isEmpty();
                boolean bHas = !bSeries.isEmpty();
                if (aHas != bHas) {
                    return aHas ? -1 : 1;              // series books first
                }
                int bySeries = COLLATOR.compare(aSeries, bSeries);
                if (bySeries != 0) {
                    return bySeries;
                }
                double ai = ma == null ? 0 : ma.seriesIndex;
                double bi = mb == null ? 0 : mb.seriesIndex;
                int byIndex = Double.compare(ai, bi);
                return byIndex != 0 ? byIndex : COLLATOR.compare(aTitle, bTitle);
            }
            default:
                return COLLATOR.compare(aTitle, bTitle);
        }
    }

    private void sortCatalog(List<CwaClient.CwaBook> books) {
        books.sort((a, b) -> compare(a.title, a.author, a.updated,
                b.title, b.author, b.updated));
    }

    private void updateSortButton() {
        if (sortButton != null) {
            // Bare mode name only: "Sort: Published" wraps onto two lines at a
            // third of the screen width.
            sortButton.setText(sortMode == SORT_AUTHOR ? "By Author"
                    : sortMode == SORT_SERIES ? "By Series"
                    : sortMode == SORT_DATE ? "By Date" : "By Title");
        }
    }

    private void showSortMenu() {
        // Menu order is not the constant order, so map explicitly: relying on
        // the index made "Series" select the date sort and vice versa.
        String[] options = {"Title", "Author", "Series", "Published"};
        final int[] values = {SORT_TITLE, SORT_AUTHOR, SORT_SERIES, SORT_DATE};
        int checked = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == sortMode) {
                checked = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("Sort by")
                .setSingleChoiceItems(options, checked, (dialog, which) -> {
                    sortMode = values[which];
                    prefs.edit().putInt(KEY_SORT, sortMode).apply();
                    updateSortButton();
                    renderRows();
                    dialog.dismiss();
                })
                .show();
    }

    private void updatePathsButton() {
        // No dedicated button any more: the toggle lives in the overflow menu.
    }

    // --------------------------------------------------------------- data

    private String cacheKey() {
        return LibraryCache.key(prefs.getString(KEY_CWA_URL, ""),
                prefs.getString(KEY_CWA_USER, ""));
    }

    /**
     * Cold start: paint the saved library, then refresh it.
     *
     * <p>The screen used to sit empty until a Kindle walk and two HTTP calls
     * finished, which is the slowest possible moment to show nothing. A local
     * copy renders in a frame; the fetch that follows is allowed to be slow
     * because the reader is already looking at books.
     */
    private void loadInitial() {
        final int generation = ++loadGeneration;
        final String key = cacheKey();
        loadedKey = key;
        loadedHost = kindleHost;
        statusLabel.setTextColor(MUTED);
        statusLabel.setText(kindleHost == null
                ? "no Kindle selected — showing catalogue only" : "loading\u2026");

        net.execute(() -> {
            final LibraryCache.State cached = LibraryCache.read(getFilesDir(), key);
            if (cached != null) {
                ui.post(() -> {
                    if (generation != loadGeneration) {
                        return;
                    }
                    showCached(cached);
                });
            }
            final Outcome outcome = fetch(cached == null ? null : cached.installed);
            ui.post(() -> {
                if (generation != loadGeneration) {
                    return;
                }
                applyOutcome(outcome, cached != null);
            });
        });
    }

    /** Refresh: whatever is on screen stays there until a replacement is ready. */
    private void reload() {
        final int generation = ++loadGeneration;
        loadedKey = cacheKey();
        loadedHost = kindleHost;

        if (installed == null && catalog == null) {
            statusLabel.setTextColor(MUTED);
            statusLabel.setText(kindleHost == null
                    ? "no Kindle selected — showing catalogue only" : "loading\u2026");
        }
        // A sleeping Kindle must not take the rows it already contributed with
        // it, so the device list is offered to the fetch as a fallback.
        final List<BookEntry> previous = installed == null ? null : new ArrayList<>(installed);

        net.execute(() -> {
            final Outcome outcome = fetch(previous);
            ui.post(() -> {
                if (generation != loadGeneration) {
                    return;
                }
                applyOutcome(outcome, false);
            });
        });
    }

    private void showCached(LibraryCache.State cached) {
        installed = cached.installed;
        catalog = cached.catalog;
        catalogMissing = cached.missing;
        progressEntries = cached.progress;
        metaByTitle = cached.meta;
        renderedHash = cached.hash;
        setStatus("Showing saved library \u00B7 updating\u2026", false);
        renderRows();
    }

    private void applyOutcome(Outcome outcome, boolean hadCache) {
        boolean catalogueFailed = outcome.catalogError != null;
        boolean showingSomething = installed != null || catalog != null;

        if (catalogueFailed && showingSomething) {
            // A failed refresh must not wipe a list that is still useful: the
            // saved copy stays and the status line says why it did not update.
            setStatus(outcome.note, true);
            return;
        }

        installed = outcome.books;
        catalog = outcome.catalog;
        catalogMissing = outcome.missing;
        progressEntries = outcome.progress;
        metaByTitle = outcome.meta;
        setStatus(outcome.note, catalogueFailed);

        boolean changed = outcome.state != null
                && !outcome.state.hash.equals(renderedHash);
        if (changed) {
            // Only a real content change re-renders: re-rendering an identical
            // list would reset the scroll position and the selection.
            renderRows();
            renderedHash = outcome.state.hash;
        }
        if (outcome.state != null && outcome.state.hasData() && (changed || !hadCache)) {
            LibraryCache.write(getFilesDir(), loadedKey, outcome.state);
        }
    }

    /**
     * One network pass. Runs off the UI thread and returns everything the
     * screen needs, so the apply step can be a single quick edit.
     */
    private Outcome fetch(List<BookEntry> previousInstalled) {
        final String host = prefs.getString(KEY_IP, null);
        final String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        final String cwaUser = prefs.getString(KEY_CWA_USER, "");
        final String cwaPass = prefs.getString(KEY_CWA_PASS, "");
        final String cfId = prefs.getString(KEY_CF_ID, "");
        final String cfSecret = prefs.getString(KEY_CF_SECRET, "");

        Outcome out = new Outcome();
        List<BookEntry> books = null;
        List<CwaClient.CwaBook> catalogue = null;
        List<CwaClient.CwaBook> missing = null;
        String kindleError = null;

        // Independent sources: a sleeping Kindle must not hide the catalogue,
        // and a broken catalogue must not hide the device.
        if (host != null) {
            try {
                books = booksOnly(KindleClient.installed(host));
            } catch (Exception e) {
                kindleError = e.getMessage();
            }
        }
        // Progress authority is CWA's database (decision D1): the device
        // sidecar is NOT consulted, and the two are never compared.
        java.util.Map<String, CwaClient.MetaEntry> meta = new java.util.HashMap<>();
        if (!cwaUrl.isEmpty() && cfId != null && !cfId.isEmpty()) {
            try {
                for (CwaClient.MetaEntry entry
                        : CwaClient.fetchMeta(cwaUrl, cfId, cfSecret)) {
                    meta.put(normalize(entry.title), entry);
                }
            } catch (Exception ignored) {
                // Meta is an enhancement: without it, sorting falls back to
                // OPDS fields and the series option simply does nothing.
            }
        }
        if (!cwaUrl.isEmpty()) {
            try {
                catalogue = CwaClient.fetchCatalog(cwaUrl, cwaUser, cwaPass);
            } catch (Exception e) {
                out.catalogError = e.getMessage();
            }
        }

        boolean deviceAnswered = books != null;
        if (books == null && previousInstalled != null && !previousInstalled.isEmpty()) {
            // "Offline" is not "empty": keeping the device rows the reader
            // already had beats a library that silently loses half its entries
            // because the Kindle went to sleep.
            books = previousInstalled;
        }

        if (catalogue != null) {
            // A catalogue title counts as installed only if some device file
            // resolves to it as its best match. Checking the other direction
            // made short titles ("Dune") claim the whole series.
            java.util.Set<CwaClient.CwaBook> matched = new java.util.HashSet<>();
            if (books != null) {
                for (BookEntry book : books) {
                    CwaClient.CwaBook match = bestMatch(book, catalogue);
                    if (match != null) {
                        matched.add(match);
                    }
                }
            }
            missing = new ArrayList<>();
            for (CwaClient.CwaBook book : catalogue) {
                if (books == null || !matched.contains(book)) {
                    missing.add(book);
                }
            }
        }

        StringBuilder note = new StringBuilder();
        if (deviceAnswered) {
            note.append(books.size()).append(" on device");
        } else {
            note.append("Kindle offline");
        }
        // Only surface this when it is actionable: series sorting needs the
        // metadata, so silently missing it would look like a broken sort.
        if (meta.isEmpty() && catalogue != null
                && cfId != null && !cfId.isEmpty()) {
            note.append(" \u00B7 no series metadata");
        }
        if (catalogue != null) {
            note.append(" \u00B7 ").append(catalogue.size()).append(" in catalogue");
        } else if (out.catalogError != null) {
            note.append(" \u00B7 catalogue unavailable: ").append(out.catalogError);
        } else {
            note.append(" \u00B7 CWA not configured");
        }
        if (kindleError != null && catalogue == null) {
            note.append(" (").append(kindleError).append(")");
        }

        // Build the reading list from CWA positions only.
        List<dev.pageturner.core.ProgressEntry> progress = null;
        if (books != null && catalogue != null) {
            progress = new ArrayList<>();
            for (BookEntry deviceBook : books) {
                CwaClient.CwaBook match = bestMatch(deviceBook, catalogue);
                String title = match != null && !match.title.isEmpty()
                        ? match.title : deviceBook.baseName();
                CwaClient.MetaEntry entry = meta.get(normalize(title));
                if (entry != null && entry.position != null) {
                    progress.add(new dev.pageturner.core.ProgressEntry(
                            deviceBook.name, deviceBook.path, entry.position,
                            entry.position >= 100));
                }
            }
        }

        out.books = books;
        out.catalog = catalogue;
        out.missing = missing;
        out.progress = progress;
        out.meta = meta;
        out.note = note.toString();
        out.state = LibraryCache.create(books, catalogue, missing, progress, meta);
        return out;
    }

    /** The result of one fetch, kept separate from what is currently rendered. */
    private static final class Outcome {
        List<BookEntry> books;
        List<CwaClient.CwaBook> catalog;
        List<CwaClient.CwaBook> missing;
        List<dev.pageturner.core.ProgressEntry> progress;
        java.util.Map<String, CwaClient.MetaEntry> meta;
        String note = "";
        String catalogError;
        LibraryCache.State state;
    }

    /**
     * One status line serves proud counts and failures, so the colour has to be
     * reset on every write or an old error would tint a later success.
     */
    private void setStatus(String text, boolean error) {
        if (statusLabel == null) {
            return;
        }
        statusLabel.setTextColor(error ? Ui.ERROR : MUTED);
        statusLabel.setText(text == null ? "" : text);
    }

    /** Builds the visible list from cached results. No network, so it is safe to
     *  call from the Paths toggle. */
    private void renderRows() {
        List<Row> rows = new ArrayList<>();
        if (installed == null && catalog == null && shelfBooks == null) {
            adapter.setRows(rows);
            return;
        }

        if (shelfBooks != null) {
            rows.add(Row.header("Shelf: " + shelfName + " (" + shelfBooks.size() + ")"));
            List<CwaClient.CwaBook> shelfSorted = new ArrayList<>(shelfBooks);
            sortCatalog(shelfSorted);
            for (CwaClient.CwaBook book : shelfSorted) {
                BookEntry onDevice = findInstalled(book);
                boolean absent = installed != null && onDevice == null;
                String subtitle;
                if (showPaths) {
                    subtitle = onDevice != null ? onDevice.path : book.href;
                } else if (book.author.isEmpty()) {
                    subtitle = absent ? "not on the Kindle" : "";
                } else {
                    subtitle = absent ? book.author + " · not on the Kindle" : book.author;
                }
                rows.add(Row.book(book.title, subtitle,
                        onDevice != null ? onDevice.path : book.href,
                        onDevice != null, book.coverHref, absent));
            }
            adapter.setRows(rows);
            if (gridAdapter != null) {
                gridAdapter.setRows(rows);
            }
            return;
        }

        // Grid mode has no room for section headers, so the progress shelf is
        // list-only; in the grid each row still shows its own bar and marker.
        if (!gridMode && progressEntries != null && !progressEntries.isEmpty()) {
            List<dev.pageturner.core.ProgressEntry> reading = new ArrayList<>();
            for (dev.pageturner.core.ProgressEntry entry : progressEntries) {
                // 0% means opened and never advanced; finished means done.
                if (entry.percent > 0 && !entry.finished) {
                    if (!isNoise(new BookEntry(entry.name, entry.path))) {
                        reading.add(entry);
                    }
                }
            }
            if (!reading.isEmpty()) {
                reading.sort((a, b) -> Integer.compare(b.percent, a.percent));
                rows.add(Row.header("In progress (" + reading.size() + ")"));
                for (dev.pageturner.core.ProgressEntry entry : reading) {
                    BookEntry deviceEntry = new BookEntry(entry.name, entry.path);
                    CwaClient.CwaBook match = bestMatch(deviceEntry, catalog);
                    String title = match != null && !match.title.isEmpty()
                            ? match.title : deviceEntry.baseName();
                    String subtitle = showPaths
                            ? entry.path
                            : entry.percent + "%"
                                + (match == null || match.author.isEmpty() ? "" : " · " + match.author);
                    rows.add(Row.book(title, subtitle, entry.path, true,
                            match == null ? "" : match.coverHref, false));
                }
            }
        }

        if (installed != null) {
            rows.add(Row.header("On the Kindle (" + installed.size() + ")"));
            // Sorted here rather than trusting feed order: Calibre orders by
            // raw bytes, so accented titles land after 'z'.
            List<BookEntry> sorted = new ArrayList<>(installed);
            final java.util.Map<String, CwaClient.CwaBook> matches = new java.util.HashMap<>();
            final java.util.Map<String, String> titles = new java.util.HashMap<>();
            for (BookEntry book : sorted) {
                CwaClient.CwaBook match = bestMatch(book, catalog);
                matches.put(book.path, match);
                titles.put(book.path, match != null && !match.title.isEmpty()
                        ? match.title : book.baseName());
            }
            sorted.sort((a, b) -> {
                CwaClient.CwaBook ma = matches.get(a.path);
                CwaClient.CwaBook mb = matches.get(b.path);
                return compare(titles.get(a.path),
                        ma == null ? "" : ma.author, ma == null ? "" : ma.updated,
                        titles.get(b.path),
                        mb == null ? "" : mb.author, mb == null ? "" : mb.updated);
            });
            java.util.Map<String, Integer> counts = new java.util.HashMap<>();
            for (BookEntry book : sorted) {
                CwaClient.CwaBook match = matches.get(book.path);
                String label = sectionLabel(titles.get(book.path),
                        match == null ? "" : match.author,
                        match == null ? "" : match.updated);
                if (label != null) {
                    counts.put(label, counts.containsKey(label) ? counts.get(label) + 1 : 1);
                }
            }
            String previousLabel = null;
            for (BookEntry book : sorted) {
                CwaClient.CwaBook match = matches.get(book.path);
                String author = match == null ? "" : match.author;
                String title = titles.get(book.path);
                String label = sectionLabel(title, author, match == null ? "" : match.updated);
                if (label != null && !label.equals(previousLabel)) {
                    Integer n = counts.get(label);
                    rows.add(Row.header(n != null && n > 1 ? label + " \u00b7 " + n + " books" : label));
                    previousLabel = label;
                }
                String tag = seriesTag(title);
                String subtitle;
                if (showPaths) {
                    subtitle = book.path;
                } else if (tag.isEmpty()) {
                    subtitle = author;
                } else {
                    subtitle = author.isEmpty() ? tag : author + " \u00b7 " + tag;
                }
                rows.add(Row.book(title, subtitle, book.path, true,
                        match == null ? "" : match.coverHref, false));
            }
        }

        if (catalogMissing != null && installed != null) {
            rows.add(Row.header("In CWA, not on the Kindle (" + catalogMissing.size() + ")"));
            List<CwaClient.CwaBook> missingSorted = new ArrayList<>(catalogMissing);
            sortCatalog(missingSorted);
            for (CwaClient.CwaBook book : missingSorted) {
                String subtitle = showPaths
                        ? book.href
                        : (book.author.isEmpty()
                            ? "not on the Kindle"
                            : book.author + " · not on the Kindle");
                rows.add(Row.book(book.title, subtitle, book.href, false,
                        book.coverHref, true));
            }
        } else if (catalog != null && installed == null) {
            // Kindle unreachable: the catalogue is still useful, but nothing
            // can be claimed to be missing, so no badge.
            rows.add(Row.header("CWA catalogue (" + catalog.size() + ")"));
            List<CwaClient.CwaBook> allSorted = new ArrayList<>(catalog);
            sortCatalog(allSorted);
            java.util.Map<String, Integer> catCounts = new java.util.HashMap<>();
            for (CwaClient.CwaBook book : allSorted) {
                String label = sectionLabel(book.title, book.author, book.updated);
                if (label != null) {
                    catCounts.put(label, catCounts.containsKey(label) ? catCounts.get(label) + 1 : 1);
                }
            }
            String previousCat = null;
            for (CwaClient.CwaBook book : allSorted) {
                String catLabel = sectionLabel(book.title, book.author, book.updated);
                if (catLabel != null && !catLabel.equals(previousCat)) {
                    Integer n = catCounts.get(catLabel);
                    rows.add(Row.header(n != null && n > 1 ? catLabel + " \u00b7 " + n + " books" : catLabel));
                    previousCat = catLabel;
                }
                String tag = seriesTag(book.title);
                String subtitle = showPaths
                        ? book.href
                        : (tag.isEmpty() ? book.author
                            : (book.author.isEmpty() ? tag : book.author + " \u00b7 " + tag));
                rows.add(Row.book(book.title, subtitle, book.href, false,
                        book.coverHref, false));
            }
        }

        adapter.setRows(rows);
        if (gridAdapter != null) {
            gridAdapter.setRows(rows);
        }
    }

    /**
     * Kindle-generated files that live in the documents folder but are not
     * books: the jailbreak marker, the clippings export, and screenshot logs
     * named like {@code Oct_31_18.42.19_2026.txt}.
     */
    static boolean isNoise(BookEntry entry) {
        String name = entry.name.toLowerCase(Locale.ROOT);
        if (name.equals("my clippings.txt") || name.equals("jailbroken.txt")) {
            return true;
        }
        // Kindle dictionaries live under documents/dictionaries and in the
        // Downloads store; they are books to the filesystem walk but not to a
        // reader, and they were inflating the on-device count.
        String path = entry.path.toLowerCase(Locale.ROOT);
        if (path.contains("/documents/dictionaries/")
                || path.contains("/documents/downloads/")) {
            return true;
        }
        return name.matches("[a-z]{3}_\\d{2}_\\d{2}\\.\\d{2}\\.\\d{2}_\\d{4}\\.txt");
    }

    private static List<BookEntry> booksOnly(List<BookEntry> entries) {
        List<BookEntry> books = new ArrayList<>();
        for (BookEntry entry : entries) {
            if (!isNoise(entry)) {
                books.add(entry);
            }
        }
        return books;
    }

    /**
     * Best catalogue entry for a device file: the most specific match.
     *
     * <p>First-match was wrong: "Dune" is contained in every Dune-series file
     * name, so seven books rendered as "Dune". Exact containment runs first and
     * the longest title wins.
     *
     * <p>A one-character tolerance then applies per name segment, because the
     * device file and the catalogue can legitimately spell a title differently
     * ("Excession" vs "Excesión" — a doubled s). It is deliberately narrow:
     * segments under six characters are never fuzzy-matched.
     */
    static CwaClient.CwaBook bestMatch(BookEntry entry, List<CwaClient.CwaBook> catalog) {
        if (catalog == null || catalog.isEmpty()) {
            return null;
        }
        String name = normalize(entry.baseName());
        if (name.isEmpty()) {
            return null;
        }
        CwaClient.CwaBook best = null;
        int bestLength = -1;
        for (CwaClient.CwaBook book : catalog) {
            String title = normalize(book.title);
            if (title.isEmpty()) {
                continue;
            }
            if ((name.contains(title) || title.contains(name)) && title.length() > bestLength) {
                bestLength = title.length();
                best = book;
            }
        }
        if (best != null) {
            return best;
        }
        // Fallback only, and deliberately conservative: whole name segments,
        // at least eight characters, one edit. Without these limits a one-edit
        // rule can merge genuinely distinct titles ("Rama I" / "Rama II").
        for (CwaClient.CwaBook book : catalog) {
            String title = normalize(book.title);
            if (title.isEmpty() || title.length() < 8) {
                continue;
            }
            for (String segment : segments(entry.baseName())) {
                String part = normalize(segment);
                if (part.length() >= 8 && withinOneEdit(part, title)) {
                    if (title.length() > bestLength) {
                        bestLength = title.length();
                        best = book;
                    }
                }
            }
        }
        return best;
    }

    /** "Author - Title" gives us the pieces worth comparing on their own. */
    private static String[] segments(String baseName) {
        return (baseName == null ? "" : baseName).split("\\s+-\\s+");
    }

    /** Levenshtein distance of at most one, without building a matrix. */
    static boolean withinOneEdit(String a, String b) {
        int la = a.length();
        int lb = b.length();
        if (Math.abs(la - lb) > 1) {
            return false;
        }
        int i = 0;
        int j = 0;
        boolean skipped = false;
        while (i < la && j < lb) {
            if (a.charAt(i) == b.charAt(j)) {
                i++;
                j++;
                continue;
            }
            if (skipped) {
                return false;
            }
            skipped = true;
            if (la > lb) {
                i++;
            } else if (lb > la) {
                j++;
            } else {
                i++;
                j++;
            }
        }
        return true;
    }

    /**
     * Lowercase, unaccented, letters and digits only.
     *
     * <p>Decomposing first is what makes {@code línea} match {@code linea}:
     * keeping accented characters meant a catalogue title never matched the
     * device filename, which silently cost that book its cover.
     */
    static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String decomposed = java.text.Normalizer.normalize(
                value, java.text.Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            if (Character.getType(c) == Character.NON_SPACING_MARK) {
                continue;
            }
            if (Character.isLetterOrDigit(c)) {
                out.append(Character.toLowerCase(c));
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------ actions

    private void openOnKindle(Row row) {
        // Switching documents is not destructive, but losing your place in a
        // book you did not mean to leave is still worth a confirmation.
        statusLabel.setText("checking the Kindle…");
        net.execute(() -> {
            dev.pageturner.core.KindleStatus current = null;
            try {
                current = KindleClient.status(kindleHost);
            } catch (Exception ignored) {
                // Unreachable Kindle is reported by the open attempt itself.
            }
            final dev.pageturner.core.KindleStatus state = current;
            ui.post(() -> {
                // Opening the book that is already open just re-lays it out and
                // flashes the screen, so treat it as a no-op.
                if (state != null && state.inBook && state.book.equals(row.path)) {
                    statusLabel.setText("Already open — " + state.title()
                            + ", page " + state.page + " of " + state.pages);
                    return;
                }
                if (state != null && state.inBook) {
                    new AlertDialog.Builder(this)
                            .setTitle("A book is already open")
                            .setMessage(state.title() + " — page " + state.page
                                    + " of " + state.pages + "\n\nOpen \"" + row.title
                                    + "\" instead?")
                            .setPositiveButton("Open", (d, w) -> doOpen(row))
                            .setNegativeButton("Cancel", (d, w) ->
                                    statusLabel.setText(""))
                            .show();
                } else {
                    doOpen(row);
                }
            });
        });
    }

    private void doOpen(Row row) {
        statusLabel.setText("opening " + row.title + "…");
        net.execute(() -> {
            String message;
            try {
                KindleClient.open(kindleHost, row.path);
                message = "opened " + row.title;
            } catch (Exception e) {
                message = "could not open: " + e.getMessage();
            }
            final String finalMessage = message;
            ui.post(() -> {
                statusLabel.setText(finalMessage);
                Toast.makeText(this, finalMessage, Toast.LENGTH_SHORT).show();
            });
        });
    }

    // ------------------------------------------------------------ adapter

    private final class LibraryAdapter extends BaseAdapter {

        private final List<Row> rows = new ArrayList<>();

        void setRows(List<Row> newRows) {
            rows.clear();
            rows.addAll(newRows);
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Row getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).isHeader ? TYPE_HEADER : TYPE_BOOK;
        }

        @Override
        public boolean isEnabled(int position) {
            return !rows.get(position).isHeader;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = rows.get(position);
            int pad = dp(16);

            if (row.isHeader) {
                TextView header = new TextView(LibraryActivity.this);
                header.setText(row.title);
                header.setTextColor(HEADER);
                header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                header.setTypeface(Typeface.DEFAULT_BOLD);
                header.setPadding(pad, dp(14), pad, dp(6));
                return header;
            }

            LinearLayout outer = new LinearLayout(LibraryActivity.this);
            outer.setPadding(pad, dp(3), pad, dp(3));

            LinearLayout box = new LinearLayout(LibraryActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(roundedCard(CARD, 10));
            box.setPadding(pad, dp(12), pad, dp(12));
            outer.addView(box);

            TextView title = new TextView(LibraryActivity.this);
            title.setText(row.title);
            title.setTextColor(TEXT);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            box.addView(title);

            if (row.subtitle != null && !row.subtitle.isEmpty()) {
                TextView subtitle = new TextView(LibraryActivity.this);
                subtitle.setText(row.subtitle);
                subtitle.setTextColor(MUTED);
                subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                if (row.showBadge) {
                    // The list has no cover to overlay, so the marker rides
                    // along with the subtitle instead of taking its own line.
                    subtitle.setTextColor(BADGE);
                }
                if (row.finished) {
                    subtitle.setText(subtitle.getText() + " · read");
                    subtitle.setTextColor(0xFF7FBF7F);
                }
                box.addView(subtitle);
            }

            if (row.percent >= 0) {
                box.addView(progressBar(row.percent));
            }
            return outer;
        }
    }

    /**
     * Cover grid. Headers are dropped: a grid has no full-width row to put them
     * in, and the subtitle already says whether a book is on the device.
     */
    private final class GridAdapter extends BaseAdapter {

        private final List<Row> rows = new ArrayList<>();

        void setRows(List<Row> all) {
            rows.clear();
            for (Row row : all) {
                if (!row.isHeader) {
                    rows.add(row);
                }
            }
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Row getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = rows.get(position);
            // Covers are portrait. A fixed height made them look square, so the
            // tile height follows the real column width at roughly 2:3.
            int coverHeight = Math.round(tileWidth() * 1.5f);

            LinearLayout box = new LinearLayout(LibraryActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);

            FrameLayout frame = new FrameLayout(LibraryActivity.this);
            frame.setBackground(roundedCard(CARD, 8));
            // Clipping to the outline gives the cover the same rounded corners.
            frame.setClipToOutline(true);

            ImageView image = new ImageView(LibraryActivity.this);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            frame.addView(image, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, coverHeight));

            // Stand-in while the cover loads, and the permanent look for books
            // the catalogue has no cover for.
            final TextView initial = new TextView(LibraryActivity.this);
            initial.setText(initialOf(row.title));
            initial.setTextColor(MUTED);
            initial.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
            initial.setGravity(Gravity.CENTER);
            frame.addView(initial, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, coverHeight));

            // Overlay instead of an extra text line: a badge row changed the
            // tile height and made the grid ragged.
            if (row.finished) {
                TextView read = new TextView(LibraryActivity.this);
                read.setText("READ");
                read.setTextColor(0xFF101010);
                read.setBackgroundColor(0xFF7FBF7F);
                read.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
                read.setTypeface(Typeface.DEFAULT_BOLD);
                read.setGravity(Gravity.CENTER);
                read.setPadding(dp(4), dp(2), dp(4), dp(2));
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.START);
                params.topMargin = dp(4);
                params.leftMargin = dp(4);
                frame.addView(read, params);
            }

            if (row.showBadge) {
                TextView banner = new TextView(LibraryActivity.this);
                banner.setText("IN CWA");
                banner.setTextColor(0xFFFFFFFF);
                banner.setBackgroundColor(0xCC101010);
                banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
                banner.setTypeface(Typeface.DEFAULT_BOLD);
                banner.setGravity(Gravity.CENTER);
                banner.setPadding(0, dp(2), 0, dp(2));
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM);
                frame.addView(banner, params);
            }

            box.addView(frame, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, coverHeight));

            // Fixed-height text block: a two-line title next to a one-line one
            // used to make tiles differ in height, which shifted the row.
            TextView title = new TextView(LibraryActivity.this);
            title.setText(row.title);
            title.setTextColor(TEXT);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            title.setMinLines(2);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setPadding(0, dp(4), 0, 0);
            box.addView(title);

            TextView subtitle = new TextView(LibraryActivity.this);
            subtitle.setText(row.subtitle == null ? "" : row.subtitle);
            subtitle.setTextColor(MUTED);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            subtitle.setSingleLine(true);
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(subtitle);

            if (!row.coverUrl.isEmpty() && coverLoader != null) {
                coverLoader.load(row.coverUrl, coverHeight, bitmap -> {
                    if (bitmap != null) {
                        image.setImageBitmap(bitmap);
                        initial.setVisibility(View.GONE);
                    }
                });
            }
            return box;
        }
    }

    /** Width of one grid column, so covers can be sized to a portrait ratio. */
    /** Rounded background used for cards and cover corners. */
    @SuppressWarnings("deprecation")
    private android.graphics.drawable.GradientDrawable roundedCard(int color, int radiusDp) {
        android.graphics.drawable.GradientDrawable shape =
                new android.graphics.drawable.GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radiusDp));
        return shape;
    }

    /** Thin reading-progress bar for rows that report a percentage. */
    private android.view.View progressBar(int percent) {
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        params.topMargin = dp(6);
        track.setLayoutParams(params);
        track.setBackground(roundedCard(0xFF2A2A30, 2));

        android.view.View filled = new android.view.View(this);
        filled.setBackground(roundedCard(0xFF7FBF7F, 2));
        int clamped = Math.max(0, Math.min(100, percent));
        track.addView(filled, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, clamped / 100f));
        android.view.View rest = new android.view.View(this);
        track.addView(rest, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, (100 - clamped) / 100f));
        return track;
    }

    private int tileWidth() {
        int columns = 3;
        int horizontalPadding = dp(16) * 2;
        int spacing = dp(8) * (columns - 1);
        int usable = getResources().getDisplayMetrics().widthPixels
                - horizontalPadding - spacing;
        return Math.max(dp(80), usable / columns);
    }

    private static String initialOf(String title) {
        if (title == null) {
            return "?";
        }
        for (int i = 0; i < title.length(); i++) {
            char c = title.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                return String.valueOf(Character.toUpperCase(c));
            }
        }
        return "?";
    }

    private static final class Row {
        final boolean isHeader;
        final String title;
        final String subtitle;
        final String path;
        final boolean onDevice;
        final String coverUrl;
        /** Only true when we actually know the book is absent from the device. */
        final boolean showBadge;
        /** KOReader marks this book finished. */
        final boolean finished;
        /** Reading percentage for the progress bar, or -1 when not applicable. */
        int percent;

        private Row(boolean isHeader, String title, String subtitle, String path,
                    boolean onDevice, String coverUrl, boolean showBadge,
                    boolean finished) {
            this.isHeader = isHeader;
            this.title = title;
            this.subtitle = subtitle;
            this.path = path;
            this.onDevice = onDevice;
            this.coverUrl = coverUrl == null ? "" : coverUrl;
            this.showBadge = showBadge;
            this.finished = finished;
            this.percent = -1;
        }

        static Row header(String text) {
            return new Row(true, text, "", "", false, "", false, false);
        }

        static Row book(String title, String subtitle, String path, boolean onDevice,
                        String coverUrl, boolean showBadge) {
            return new Row(false, title, subtitle, path, onDevice, coverUrl, showBadge, false);
        }

        static Row read(String title, String subtitle, String path, boolean onDevice,
                        String coverUrl) {
            return new Row(false, title, subtitle, path, onDevice, coverUrl, false, true);
        }

        static Row progress(String title, String subtitle, String path, int percent,
                            String coverUrl) {
            Row row = new Row(false, title, subtitle, path, true, coverUrl, false, false);
            return row.withPercent(percent);
        }

        private Row withPercent(int value) {
            this.percent = value;
            return this;
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

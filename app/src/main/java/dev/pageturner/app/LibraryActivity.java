package dev.pageturner.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.pageturner.core.BookEntry;
import dev.pageturner.core.KindleClient;
import dev.pageturner.core.PageMatcher;

/**
 * The library: what is on the Kindle, and what the catalogue has that the
 * Kindle does not.
 *
 * <p>The two sides disagree about names. CWA knows a title and an author; the
 * device knows a file name, and this library is not even consistent about the
 * order inside it ("El bosque oscuro - Liu Cixin" is title - author, while
 * "Daniel Suárez - Daemon" is author - title). So the author is taken from the
 * catalogue when a book matches, and never parsed out of the file name.
 *
 * <p>One list for both sources: a title that is only in CWA sits with its
 * series and carries a marker, because the reader is browsing one library, not
 * two. Rows lead with the cover and then show a title, an author, and a compact
 * series/state line. A filter over title, author and series narrows whatever is
 * on screen without another round trip. File paths are available behind the
 * Paths toggle rather than shown by default.
 */
public class LibraryActivity extends Activity {

    private static final String PREFS = "pageturn";
    private static final String KEY_IP = "kindle_ip";
    private static final String KEY_CWA_URL = "cwa_url";
    private static final String KEY_CWA_USER = "cwa_user";
    private static final String KEY_CWA_PASS = "cwa_pass";
    private static final String KEY_CF_ID = "cf_access_id";
    private static final String KEY_CF_SECRET = "cf_access_secret";
    private static final String KEY_BOOKORBIT_URL = "bookorbit_url";
    private static final String KEY_BOOKORBIT_USER = "bookorbit_user";
    private static final String KEY_BOOKORBIT_PASS = "bookorbit_pass";
    private static final String KEY_BOOKORBIT_API_KEY = "bookorbit_api_key";
    /** BookOrbit has one progress call per book, so the walk is bounded twice. */
    private static final int PROGRESS_THREADS = 6;
    private static final int PROGRESS_MAX_BOOKS = 200;
    /** Wall-clock ceiling for the progress walk; unfinished books count as unread. */
    private static final int PROGRESS_BUDGET_SECONDS = 60;
    private static final String KEY_SHOW_PATHS = "library_show_paths";
    private static final String KEY_GRID = "library_grid";
    private static final String KEY_SORT = "library_sort";
    private static final String KEY_COLLAPSED = "library_collapsed_sections";
    private static final int SORT_TITLE = 0;
    private static final int SORT_AUTHOR = 1;
    private static final int SORT_DATE = 2;
    private static final int SORT_SERIES = 3;

    private static final int BG = 0xFF111111;
    private static final int CARD = 0xFF1C1C20;
    private static final int TEXT = 0xFFEEEEEE;
    private static final int MUTED = 0xFF888888;
    private static final int HEADER = 0xFF9BB4D0;
    /** Audiobook state, distinct from the device and reading colours. */
    private static final int AUDIO = 0xFFB48CE8;

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_BOOK = 1;

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    /** Audio transfers run separately so one download never freezes the library. */
    private final ExecutorService downloads = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private String kindleHost;
    private boolean showPaths;
    private boolean gridMode;
    private int sortMode;
    /** Section labels the reader has collapsed; keys are the label text. */
    private java.util.Set<String> collapsedSections = new java.util.HashSet<>();
    private CoverLoader coverLoader;
    /** Shelf rows come from CWA even when the catalogue backend is BookOrbit. */
    private CoverLoader cwaCoverLoader;

    /** Raw results, kept so the Paths toggle never triggers a network call. */
    private List<BookEntry> installed;
    private List<CwaClient.CwaBook> catalog;
    private List<CwaClient.CwaBook> catalogMissing;
    private List<dev.pageturner.core.ProgressEntry> progressEntries;
    /** Series/index/pubdate by normalised title; empty when meta is unreachable. */
    private java.util.Map<String, CwaClient.MetaEntry> metaByTitle = new java.util.HashMap<>();
    /** Last published audiobook index; null when it was never available. */
    private List<AudiobookCatalog.Entry> audiobooks;
    /** True only when the Kindle answered the refresh that produced installed. */
    private boolean deviceAnswered;
    /** One audio download at a time; the UI reads these on the main thread. */
    private boolean downloadingAudiobook;
    private String downloadingTitle;
    private int reportedDownloadPercent = -2;

    private TextView statusLabel;
    private LibraryAdapter adapter;
    private GridAdapter gridAdapter;
    private ListView listView;
    private GridView gridView;
    /** Only built when the current ordering has section labels. */
    private ScrollView groupedGrid;
    private LinearLayout groupedContainer;
    /** True when the current rows carry section labels and belong in the grouped grid. */
    private boolean groupedActive;
    /** Last rows handed to the grid, so it can be built when Grid mode is toggled on. */
    private List<Row> gridRows = new ArrayList<>();
    private Button pathsButton;
    private Button sortButton;
    private Button viewButton;
    private TextView shelvesButton;
    private EditText searchField;
    /** Shown over the list area when a query matches nothing. */
    private TextView emptyLabel;

    /**
     * Raw filter text, and its normalised form.
     *
     * <p>Kept here rather than read back from the field on every render: renders
     * also happen from network callbacks, rotation and section toggles, and the
     * field must agree with what is on screen in all of them.
     */
    private String query = "";
    private String queryNorm = "";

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
        // Copied out of prefs: getStringSet returns a live set that must not be
        // mutated, and the toggle needs a set it owns.
        java.util.Set<String> storedCollapsed = prefs.getStringSet(KEY_COLLAPSED, null);
        if (storedCollapsed != null) {
            collapsedSections.addAll(storedCollapsed);
        }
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
        shutdownCoverLoaders();
        String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        String cwaUser = prefs.getString(KEY_CWA_USER, "");
        String cwaPass = prefs.getString(KEY_CWA_PASS, "");
        if (isBookOrbit()) {
            String orbitUrl = prefs.getString(KEY_BOOKORBIT_URL, "");
            String orbitUser = prefs.getString(KEY_BOOKORBIT_USER, "");
            coverLoader = new CoverLoader(getCacheDir(),
                    LibraryBackend.BOOKORBIT + "\n" + orbitUrl + "\n" + orbitUser,
                    orbitUser, prefs.getString(KEY_BOOKORBIT_PASS, ""));
            cwaCoverLoader = new CoverLoader(getCacheDir(),
                    LibraryBackend.CWA + "\n" + cwaUrl + "\n" + cwaUser,
                    cwaUser, cwaPass);
        } else {
            coverLoader = new CoverLoader(getCacheDir(),
                    LibraryBackend.CWA + "\n" + cwaUrl + "\n" + cwaUser,
                    cwaUser, cwaPass);
            cwaCoverLoader = null;
        }
    }

    private void shutdownCoverLoaders() {
        if (coverLoader != null) {
            coverLoader.shutdown();
            coverLoader = null;
        }
        if (cwaCoverLoader != null) {
            cwaCoverLoader.shutdown();
            cwaCoverLoader = null;
        }
    }

    /** Shelf rows are always CWA; every other row uses the active backend. */
    private CoverLoader coverLoaderForView() {
        return shelfBooks != null && cwaCoverLoader != null ? cwaCoverLoader : coverLoader;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        net.shutdownNow();
        downloads.shutdownNow();
        shutdownCoverLoaders();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // The manifest absorbs rotations, so the activity is not recreated and
        // the grouped grid has to pick up its landscape column count by hand.
        renderRows();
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
        shelvesButton.setText("Shelves");
        shelvesButton.setTextColor(HEADER);
        shelvesButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shelvesButton.setPadding(dp(8), dp(8), dp(8), dp(8));
        // Shelves is the only browsing CWA offers that sorting cannot express,
        // so it goes straight to the shelf list instead of a menu that also
        // offered author and series indexes the sort control now covers.
        shelvesButton.setOnClickListener(v -> showShelves());

        header.addView(shelvesButton);
        header.addView(settings);

        root.addView(header);

        // The filter gets its own line: sharing the title row would leave it
        // narrower than its hint at 360 dp, and sharing the controls row would
        // push one of the three buttons off the edge.
        searchField = Ui.textField(this, "Search title, author or series");
        searchField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyQuery(s == null ? "" : s.toString());
            }
        });
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchParams.leftMargin = pad;
        searchParams.rightMargin = pad;
        searchParams.bottomMargin = dp(6);
        root.addView(searchField, searchParams);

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

        groupedGrid = new ScrollView(this);
        groupedContainer = new LinearLayout(this);
        groupedContainer.setOrientation(LinearLayout.VERTICAL);
        // No horizontal padding: the tiles must keep the width they have inside
        // the GridView, which runs edge to edge. Headers keep their own inset.
        groupedContainer.setPadding(0, 0, 0, dp(16));
        groupedGrid.addView(groupedContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // One container for the three presentations, so the empty-result line
        // can sit over whichever of them is visible without three copies of it.
        FrameLayout content = new FrameLayout(this);
        content.addView(listView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(gridView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(groupedGrid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyLabel = Ui.label(this, "No matches");
        emptyLabel.setPadding(pad, dp(24), pad, dp(24));
        emptyLabel.setVisibility(View.GONE);
        content.addView(emptyLabel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        updateViewMode();
        return root;
    }

    /** Records the filter and repaints. An unchanged query is a no-op. */
    private void applyQuery(String raw) {
        String next = raw == null ? "" : raw.trim();
        if (next.equals(query)) {
            return;
        }
        query = next;
        // Normalising once per keystroke, not once per book: normalize() drops
        // accents and spacing, which is what makes "linea" find "Línea".
        queryNorm = normalize(next);
        renderRows();
    }

    private boolean queryActive() {
        return !query.isEmpty();
    }

    /**
     * Case- and accent-insensitive containment over the three fields a reader
     * can search by. Series is the row's own tag ("Dune #3"), so a query for
     * "dune" finds the whole shelf without a separate series lookup.
     */
    private boolean matchesQuery(String title, String author, String series) {
        if (!queryActive()) {
            return true;
        }
        // A query with no letters or digits ("..") normalises to nothing; every
        // title trivially contains "", so it must be answered as no match
        // instead of as "show everything while the field says otherwise".
        if (queryNorm.isEmpty()) {
            return false;
        }
        return normalize(title).contains(queryNorm)
                || normalize(author).contains(queryNorm)
                || normalize(series).contains(queryNorm);
    }

    private List<CwaClient.CwaBook> filterCatalog(List<CwaClient.CwaBook> books) {
        if (!queryActive()) {
            return books;
        }
        List<CwaClient.CwaBook> out = new ArrayList<>();
        for (CwaClient.CwaBook book : books) {
            if (matchesQuery(book.title, book.author, seriesTag(book.title))) {
                out.add(book);
            }
        }
        return out;
    }

    private List<Row> filterRows(List<Row> rows) {
        if (!queryActive()) {
            return rows;
        }
        List<Row> out = new ArrayList<>();
        for (Row row : rows) {
            if (matchesQuery(row.title, row.author, row.series)) {
                out.add(row);
            }
        }
        return out;
    }

    /** Long-press menu: what can be done to this row. */
    private void showActions(Row row) {
        if (row == null || row.isHeader) {
            return;
        }
        boolean hasAudiobookAction = !row.audiobookSlug.isEmpty()
                && (row.audiobookOnPhone || row.audiobook != null);
        if (!row.onDevice && !hasAudiobookAction) {
            // Only one thing a catalogue-only book can do, so ask directly
            // instead of showing a one-item menu.
            confirmDownload(row);
            return;
        }
        List<String> actions = new ArrayList<>();
        if (row.onDevice) {
            actions.add("Open");
            actions.add("Delete from Kindle");
        } else {
            actions.add("Download to Kindle");
        }
        if (row.audiobookOnPhone) {
            actions.add("Delete audiobook from phone");
        } else if (row.audiobook != null) {
            actions.add("Download audiobook to phone");
        }
        String[] items = actions.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(row.title)
                .setItems(items, (dialog, which) -> onRowAction(row, items[which]))
                .show();
    }

    private void onRowAction(Row row, String action) {
        switch (action) {
            case "Open":
                openOnKindle(row);
                break;
            case "Delete from Kindle":
                confirmDelete(row);
                break;
            case "Download to Kindle":
                confirmDownload(row);
                break;
            case "Download audiobook to phone":
                startAudiobookDownload(row.audiobook);
                break;
            case "Delete audiobook from phone":
                confirmDeleteAudiobook(row.title, row.audiobookSlug);
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------- phone audio

    /** Starts a phone download, asking for a voice when several are published. */
    private void startAudiobookDownload(AudiobookCatalog.Entry entry) {
        if (entry == null) {
            return;
        }
        if (downloadingAudiobook) {
            Toast.makeText(this, "An audiobook download is already running",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (entry.renders.size() > 1) {
            showAudiobookRenderChooser(entry);
            return;
        }
        downloadAudiobookRender(entry, entry.current());
    }

    /**
     * Offers the retained renders of a book, current first. Mirrors the
     * read-along chooser so choosing a voice behaves the same in both places.
     */
    private void showAudiobookRenderChooser(AudiobookCatalog.Entry entry) {
        final List<AudiobookCatalog.Render> renders = new ArrayList<>(entry.renders);
        renders.sort((a, b) -> Boolean.compare(b.current, a.current));
        String[] labels = new String[renders.size()];
        for (int i = 0; i < renders.size(); i++) {
            labels[i] = renders.get(i).label();
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose a voice")
                .setItems(labels, (dialog, which) ->
                        downloadAudiobookRender(entry, renders.get(which)))
                .setPositiveButton("Download current",
                        (dialog, which) -> downloadAudiobookRender(entry, entry.current()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Downloads one render into {@code audiobooks/<slug>/} without touching
     * the Kindle. Failure removes the created folder so no half audiobook
     * looks like a complete one.
     */
    private void downloadAudiobookRender(AudiobookCatalog.Entry entry,
                                         AudiobookCatalog.Render render) {
        if (entry == null || downloadingAudiobook) {
            return;
        }
        final File dir = AudiobookCatalog.localDir(getFilesDir(), entry.slug);
        if (dir == null) {
            setStatus("Download failed: bad audiobook slug", true);
            return;
        }
        final String renderId = render == null || render.current ? "" : render.id;
        final String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        final String cfId = prefs.getString(KEY_CF_ID, "");
        final String cfSecret = prefs.getString(KEY_CF_SECRET, "");
        final String title = entry.title.isEmpty() ? entry.slug : entry.title;
        downloadingAudiobook = true;
        downloadingTitle = title;
        reportedDownloadPercent = -2;
        setStatus("Downloading " + title + "…", false);
        downloads.execute(() -> {
            String error = null;
            try {
                AudiobookCatalog.download(cwaUrl, cfId, cfSecret, entry.slug, renderId,
                        dir, this::onAudiobookDownloadProgress);
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (error != null) {
                deleteTree(dir);
            }
            final String finalError = error;
            ui.post(() -> {
                downloadingAudiobook = false;
                downloadingTitle = null;
                if (finalError != null) {
                    setStatus("Download failed: " + finalError, true);
                    Toast.makeText(this, "Download failed: " + finalError,
                            Toast.LENGTH_LONG).show();
                } else {
                    setStatus("Downloaded " + title + " to phone", false);
                    Toast.makeText(this, "Downloaded " + title + " to phone",
                            Toast.LENGTH_SHORT).show();
                }
                renderRows();
            });
        });
    }

    /**
     * Runs on the download executor once per chunk. Only a changed whole
     * percent is posted, so a large file cannot flood the main thread.
     */
    private void onAudiobookDownloadProgress(long done, long total) {
        int percent = total <= 0 ? -1 : (int) Math.min(100, (done * 100) / total);
        if (percent == reportedDownloadPercent) {
            return;
        }
        reportedDownloadPercent = percent;
        ui.post(() -> showAudiobookProgress(percent, done, total));
    }

    private void showAudiobookProgress(int percent, long done, long total) {
        if (!downloadingAudiobook) {
            return;
        }
        String title = downloadingTitle == null ? "audiobook" : downloadingTitle;
        statusLabel.setTextColor(MUTED);
        if (percent < 0) {
            // No Content-Length: bytes so far, with no invented percentage.
            statusLabel.setText("Downloading " + title + "… " + mbLabel(done));
            return;
        }
        statusLabel.setText("Downloading " + title + " " + percent + "% ("
                + mbLabel(done) + " of " + mbLabel(total) + ")");
    }

    private void confirmDeleteAudiobook(String title, String slug) {
        if (slug == null || slug.isEmpty()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Delete audiobook from phone")
                .setMessage(title + "\n\nRemoves the downloaded audiobook from this phone. "
                        + "The Kindle file and the catalogue copy are untouched.")
                .setPositiveButton("Delete", (dialog, which) ->
                        deleteAudiobookFromPhone(title, slug))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Removes only the local folder; works while the Kindle is offline.
     * Runs on the audio executor so a refresh blocked on a Kindle timeout
     * never delays the delete.
     */
    private void deleteAudiobookFromPhone(String title, String slug) {
        if (downloadingAudiobook) {
            Toast.makeText(this, "An audiobook download is already running",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final File dir = AudiobookCatalog.localDir(getFilesDir(), slug);
        if (dir == null) {
            setStatus("Delete failed: bad audiobook slug", true);
            return;
        }
        setStatus("Deleting audiobook\u2026", false);
        downloads.execute(() -> {
            final String error = deleteTree(dir);
            ui.post(() -> {
                if (error != null) {
                    setStatus("Delete failed: " + error, true);
                    Toast.makeText(this, "Delete failed: " + error,
                            Toast.LENGTH_LONG).show();
                } else {
                    setStatus("Deleted audiobook for " + title, false);
                    Toast.makeText(this, "Deleted audiobook for " + title,
                            Toast.LENGTH_SHORT).show();
                }
                renderRows();
            });
        });
    }

    /** Deletes a file or a directory tree; returns what failed, or null. */
    private static String deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                String error = deleteTree(child);
                if (error != null) {
                    return error;
                }
            }
        }
        return file.delete() || !file.exists() ? null : "could not delete " + file.getName();
    }

    private static String mbLabel(long bytes) {
        if (bytes <= 0) {
            return "0 MB";
        }
        return Math.max(1, Math.round(bytes / 1_000_000.0)) + " MB";
    }

    private void confirmDownload(Row row) {
        final String filename = downloadFileName(row.title, row.author);
        new AlertDialog.Builder(this)
                .setTitle("Download to Kindle")
                .setMessage(row.title + "\n\nSaved as \"" + filename + "\".\n\n"
                        + "The Kindle pulls it from the library server over its own connection.")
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
                        + "device. The library copy is untouched and it can be downloaded again.")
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

    /**
     * Fallback name the Kindle uses when the server sends no Content-Disposition.
     * It follows Calibre's `Title - FirstAuthor.epub` convention so delivery
     * converges with the device's existing library files.
     */
    static String downloadFileName(String title, String author) {
        String cleanTitle = safeFileName(title);
        String cleaned = author == null ? "" : author.trim();
        if (!cleaned.isEmpty()) {
            int comma = cleaned.indexOf(',');
            if (comma > 0) {
                cleaned = cleaned.substring(0, comma).trim();
            }
            if (!cleaned.isEmpty()) {
                return cleanTitle + " - " + safeFileName(cleaned) + ".epub";
            }
        }
        return cleanTitle + ".epub";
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
            Toast.makeText(this, "not on the device yet — sync from " + backendName(),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void updateViewMode() {
        if (viewButton != null) {
            viewButton.setText(gridMode ? "View: Grid" : "View: List");
        }
        // Built lazily: toggling Grid on after a list render must not show an
        // empty scroll view just because the content was skipped while hidden.
        if (gridMode && groupedActive && groupedContainer != null
                && groupedContainer.getChildCount() == 0) {
            buildGroupedGrid(gridRows);
        }
        boolean grouped = gridMode && groupedActive;
        if (listView != null) {
            listView.setVisibility(gridMode ? View.GONE : View.VISIBLE);
        }
        if (gridView != null) {
            gridView.setVisibility(gridMode && !grouped ? View.VISIBLE : View.GONE);
        }
        if (groupedGrid != null) {
            groupedGrid.setVisibility(grouped ? View.VISIBLE : View.GONE);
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

    /**
     * The one browsing entry point: CWA's own shelves.
     *
     * <p>The author and series indexes that used to sit behind a Browse menu are
     * gone. Both are orderings this screen already provides, with headers that
     * group them, so the menu was a second route to the same books.
     */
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
            shelvesButton.setText(shelfBooks == null ? "Shelves" : "All books");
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

    // ----------------------------------------------------------- audiobooks

    /**
     * Attaches published-audiobook and on-phone state to one row.
     *
     * <p>A row with a Kindle path matches the index by exact slug; a
     * catalogue-only row by folded title and author. On-phone presence is
     * always read from disk, so a local folder stays visible and deletable
     * even when the index is unavailable.
     */
    private void attachAudiobook(Row row, boolean deviceFile) {
        AudiobookCatalog.Entry entry;
        String slug;
        if (deviceFile) {
            String pathSlug = PageMatcher.slugFor(row.path);
            entry = matchAudiobookBySlug(pathSlug);
            slug = entry != null ? entry.slug : pathSlug;
        } else {
            entry = matchAudiobookByTitleAndAuthor(row.title, row.author);
            slug = entry == null ? "" : entry.slug;
        }
        boolean onPhone = audiobookOnPhone(slug);
        if (!onPhone && entry == null) {
            // Without a published entry the row only has audiobook state when
            // a complete local folder proves it is on this phone.
            slug = "";
        }
        row.audiobook = entry;
        row.audiobookSlug = slug == null ? "" : slug;
        row.audiobookOnPhone = onPhone;
    }

    private AudiobookCatalog.Entry matchAudiobookBySlug(String slug) {
        if (audiobooks == null || slug == null || slug.isEmpty()) {
            return null;
        }
        for (AudiobookCatalog.Entry entry : audiobooks) {
            if (slug.equals(entry.slug)) {
                return entry;
            }
        }
        return null;
    }

    /** Catalogue-only matching: folded title and author, only when unambiguous. */
    private AudiobookCatalog.Entry matchAudiobookByTitleAndAuthor(String title, String author) {
        if (audiobooks == null) {
            return null;
        }
        String wantTitle = normalize(title);
        if (wantTitle.isEmpty()) {
            return null;
        }
        String wantAuthor = normalize(author);
        AudiobookCatalog.Entry match = null;
        for (AudiobookCatalog.Entry entry : audiobooks) {
            if (!wantTitle.equals(normalize(entry.title))) {
                continue;
            }
            if (!wantAuthor.equals(normalize(entry.author))) {
                continue;
            }
            if (match != null) {
                // More than one entry claims this title and author: never guess.
                return null;
            }
            match = entry;
        }
        return match;
    }

    private boolean audiobookOnPhone(String slug) {
        return AudiobookCatalog.isLocalComplete(
                AudiobookCatalog.localDir(getFilesDir(), slug));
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
        return LibraryBackend.activeKey(prefs);
    }

    private boolean isBookOrbit() {
        return LibraryBackend.isBookOrbit(prefs);
    }

    private String backendName() {
        return LibraryBackend.name(prefs);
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
            final Outcome outcome = fetch(
                    cached == null ? null : cached.installed,
                    cached == null ? null : cached.audiobooks,
                    cached == null ? null : cached.progress,
                    partial -> ui.post(() -> {
                        if (generation != loadGeneration) {
                            return;
                        }
                        applyOutcome(partial, cached != null);
                    }));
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
        final List<AudiobookCatalog.Entry> previousAudio =
                audiobooks == null ? null : new ArrayList<>(audiobooks);
        final List<dev.pageturner.core.ProgressEntry> previousProgress =
                progressEntries == null ? null : new ArrayList<>(progressEntries);

        net.execute(() -> {
            final Outcome outcome = fetch(previous, previousAudio, previousProgress,
                    partial -> ui.post(() -> {
                        if (generation != loadGeneration) {
                            return;
                        }
                        applyOutcome(partial, false);
                    }));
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
        audiobooks = cached.audiobooks;
        // The saved list is last-known device data, not a current answer: no
        // "Not on Kindle" verdict may be derived from it until the Kindle
        // answers this refresh.
        deviceAnswered = false;
        renderedHash = LibraryCache.create(installed, catalog, catalogMissing,
                progressEntries, metaByTitle, audiobooks, deviceAnswered).hash;
        setStatus("Showing saved library \u00B7 updating\u2026", false);
        renderRows();
    }

    private void applyOutcome(Outcome outcome, boolean hadCache) {
        boolean catalogueFailed = outcome.catalogError != null;
        boolean showingSomething = installed != null || catalog != null;

        if (catalogueFailed && showingSomething) {
            // A failed catalogue refresh must not wipe a list that is still
            // useful, but the current Kindle and audiobook probes still apply.
            if (outcome.deviceAnswered) {
                installed = outcome.books;
                if (catalog != null) {
                    catalogMissing = missingFrom(installed, catalog);
                }
            }
            if (outcome.audiobooks != null) {
                audiobooks = outcome.audiobooks;
            }
            deviceAnswered = outcome.deviceAnswered;
            setStatus(outcome.note, true);
            String displayHash = LibraryCache.create(installed, catalog, catalogMissing,
                    progressEntries, metaByTitle, audiobooks, deviceAnswered).hash;
            if (!displayHash.equals(renderedHash)) {
                renderRows();
                renderedHash = displayHash;
            }
            return;
        }

        installed = outcome.books;
        catalog = outcome.catalog;
        catalogMissing = outcome.missing;
        progressEntries = outcome.progress;
        metaByTitle = outcome.meta;
        audiobooks = outcome.audiobooks;
        deviceAnswered = outcome.deviceAnswered;
        setStatus(outcome.note, catalogueFailed);

        String displayHash = LibraryCache.create(installed, catalog, catalogMissing,
                progressEntries, metaByTitle, audiobooks, deviceAnswered).hash;
        boolean changed = !displayHash.equals(renderedHash);
        if (changed) {
            // Only a real content change re-renders: re-rendering an identical
            // list would reset the scroll position and the selection.
            renderRows();
            renderedHash = displayHash;
        }
        if (outcome.state != null && outcome.state.hasData() && (changed || !hadCache)) {
            LibraryCache.write(getFilesDir(), loadedKey, outcome.state,
                    LibraryBackend.configuredKeys(prefs));
        }
    }

    /**
     * One network pass. Runs off the UI thread and returns everything the
     * screen needs, so the apply step can be a single quick edit.
     */
    private Outcome fetch(List<BookEntry> previousInstalled,
                          List<AudiobookCatalog.Entry> previousAudiobooks,
                          List<dev.pageturner.core.ProgressEntry> previousProgress,
                          java.util.function.Consumer<Outcome> onCatalogueReady) {
        final String host = prefs.getString(KEY_IP, null);
        final String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        final String cwaUser = prefs.getString(KEY_CWA_USER, "");
        final String cwaPass = prefs.getString(KEY_CWA_PASS, "");
        final String cfId = prefs.getString(KEY_CF_ID, "");
        final String cfSecret = prefs.getString(KEY_CF_SECRET, "");
        final boolean bookOrbit = isBookOrbit();
        final String orbitUrl = prefs.getString(KEY_BOOKORBIT_URL, "");
        final String orbitUser = prefs.getString(KEY_BOOKORBIT_USER, "");
        final String orbitPass = prefs.getString(KEY_BOOKORBIT_PASS, "");
        final String orbitKey = prefs.getString(KEY_BOOKORBIT_API_KEY, "");

        Outcome out = new Outcome();
        List<BookEntry> books = null;
        List<CwaClient.CwaBook> catalogue = null;
        List<CwaClient.CwaBook> missing = null;
        List<AudiobookCatalog.Entry> audiobooks = null;
        String audiobookError = null;
        String kindleError = null;

        java.util.Map<String, CwaClient.MetaEntry> meta = new java.util.HashMap<>();
        // The BookOrbit entries are kept as fetched only long enough to read the
        // series and the book id; every consumer downstream takes CwaBook.
        List<BookOrbitClient.Book> orbitBooks = null;
        java.util.Map<String, Integer> orbitIds = new java.util.HashMap<>();
        if (bookOrbit) {
            if (!orbitUrl.isEmpty()) {
                try {
                    orbitBooks = BookOrbitClient.fetchCatalog(orbitUrl, orbitUser, orbitPass);
                    catalogue = new ArrayList<>(orbitBooks.size());
                    for (BookOrbitClient.Book book : orbitBooks) {
                        catalogue.add(new CwaClient.CwaBook(book.title, book.author,
                                book.acquisitionHref, book.coverHref, book.updated));
                        orbitIds.put(normalize(book.title), book.bookId);
                    }
                } catch (Exception e) {
                    out.catalogError = e.getMessage();
                }
            }
        } else {
            // CWA still owns series and publication date. Its kosync position
            // is frozen since the BookOrbit cutover and is not read as progress.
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
        }

        // The audiobook index is independent of the library backend and of the
        // Kindle: a missing URL/token or a failed fetch never fails the refresh.
        if (cwaUrl.isEmpty()) {
            audiobookError = "CWA not configured";
        } else if (cfId == null || cfId.isEmpty()) {
            audiobookError = "Access token not configured";
        } else {
            try {
                audiobooks = AudiobookCatalog.fetch(cwaUrl, cfId, cfSecret);
            } catch (Exception e) {
                audiobookError = e.getMessage();
            }
        }
        if (audiobooks == null && previousAudiobooks != null) {
            // Offline is not empty: keep the last known audiobook states so a
            // failed refresh does not strip audiobook marks from the rows.
            audiobooks = previousAudiobooks;
        }

        // Publish the catalogue and audiobook results before probing the
        // Kindle: a sleeping device can take its full timeout to answer, and the
        // refresh must not wait that long to show what the servers returned.
        if (onCatalogueReady != null) {
            Outcome early = new Outcome();
            early.books = previousInstalled;
            early.catalog = catalogue;
            early.missing = catalogue == null ? null
                    : missingFrom(previousInstalled, catalogue);
            early.progress = previousProgress;
            early.meta = new java.util.HashMap<>(meta);
            early.audiobooks = audiobooks;
            early.deviceAnswered = false;
            early.catalogError = out.catalogError;
            early.note = catalogueNote(
                    host == null ? "no Kindle selected" : "checking Kindle\u2026",
                    catalogue, bookOrbit, out.catalogError, cfId, early.meta.size(),
                    audiobooks, audiobookError);
            early.state = LibraryCache.create(early.books, early.catalog, early.missing,
                    early.progress, early.meta, early.audiobooks, false);
            onCatalogueReady.accept(early);
        }

        // Independent sources: a sleeping Kindle must not hide the catalogue,
        // and a broken catalogue must not hide the device.
        if (host != null) {
            try {
                books = booksOnly(KindleClient.installed(host));
            } catch (Exception e) {
                kindleError = e.getMessage();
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
            missing = missingFrom(books, catalogue);
        }

        OrbitPositions orbitPositions = new OrbitPositions();
        if (orbitBooks != null) {
            // BookOrbit needs no second call for series: the OPDS entry carries
            // it. Positions do cost one request per book, so only the books the
            // device actually has are asked for.
            if (books != null) {
                orbitPositions = fetchOrbitPositions(
                        books, catalogue, orbitIds, orbitUrl, orbitKey);
            }
            java.util.Map<Integer, Integer> positions = orbitPositions.positions;
            for (BookOrbitClient.Book book : orbitBooks) {
                Integer position = positions.get(orbitIds.get(normalize(book.title)));
                meta.put(normalize(book.title), new CwaClient.MetaEntry(
                        book.title,
                        book.author,
                        book.series,
                        "",
                        book.seriesIndex == null ? 0.0 : book.seriesIndex,
                        position,
                        null));
            }
        }

        String deviceText;
        if (deviceAnswered) {
            deviceText = books.size() + " on device";
        } else if (host == null) {
            deviceText = "no Kindle selected";
        } else {
            deviceText = "Kindle offline";
        }
        String note = catalogueNote(deviceText, catalogue, bookOrbit, out.catalogError,
                cfId, meta.size(), audiobooks, audiobookError);
        if (kindleError != null && catalogue == null) {
            note += " (" + kindleError + ")";
        }
        if (orbitPositions.error != null) {
            note += " \u00B7 progress unavailable: " + orbitPositions.error;
        }

        // Only BookOrbit owns reading progress; CWA's frozen position is ignored.
        List<dev.pageturner.core.ProgressEntry> progress = null;
        if (bookOrbit && books != null && catalogue != null) {
            java.util.Map<String, dev.pageturner.core.ProgressEntry> previousByPath =
                    new java.util.HashMap<>();
            if (previousProgress != null) {
                for (dev.pageturner.core.ProgressEntry entry : previousProgress) {
                    previousByPath.put(entry.path, entry);
                }
            }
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
                    continue;
                }
                Integer id = match == null ? null : orbitIds.get(normalize(match.title));
                if (id != null && orbitPositions.failedIds.contains(id)) {
                    dev.pageturner.core.ProgressEntry previous =
                            previousByPath.get(deviceBook.path);
                    if (previous != null) {
                        // A failed request keeps the last known position instead
                        // of making the book look unread.
                        progress.add(previous);
                    }
                }
            }
        }

        out.books = books;
        out.catalog = catalogue;
        out.missing = missing;
        out.progress = progress;
        out.meta = meta;
        out.audiobooks = audiobooks;
        out.deviceAnswered = deviceAnswered;
        out.note = note;
        out.state = LibraryCache.create(books, catalogue, missing, progress, meta,
                audiobooks, deviceAnswered);
        return out;
    }

    /**
     * Status line for everything the refresh learned besides the device
     * answer itself. Shared by the early (catalogue-only) and final outcomes
     * so both read the same way.
     */
    private static String catalogueNote(String deviceText, List<CwaClient.CwaBook> catalogue,
                                        boolean bookOrbit, String catalogError, String cfId,
                                        int metaSize,
                                        List<AudiobookCatalog.Entry> audiobooks,
                                        String audiobookError) {
        StringBuilder note = new StringBuilder(deviceText);
        // Only surface this when it is actionable: series sorting needs the
        // metadata, so silently missing it would look like a broken sort.
        if (metaSize == 0 && catalogue != null && !bookOrbit
                && cfId != null && !cfId.isEmpty()) {
            note.append(" \u00B7 no series metadata");
        }
        if (catalogue != null) {
            note.append(" \u00B7 ").append(catalogue.size()).append(" in catalogue");
        } else if (catalogError != null) {
            note.append(" \u00B7 catalogue unavailable: ").append(catalogError);
        } else {
            note.append(bookOrbit
                    ? " \u00B7 BookOrbit not configured" : " \u00B7 CWA not configured");
        }
        if (audiobookError != null) {
            // Keep cached rows usable, but still say this refresh could not
            // confirm the audiobook catalogue.
            note.append(" \u00B7 audiobooks unavailable: ").append(audiobookError);
        } else if (audiobooks != null) {
            note.append(" \u00B7 ").append(audiobooks.size())
                    .append(audiobooks.size() == 1 ? " audiobook" : " audiobooks");
        } else {
            note.append(" \u00B7 audiobooks unavailable");
        }
        return note.toString();
    }

    /**
     * Catalogue books that do not resolve to any device file.
     *
     * <p>A catalogue title counts as installed only if some device file
     * resolves to it as its best match. Checking the other direction made
     * short titles ("Dune") claim the whole series.
     */
    private static List<CwaClient.CwaBook> missingFrom(List<BookEntry> books,
                                                      List<CwaClient.CwaBook> catalogue) {
        java.util.Set<CwaClient.CwaBook> matched = new java.util.HashSet<>();
        if (books != null) {
            for (BookEntry book : books) {
                CwaClient.CwaBook match = bestMatch(book, catalogue);
                if (match != null) {
                    matched.add(match);
                }
            }
        }
        List<CwaClient.CwaBook> missing = new ArrayList<>();
        for (CwaClient.CwaBook book : catalogue) {
            if (books == null || !matched.contains(book)) {
                missing.add(book);
            }
        }
        return missing;
    }

    /** Result of one bounded progress walk, including which books failed. */
    private static final class OrbitPositions {
        final java.util.Map<Integer, Integer> positions = new java.util.HashMap<>();
        final java.util.Set<Integer> failedIds =
                java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        String error;
    }

    /**
     * Reading progress for the books the device has, one request per book.
     *
     * <p>BookOrbit publishes KOReader positions one book at a time, with no bulk
     * endpoint, so this is the expensive part of a refresh. Three things keep it
     * bounded: only books that resolved to a catalogue entry are asked for, at
     * most {@link #PROGRESS_MAX_BOOKS} of them, and a fixed pool of
     * {@link #PROGRESS_THREADS} means a full device is a handful of round trips
     * rather than a hundred serialised ones.
     *
     * <p>A 401/403 is reported instead of looking like a library with no
     * progress, and any failed book is marked so the caller can keep its last
     * cached position.
     *
     * @return rounded percentages keyed by BookOrbit book id, plus failures
     */
    private static OrbitPositions fetchOrbitPositions(
            List<BookEntry> books, List<CwaClient.CwaBook> catalogue,
            java.util.Map<String, Integer> bookIds, String url, String apiKey) {
        OrbitPositions result = new OrbitPositions();
        if (books == null || catalogue == null || catalogue.isEmpty() || bookIds.isEmpty()) {
            return result;
        }

        java.util.Set<Integer> wanted = new java.util.LinkedHashSet<>();
        for (BookEntry deviceBook : books) {
            CwaClient.CwaBook match = bestMatch(deviceBook, catalogue);
            Integer id = match == null ? null : bookIds.get(normalize(match.title));
            if (id != null) {
                wanted.add(id);
            }
            if (wanted.size() >= PROGRESS_MAX_BOOKS) {
                break;
            }
        }
        if (wanted.isEmpty()) {
            return result;
        }

        List<Integer> ordered = new ArrayList<>(wanted);
        java.util.concurrent.atomic.AtomicBoolean answered =
                new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<BookOrbitClient.AuthException> authError =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> otherError =
                new java.util.concurrent.atomic.AtomicReference<>();
        List<java.util.concurrent.Callable<Double>> tasks = new ArrayList<>(ordered.size());
        for (final Integer id : ordered) {
            tasks.add(() -> {
                try {
                    Double percent = BookOrbitClient.fetchProgress(url, apiKey, id);
                    answered.set(true);
                    return percent;
                } catch (BookOrbitClient.AuthException e) {
                    authError.compareAndSet(null, e);
                    result.failedIds.add(id);
                    return null;
                } catch (Exception e) {
                    result.failedIds.add(id);
                    if (otherError.get() == null) {
                        otherError.set(e.getMessage());
                    }
                    return null;
                }
            });
        }

        ExecutorService pool = Executors.newFixedThreadPool(PROGRESS_THREADS);
        List<java.util.concurrent.Future<Double>> futures;
        try {
            futures = pool.invokeAll(tasks, PROGRESS_BUDGET_SECONDS,
                    java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result.error = "interrupted";
            return result;
        } finally {
            pool.shutdownNow();
        }

        for (int i = 0; i < ordered.size(); i++) {
            Double percent;
            try {
                percent = futures.get(i).get();
            } catch (Exception e) {
                // Cancelled by the budget, or the task itself blew up.
                result.failedIds.add(ordered.get(i));
                continue;
            }
            if (percent != null) {
                // BookOrbit already reports percent of the book, so this is a
                // unit-preserving conversion, not a rescale.
                result.positions.put(ordered.get(i),
                        Integer.valueOf((int) Math.round(percent)));
            }
        }
        if (authError.get() != null) {
            result.error = authError.get().getMessage();
        } else if (!answered.get()) {
            result.error = otherError.get() != null
                    ? otherError.get()
                    : "no answer within " + PROGRESS_BUDGET_SECONDS + "s";
        }
        return result;
    }

    /** The result of one fetch, kept separate from what is currently rendered. */
    private static final class Outcome {
        List<BookEntry> books;
        List<CwaClient.CwaBook> catalog;
        List<CwaClient.CwaBook> missing;
        List<dev.pageturner.core.ProgressEntry> progress;
        java.util.Map<String, CwaClient.MetaEntry> meta;
        List<AudiobookCatalog.Entry> audiobooks;
        boolean deviceAnswered;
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
            showRows(rows, false);
            return;
        }
        boolean sectioned = false;

        if (shelfBooks != null) {
            List<CwaClient.CwaBook> shelfSorted = new ArrayList<>(shelfBooks);
            sortCatalog(shelfSorted);
            // Filter before the header, so a shelf with no match has no header
            // claiming a count it cannot show.
            shelfSorted = filterCatalog(shelfSorted);
            if (!shelfSorted.isEmpty()) {
                rows.add(Row.header("Shelf: " + shelfName,
                        "Shelf: " + shelfName + " (" + shelfSorted.size() + ")"));
                for (CwaClient.CwaBook book : shelfSorted) {
                    BookEntry onDevice = findInstalled(book);
                    boolean absent = deviceAnswered && onDevice == null;
                    Row row = Row.book(book.title, book.author, seriesTag(book.title),
                            onDevice != null ? onDevice.path : book.href,
                            onDevice != null, book.coverHref, absent, false, -1, book.updated);
                    attachAudiobook(row, onDevice != null);
                    rows.add(row);
                }
            }
            showRows(rows, false);
            return;
        }

        // The progress shelf is a list shortcut to what is being read, not part
        // of the ordering. It is always built and marked shelfOnly, so the grid
        // can drop it without the list losing it when the reader toggles away
        // and back.
        if (progressEntries != null && !progressEntries.isEmpty()) {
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
                // The shortcut is part of what is on screen, so a query filters
                // it like any other section: searching a series must not leave
                // unrelated books in progress above it.
                List<Row> readingRows = new ArrayList<>();
                for (dev.pageturner.core.ProgressEntry entry : reading) {
                    BookEntry deviceEntry = new BookEntry(entry.name, entry.path);
                    CwaClient.CwaBook match = bestMatch(deviceEntry, catalog);
                    String title = match != null && !match.title.isEmpty()
                            ? match.title : deviceEntry.baseName();
                    Row shelfRow = Row.book(title,
                            match == null ? "" : match.author,
                            seriesTag(title),
                            entry.path, true,
                            match == null ? "" : match.coverHref,
                            false, false, entry.percent,
                            match == null ? "" : match.updated);
                    shelfRow.shelfOnly = true;
                    attachAudiobook(shelfRow, true);
                    if (matchesQuery(shelfRow.title, shelfRow.author, shelfRow.series)) {
                        readingRows.add(shelfRow);
                    }
                }
                if (!readingRows.isEmpty()) {
                    Row shelfHeader = Row.header("In progress",
                            "In progress (" + readingRows.size() + ")");
                    shelfHeader.shelfOnly = true;
                    rows.add(shelfHeader);
                    rows.addAll(readingRows);
                }
            }
        }

        // Progress is keyed by device path, which is also how the merged list
        // identifies a book, so a device row can show its percentage directly.
        java.util.Map<String, dev.pageturner.core.ProgressEntry> progressByPath =
                new java.util.HashMap<>();
        if (progressEntries != null) {
            for (dev.pageturner.core.ProgressEntry entry : progressEntries) {
                progressByPath.put(entry.path, entry);
            }
        }

        if (installed != null) {
            // One list for both sources. A catalogue title the Kindle does not
            // have is not a different kind of book here: it belongs in its
            // series block, marked, instead of in an appendix at the bottom.
            List<Row> merged = new ArrayList<>();
            for (BookEntry book : installed) {
                CwaClient.CwaBook match = bestMatch(book, catalog);
                String title = match != null && !match.title.isEmpty()
                        ? match.title : book.baseName();
                dev.pageturner.core.ProgressEntry progress = progressByPath.get(book.path);
                Row row = Row.book(title,
                        match == null ? "" : match.author,
                        seriesTag(title),
                        book.path, true,
                        match == null ? "" : match.coverHref,
                        false,
                        progress != null && progress.finished,
                        progress == null ? -1 : progress.percent,
                        match == null ? "" : match.updated);
                attachAudiobook(row, true);
                merged.add(row);
            }
            if (catalogMissing != null) {
                for (CwaClient.CwaBook book : catalogMissing) {
                    Row row = Row.book(book.title, book.author, seriesTag(book.title),
                            book.href, false, book.coverHref,
                            deviceAnswered, false, -1, book.updated);
                    attachAudiobook(row, false);
                    merged.add(row);
                }
            }
            // Sorted together rather than trusting either feed: Calibre orders
            // by raw bytes, so accented titles land after 'z'.
            merged.sort((a, b) -> compare(a.title, a.author, a.updated,
                    b.title, b.author, b.updated));
            // Filtered before counting: the header of a group must state how
            // many of its books survived the query, and a group with none must
            // not be emitted at all.
            merged = filterRows(merged);

            java.util.Map<String, Integer> counts = new java.util.HashMap<>();
            for (Row book : merged) {
                String label = sectionLabel(book.title, book.author, book.updated);
                if (label != null) {
                    counts.put(label, counts.containsKey(label) ? counts.get(label) + 1 : 1);
                }
            }
            String previousLabel = null;
            for (Row book : merged) {
                String label = sectionLabel(book.title, book.author, book.updated);
                if (label != null && !label.equals(previousLabel)) {
                    Integer n = counts.get(label);
                    rows.add(Row.header(label,
                            n != null && n > 1 ? label + " \u00b7 " + n + " books" : label));
                    previousLabel = label;
                    sectioned = true;
                }
                rows.add(book);
            }
        } else if (catalog != null) {
            // Kindle unreachable: the catalogue is still useful, but nothing
            // can be claimed to be missing, so no badge.
            List<CwaClient.CwaBook> allSorted = new ArrayList<>(catalog);
            sortCatalog(allSorted);
            List<CwaClient.CwaBook> catVisible = filterCatalog(allSorted);
            if (!catVisible.isEmpty()) {
                String catalogueLabel = backendName() + " catalogue";
                rows.add(Row.header(catalogueLabel,
                        catalogueLabel + " (" + catVisible.size() + ")"));
            }
            java.util.Map<String, Integer> catCounts = new java.util.HashMap<>();
            for (CwaClient.CwaBook book : catVisible) {
                String label = sectionLabel(book.title, book.author, book.updated);
                if (label != null) {
                    catCounts.put(label, catCounts.containsKey(label) ? catCounts.get(label) + 1 : 1);
                }
            }
            String previousCat = null;
            for (CwaClient.CwaBook book : catVisible) {
                String catLabel = sectionLabel(book.title, book.author, book.updated);
                if (catLabel != null && !catLabel.equals(previousCat)) {
                    Integer n = catCounts.get(catLabel);
                    rows.add(Row.header(catLabel,
                            n != null && n > 1 ? catLabel + " \u00b7 " + n + " books" : catLabel));
                    previousCat = catLabel;
                    sectioned = true;
                }
                Row row = Row.book(book.title, book.author, seriesTag(book.title),
                        book.href, false, book.coverHref, false, false, -1, book.updated);
                attachAudiobook(row, false);
                rows.add(row);
            }
        }

        showRows(rows, sectioned);
    }

    /**
     * Paints one build result. Collapsed sections are filtered here, after the
     * rows exist, because both the list and the grouped grid read the same
     * list: one filter keeps the two modes in agreement.
     */
    private void showRows(List<Row> rows, boolean sectioned) {
        List<Row> visible = withoutCollapsedBooks(rows);
        adapter.setRows(visible);
        applyGridRows(visible, sectioned);
        updateEmptyState(rows);
    }

    /**
     * "No matches" when a query emptied the list.
     *
     * <p>Counted before the collapsed filter: if the only matches sit in a
     * section the reader closed, the header still shows their filtered count,
     * and a message directly above it would contradict the screen. An empty
     * library with no query keeps its old quiet blank, because that is a
     * configuration problem the status line already explains.
     */
    private void updateEmptyState(List<Row> rows) {
        if (emptyLabel == null) {
            return;
        }
        boolean anyBook = false;
        for (Row row : rows) {
            if (!row.isHeader) {
                anyBook = true;
                break;
            }
        }
        emptyLabel.setVisibility(queryActive() && !anyBook ? View.VISIBLE : View.GONE);
    }

    /**
     * Drops the books that belong to a collapsed section.
     *
     * <p>A header is never dropped, even when its section is collapsed: it is
     * the control that expands the section again, so the screen still explains
     * itself when every section is closed.
     */
    private List<Row> withoutCollapsedBooks(List<Row> rows) {
        List<Row> visible = new ArrayList<>(rows.size());
        boolean collapsed = false;
        for (Row row : rows) {
            if (row.isHeader) {
                collapsed = !row.sectionKey.isEmpty()
                        && collapsedSections.contains(row.sectionKey);
                visible.add(row);
            } else if (!collapsed) {
                visible.add(row);
            }
        }
        return visible;
    }

    /** Collapses or expands one section and remembers it across restarts. */
    private void toggleSection(String key) {
        if (key == null || key.isEmpty()) {
            return;
        }
        // The set from prefs is live, so the copy is what gets edited and
        // written back; mutating the returned set is undefined.
        java.util.Set<String> next = new java.util.HashSet<>(collapsedSections);
        if (!next.remove(key)) {
            next.add(key);
        }
        collapsedSections = next;
        prefs.edit().putStringSet(KEY_COLLAPSED, next).apply();
        renderRows();
    }

    /**
     * Hands the flat list to the right grid: the grouped scroll view when the
     * ordering produces section labels, the plain GridView otherwise.
     *
     * <p>The grouped content is only built while Grid mode is on; a list-mode
     * render just records that the rows are sectioned, and the scroll view is
     * filled the moment the reader switches to Grid.
     */
    private void applyGridRows(List<Row> rows, boolean sectioned) {
        // The in-progress shelf is a list shortcut, not an ordering section.
        // Keeping it out here means the grid looks the same whether it was
        // built straight in grid mode or reached by toggling from list mode.
        List<Row> grid = new ArrayList<>();
        for (Row row : rows) {
            if (!row.shelfOnly) {
                grid.add(row);
            }
        }
        gridRows = grid;
        if (gridAdapter != null) {
            gridAdapter.setRows(grid);
        }
        groupedActive = sectioned;
        if (gridMode && groupedActive) {
            buildGroupedGrid(gridRows);
        } else if (groupedContainer != null) {
            // Free the previous render: a hidden scroll view should not hold a
            // full copy of the library.
            groupedContainer.removeAllViews();
        }
        updateViewMode();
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

    /**
     * One list row: cover, then title, author and a status line that carries
     * the series position and the book's state.
     *
     * <p>The cover is 48 dp wide so the text column keeps a usable measure on a
     * 360 dp screen; at 2:3 the thumbnail is 72 dp tall and the row does not
     * grow past two lines of title for all but the longest names. It sits on
     * the left because that is where a row is scanned from, and the text then
     * keeps one left edge down the whole list.
     */
    private View listRow(Row row) {
        int pad = dp(16);

        LinearLayout outer = new LinearLayout(this);
        outer.setPadding(pad, dp(3), pad, dp(3));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackground(roundedCard(CARD, 10));
        box.setPadding(pad, dp(10), dp(10), dp(10));
        // Without explicit MATCH_PARENT the card wraps its text, so a row with a
        // progress bar (MATCH_PARENT child) is wider than one without.
        outer.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);

        TextView title = Ui.title(this, row.title);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        column.addView(title);

        if (!row.author.isEmpty()) {
            TextView author = Ui.label(this, row.author);
            author.setSingleLine(true);
            author.setEllipsize(TextUtils.TruncateAt.END);
            author.setPadding(0, dp(2), 0, 0);
            column.addView(author);
        }

        View status = statusLine(row);
        if (status != null) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(6);
            column.addView(status, params);
        }

        if (showPaths) {
            TextView path = Ui.micro(this, row.path);
            path.setSingleLine(true);
            path.setEllipsize(TextUtils.TruncateAt.END);
            path.setPadding(0, dp(4), 0, 0);
            column.addView(path);
        }

        // Only an unfinished book has a bar: a finished one is already fully
        // read, and the badge says so without drawing a full-width line.
        if (row.percent > 0 && !row.finished) {
            column.addView(progressBar(row.percent));
        }

        // Thumbnail first: the cover leads the row on the side the eye starts
        // from, and the text column gets the rest of the width.
        LinearLayout.LayoutParams thumbParams = new LinearLayout.LayoutParams(
                dp(48), dp(72));
        thumbParams.rightMargin = dp(12);
        box.addView(coverThumb(row), thumbParams);
        box.addView(column, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        return outer;
    }

    /**
     * Series position on the left, state on the right. One line only: the
     * series tag yields with an ellipsis before the state does, because the
     * state is the part the reader cannot infer from anything else.
     */
    private View statusLine(Row row) {
        TextView chip = stateChip(row);
        TextView audio = audiobookChip(row);
        boolean hasSeries = !row.series.isEmpty();
        if (!hasSeries && chip == null && audio == null) {
            return null;
        }

        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);

        if (hasSeries) {
            TextView series = new TextView(this);
            series.setText(row.series);
            series.setTextColor(MUTED);
            series.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            series.setSingleLine(true);
            series.setEllipsize(TextUtils.TruncateAt.END);
            line.addView(series, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        boolean first = true;
        for (TextView view : new TextView[]{chip, audio}) {
            if (view == null) {
                continue;
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (hasSeries || !first) {
                params.leftMargin = dp(6);
            }
            line.addView(view, params);
            first = false;
        }
        return line;
    }

    /**
     * The one state vocabulary, shared with the grid badge: a tick for read, a
     * half circle plus the percentage for reading, an arrow for a catalogue
     * book the device does not have. Colour alone is not enough at 12 sp, so
     * the glyph and the words carry the meaning too.
     */
    private TextView stateChip(Row row) {
        String glyph;
        String label;
        int color;
        if (row.absent) {
            glyph = "\u2193";
            label = "Not on Kindle";
            color = Ui.INFO;
        } else if (row.finished) {
            glyph = "\u2713";
            label = "Read";
            color = Ui.OK;
        } else if (row.percent > 0) {
            glyph = "\u25CF";
            label = row.percent + "%";
            color = Ui.ACCENT;
        } else {
            return null;
        }
        return chip(glyph, label, color);
    }

    /**
     * Published audiobook state: available to download, or already on this
     * phone. A separate chip so it can sit beside the reading state.
     */
    private TextView audiobookChip(Row row) {
        if (row.audiobookSlug.isEmpty()) {
            return null;
        }
        if (row.audiobookOnPhone) {
            return chip("\u266A", "Audiobook on phone", Ui.OK);
        }
        return chip("\u266A", "Audiobook", AUDIO);
    }

    private TextView chip(String glyph, String label, int color) {
        TextView chip = new TextView(this);
        chip.setText(glyphText(glyph, label));
        chip.setTextColor(color);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setSingleLine(true);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setIncludeFontPadding(false);
        chip.setPadding(dp(7), dp(2), dp(8), dp(2));
        // A tint of the state colour instead of a solid fill: the words stay
        // the loudest part and the chip does not compete with the title.
        chip.setBackground(roundedCard(tint(color, 0.14f), 999));
        chip.setContentDescription(label);
        return chip;
    }

    /** The 48 x 72 dp cover at the start of a list row. */
    private View coverThumb(Row row) {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(roundedCard(0xFF2A2A30, 6));
        frame.setClipToOutline(true);

        final TextView initial = new TextView(this);
        initial.setText(initialOf(row.title));
        initial.setTextColor(MUTED);
        initial.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        initial.setGravity(Gravity.CENTER);
        frame.addView(initial, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        CoverLoader loader = coverLoaderForView();
        if (!row.coverUrl.isEmpty() && loader != null) {
            // 72 dp is the thumbnail height, and the loader downsamples against
            // it, so a list row costs a small bitmap instead of a full cover.
            loader.load(row.coverUrl, dp(72), bitmap -> {
                if (bitmap != null) {
                    image.setImageBitmap(bitmap);
                    initial.setVisibility(View.GONE);
                }
            });
        }
        return frame;
    }

    /** A glyph slightly larger than its label, so it reads as an icon at 12 sp. */
    private static CharSequence glyphText(String glyph, String label) {
        SpannableString text = new SpannableString(glyph + " " + label);
        text.setSpan(new RelativeSizeSpan(1.15f), 0, glyph.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }

    private static int tint(int color, float alpha) {
        int a = Math.round(255f * alpha);
        return (color & 0x00FFFFFF) | (a << 24);
    }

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
            if (row.isHeader) {
                return headerView(row);
            }
            return listRow(row);
        }
    }

    /**
     * Cover grid. Headers are dropped: a grid has no full-width row to put them
     * in, and the corner badge carries the state that the list puts on its
     * status line.
     */
    private final class GridAdapter extends BaseAdapter {

        private final List<Row> rows = new ArrayList<>();

        void setRows(List<Row> all) {
            rows.clear();
            for (Row row : all) {
                // The in-progress shelf only exists in the list; a plain grid
                // has no header to explain a block of repeated books.
                if (!row.isHeader && !row.shelfOnly) {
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
            return createTile(row, Math.round(tileWidth() * 1.5f));
        }
    }

    /**
     * One cover tile: cover, title, subtitle. Shared by the plain GridView and
     * by the grouped grid, so both keep identical size, truncation and states.
     */
    private View createTile(Row row, int coverHeight) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(roundedCard(CARD, 8));
        // Clipping to the outline gives the cover the same rounded corners.
        frame.setClipToOutline(true);

        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, coverHeight));

        // Stand-in while the cover loads, and the permanent look for books
        // the catalogue has no cover for.
        final TextView initial = new TextView(this);
        initial.setText(initialOf(row.title));
        initial.setTextColor(MUTED);
        initial.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        initial.setGravity(Gravity.CENTER);
        frame.addView(initial, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, coverHeight));

        // Overlay instead of an extra text line: a badge row changed the
        // tile height and made the grid ragged.
        TextView badge = gridBadge(row);
        if (badge != null) {
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            params.topMargin = dp(5);
            params.leftMargin = dp(5);
            frame.addView(badge, params);
        }

        // Audiobook state gets the opposite corner so it is visible even when
        // the row also carries a reading badge.
        TextView audioBadge = gridAudioBadge(row);
        if (audioBadge != null) {
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END);
            params.topMargin = dp(5);
            params.rightMargin = dp(5);
            frame.addView(audioBadge, params);
        }

        // The bottom edge is the one place a tile can show how far into the
        // book the reader is without adding a line of text.
        if (row.percent > 0 && !row.finished) {
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM);
            frame.addView(tileProgress(row.percent), params);
        }

        box.addView(frame, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, coverHeight));

        // Fixed-height text block: a two-line title next to a one-line one
        // used to make tiles differ in height, which shifted the row.
        TextView title = new TextView(this);
        title.setText(row.title);
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setMinLines(2);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(0, dp(4), 0, 0);
        box.addView(title);

        TextView subtitle = new TextView(this);
        // Author is the second line; series position is a property of the book,
        // and the tile has no room for a third line without going ragged. When
        // there is no author, the series is still more useful than a blank.
        subtitle.setText(row.author.isEmpty() ? row.series : row.author);
        subtitle.setTextColor(MUTED);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(subtitle);

        CoverLoader loader = coverLoaderForView();
        if (!row.coverUrl.isEmpty() && loader != null) {
            loader.load(row.coverUrl, coverHeight, bitmap -> {
                if (bitmap != null) {
                    image.setImageBitmap(bitmap);
                    initial.setVisibility(View.GONE);
                }
            });
        }
        return box;
    }

    /**
     * The tile's corner badge, using the same glyphs and colours as the list
     * status chip. A full "Not on Kindle" would not fit on a ~104 dp tile, so
     * the arrow carries it visually and the content description carries it for
     * a screen reader.
     */
    private TextView gridBadge(Row row) {
        String text;
        String description;
        int color;
        float sizeSp;
        if (row.absent) {
            text = "\u2193";
            description = "Not on Kindle";
            color = Ui.INFO;
            sizeSp = 14f;
        } else if (row.finished) {
            text = "\u2713";
            description = "Read";
            color = Ui.OK;
            sizeSp = 14f;
        } else if (row.percent > 0) {
            text = row.percent + "%";
            description = row.percent + " percent read";
            color = Ui.ACCENT;
            sizeSp = 11f;
        } else {
            return null;
        }
        return gridBadgeView(text, description, color, sizeSp);
    }

    private TextView gridAudioBadge(Row row) {
        if (row.audiobookSlug.isEmpty()) {
            return null;
        }
        if (row.audiobookOnPhone) {
            return gridBadgeView("\u266A", "Audiobook on phone", Ui.OK, 13f);
        }
        return gridBadgeView("\u266A", "Audiobook", AUDIO, 13f);
    }

    private TextView gridBadgeView(String text, String description, int color, float sizeSp) {
        TextView badge = new TextView(this);
        badge.setText(text);
        badge.setTextColor(color);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setIncludeFontPadding(false);
        badge.setPadding(dp(5), dp(1), dp(5), dp(1));
        // Opaque enough to stay legible over a light cover, dark enough to
        // disappear into a dark one instead of looking like a second cover.
        badge.setBackground(roundedCard(0xCC0B0D12, 999));
        badge.setContentDescription(description);
        return badge;
    }

    /** Thin reading bar along the bottom edge of a tile. */
    private View tileProgress(int percent) {
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackgroundColor(0x88000000);

        int clamped = Math.max(0, Math.min(100, percent));
        View filled = new View(this);
        filled.setBackgroundColor(Ui.ACCENT);
        track.addView(filled, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, clamped / 100f));
        View rest = new View(this);
        track.addView(rest, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, (100 - clamped) / 100f));
        return track;
    }

    /**
     * Grouped grid: every section header is a full-width line, followed by its
     * covers in the same columns the GridView uses.
     *
     * <p>Deliberately not recycled. The library is about 77 books, so a plain
     * LinearLayout costs a few dozen lightweight views per render; a recycled
     * grid with sticky headers would need more code than this screen justifies.
     * The views are only built while Grid mode is on, and are dropped on the
     * next list-mode render.
     */
    private void buildGroupedGrid(List<Row> rows) {
        if (groupedContainer == null || groupedGrid == null) {
            return;
        }
        // A ScrollView keeps its offset only while its content is the same
        // view, and the rebuild below replaces every child.
        int restore = groupedContainer.getChildCount() > 0
                && groupedGrid.getVisibility() == View.VISIBLE
                ? groupedGrid.getScrollY() : 0;
        groupedContainer.removeAllViews();

        int columns = gridColumns();
        int coverHeight = Math.round(tileWidth(columns) * 1.5f);
        // tileWidth() derives the column from the screen minus this inset, so
        // the rows have to leave the same gutter; otherwise the columns are
        // laid out wider than the covers were sized for and the last one ends
        // flush against the screen edge.
        int inset = dp(16);

        LinearLayout group = null;
        LinearLayout tileRow = null;
        int filled = 0;
        for (Row row : rows) {
            if (row.isHeader) {
                // Finish the previous section first. Padding only the final
                // row of the whole list let a short section stretch its tiles
                // across the screen.
                padRow(tileRow, filled, columns);
                group = new LinearLayout(this);
                group.setOrientation(LinearLayout.VERTICAL);
                group.addView(headerView(row));
                groupedContainer.addView(group);
                tileRow = null;
                filled = 0;
                continue;
            }
            if (group == null) {
                // Only a malformed render could reach this; keep the tile
                // visible instead of dropping it.
                group = new LinearLayout(this);
                group.setOrientation(LinearLayout.VERTICAL);
                groupedContainer.addView(group);
            }
            if (tileRow == null || filled == columns) {
                tileRow = new LinearLayout(this);
                tileRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                rowParams.topMargin = dp(12);
                rowParams.leftMargin = inset;
                rowParams.rightMargin = inset;
                group.addView(tileRow, rowParams);
                filled = 0;
            }
            View tile = createTile(row, coverHeight);
            // A GridView supplies the touch target itself; a tile in a plain
            // LinearLayout has to ask for taps explicitly.
            tile.setClickable(true);
            tile.setOnClickListener(v -> handleRow(row));
            tile.setOnLongClickListener(v -> {
                showActions(row);
                return true;
            });
            LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (filled > 0) {
                tileParams.leftMargin = dp(8);
            }
            tileRow.addView(tile, tileParams);
            filled++;
        }

        // Pad the last row of the list; every earlier section is padded when
        // its next header closes it.
        padRow(tileRow, filled, columns);

        final int target = restore;
        groupedGrid.post(() -> groupedGrid.scrollTo(0, target));
    }

    /**
     * Fills the rest of a row with empty weighted cells. Without them a short
     * section would stretch its tiles to fill the line instead of keeping the
     * same column width as the rest of the grid.
     */
    private void padRow(LinearLayout tileRow, int filled, int columns) {
        while (tileRow != null && filled < columns) {
            View spacer = new View(this);
            LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(
                    0, 1, 1f);
            if (filled > 0) {
                spacerParams.leftMargin = dp(8);
            }
            tileRow.addView(spacer, spacerParams);
            filled++;
        }
    }

    /**
     * Full-width section heading, shared by the list and the grouped grid.
     *
     * <p>The chevron is the visible state of the section and the whole header
     * is the tap target: list headers are disabled items, so the click has to
     * live on the view rather than on the list's item callback.
     */
    private TextView headerView(Row row) {
        int pad = dp(16);
        boolean collapsed = collapsedSections.contains(row.sectionKey);
        TextView header = new TextView(this);
        header.setText((collapsed ? "\u25B8 " : "\u25BE ") + row.title);
        header.setTextColor(HEADER);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setPadding(pad, dp(14), pad, dp(6));
        if (!row.sectionKey.isEmpty()) {
            header.setClickable(true);
            header.setContentDescription((collapsed ? "Expand " : "Collapse ") + row.title);
            header.setOnClickListener(v -> toggleSection(row.sectionKey));
        }
        return header;
    }

    /** Width of one GridView column, so covers can be sized to a portrait ratio. */
    private int tileWidth() {
        return tileWidth(3);
    }

    /**
     * Column count for the grouped grid. Portrait keeps the three columns the
     * GridView has always used; landscape has the width for five, and the cover
     * height is derived from the resulting column width.
     */
    private int gridColumns() {
        return getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE ? 5 : 3;
    }

    private int tileWidth(int columns) {
        int horizontalPadding = dp(16) * 2;
        int spacing = dp(8) * (columns - 1);
        int usable = getResources().getDisplayMetrics().widthPixels
                - horizontalPadding - spacing;
        return Math.max(dp(80), usable / columns);
    }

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
        track.setBackground(roundedCard(Ui.BORDER, 2));

        android.view.View filled = new android.view.View(this);
        // Same amber as the reading chip and the tile bar: one meaning, one
        // colour, whichever view the reader is looking at.
        filled.setBackground(roundedCard(Ui.ACCENT, 2));
        int clamped = Math.max(0, Math.min(100, percent));
        track.addView(filled, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, clamped / 100f));
        android.view.View rest = new android.view.View(this);
        track.addView(rest, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, (100 - clamped) / 100f));
        return track;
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

    /** One rendered line: a section header or a book. */
    private static final class Row {
        final boolean isHeader;
        final String title;
        /** Catalogue author, or "" when the device file has no match. */
        final String author;
        /** "Dune #3" for a series title, "" for a standalone one. */
        final String series;
        final String path;
        final boolean onDevice;
        final String coverUrl;
        /** Only true when we actually know the book is absent from the device. */
        final boolean absent;
        /** CWA records the book as finished. */
        final boolean finished;
        /** Reading percentage, or -1 when not applicable. */
        final int percent;
        /** OPDS updated date, used only to keep the shared ordering. */
        final String updated;
        /** Part of the list-only in-progress shelf, not of the ordering. */
        boolean shelfOnly;
        /** Stable identity of a section header; empty on book rows. */
        final String sectionKey;
        /** Published audiobook entry, or null when the index has none. */
        AudiobookCatalog.Entry audiobook;
        /** Local folder name; set when the book is published or on this phone. */
        String audiobookSlug = "";
        /** True when audio.m4b and alignment.json both exist on this phone. */
        boolean audiobookOnPhone;

        private Row(boolean isHeader, String sectionKey, String title, String author,
                    String series, String path, boolean onDevice, String coverUrl,
                    boolean absent, boolean finished, int percent, String updated) {
            this.isHeader = isHeader;
            this.sectionKey = sectionKey == null ? "" : sectionKey;
            this.title = title == null ? "" : title;
            this.author = author == null ? "" : author;
            this.series = series == null ? "" : series;
            this.path = path == null ? "" : path;
            this.onDevice = onDevice;
            this.coverUrl = coverUrl == null ? "" : coverUrl;
            this.absent = absent;
            this.finished = finished;
            this.percent = percent;
            this.updated = updated == null ? "" : updated;
        }

        static Row header(String sectionKey, String text) {
            return new Row(true, sectionKey, text, "", "", "", false, "", false,
                    false, -1, "");
        }

        static Row book(String title, String author, String series, String path,
                        boolean onDevice, String coverUrl, boolean absent,
                        boolean finished, int percent, String updated) {
            return new Row(false, "", title, author, series, path, onDevice, coverUrl,
                    absent, finished, percent, updated);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

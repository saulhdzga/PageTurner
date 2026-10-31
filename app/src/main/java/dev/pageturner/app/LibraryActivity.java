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
import android.text.InputType;
import android.text.TextUtils;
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
    private static final String KEY_SHOW_PATHS = "library_show_paths";
    private static final String KEY_GRID = "library_grid";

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
    private CoverLoader coverLoader;

    /** Raw results, kept so the Paths toggle never triggers a network call. */
    private List<BookEntry> installed;
    private List<CwaClient.CwaBook> catalog;
    private List<CwaClient.CwaBook> catalogMissing;

    private TextView statusLabel;
    private LibraryAdapter adapter;
    private GridAdapter gridAdapter;
    private ListView listView;
    private GridView gridView;
    private Button pathsButton;
    private Button viewButton;
    private TextView shelvesButton;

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
        CwaClient.debugDir = new java.io.File(getCacheDir(), "opds-debug");
        createCoverLoader();
        setContentView(buildUi());
        reload();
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
        settings.setText("CWA settings");
        settings.setTextColor(HEADER);
        settings.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        settings.setPadding(dp(8), dp(8), 0, dp(8));
        settings.setOnClickListener(v -> showCwaSettings());

        shelvesButton = new TextView(this);
        shelvesButton.setText("Shelves");
        shelvesButton.setTextColor(HEADER);
        shelvesButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shelvesButton.setPadding(dp(8), dp(8), dp(8), dp(8));
        shelvesButton.setOnClickListener(v -> showShelves());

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

        pathsButton = new Button(this);
        pathsButton.setAllCaps(false);
        pathsButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pathsButton.setOnClickListener(v -> {
            showPaths = !showPaths;
            prefs.edit().putBoolean(KEY_SHOW_PATHS, showPaths).apply();
            updatePathsButton();
            renderRows();
        });
        LinearLayout.LayoutParams pathsParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pathsParams.leftMargin = dp(8);
        controls.addView(pathsButton, pathsParams);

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

        root.addView(controls);
        updatePathsButton();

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

        gridView = new GridView(this);
        gridView.setNumColumns(3);
        gridView.setHorizontalSpacing(dp(8));
        gridView.setVerticalSpacing(dp(12));
        gridView.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        gridAdapter = new GridAdapter();
        gridView.setAdapter(gridAdapter);
        gridView.setOnItemClickListener((parent, view, position, id) ->
                handleRow(gridAdapter.getItem(position)));

        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(gridView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        updateViewMode();
        return root;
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
        final String user = prefs.getString(KEY_CWA_USER, "");
        final String pass = prefs.getString(KEY_CWA_PASS, "");
        statusLabel.setText("loading " + shelf.title + "…");
        net.execute(() -> {
            List<CwaClient.CwaBook> books = null;
            String error = null;
            try {
                books = CwaClient.fetchBooks(shelf.href, user, pass);
            } catch (Exception e) {
                error = e.getMessage();
            }
            final List<CwaClient.CwaBook> finalBooks = books;
            final String finalError = error;
            ui.post(() -> {
                if (finalBooks == null) {
                    statusLabel.setText("shelf unavailable: " + finalError);
                    return;
                }
                shelfBooks = finalBooks;
                shelfName = shelf.title;
                updateShelvesButton();
                statusLabel.setText("Shelf: " + shelf.title + " · " + finalBooks.size() + " books");
                renderRows();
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
        for (BookEntry entry : installed) {
            String name = normalize(entry.baseName());
            if (!name.isEmpty() && (name.contains(title) || title.contains(name))) {
                return entry;
            }
        }
        return null;
    }

    private void updatePathsButton() {
        pathsButton.setText(showPaths ? "Paths: On" : "Paths: Off");
    }

    private void showCwaSettings() {
        int pad = dp(16);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(8), pad, 0);

        EditText url = field("https://books.example.dev", prefs.getString(KEY_CWA_URL, ""));
        EditText user = field("username", prefs.getString(KEY_CWA_USER, ""));
        EditText pass = field("password", prefs.getString(KEY_CWA_PASS, ""));
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        box.addView(label("CWA address"));
        box.addView(url);
        box.addView(label("User"));
        box.addView(user);
        box.addView(label("Password"));
        box.addView(pass);

        new AlertDialog.Builder(this)
                .setTitle("Calibre-Web-Automated")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    prefs.edit()
                            .putString(KEY_CWA_URL, url.getText().toString().trim())
                            .putString(KEY_CWA_USER, user.getText().toString().trim())
                            .putString(KEY_CWA_PASS, pass.getText().toString())
                            .apply();
                    reload();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private EditText field(String hint, String value) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setText(value);
        input.setSingleLine(true);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        return input;
    }

    private TextView label(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(MUTED);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        view.setPadding(0, dp(10), 0, 0);
        return view;
    }

    // --------------------------------------------------------------- data

    private void reload() {
        if (kindleHost == null) {
            statusLabel.setText("no Kindle selected — showing catalogue only");
        } else {
            statusLabel.setText("loading…");
        }
        final String host = kindleHost;
        final String cwaUrl = prefs.getString(KEY_CWA_URL, "");
        final String cwaUser = prefs.getString(KEY_CWA_USER, "");
        final String cwaPass = prefs.getString(KEY_CWA_PASS, "");

        net.execute(() -> {
            List<BookEntry> books = null;
            List<CwaClient.CwaBook> catalogue = null;
            List<CwaClient.CwaBook> missing = null;
            String kindleError = null;
            String catalogError = null;

            // Independent sources: a sleeping Kindle must not hide the
            // catalogue, and a broken catalogue must not hide the device.
            if (host != null) {
                try {
                    books = booksOnly(KindleClient.installed(host));
                } catch (Exception e) {
                    kindleError = e.getMessage();
                }
            }
            if (!cwaUrl.isEmpty()) {
                try {
                    catalogue = CwaClient.fetchCatalog(cwaUrl, cwaUser, cwaPass);
                } catch (Exception e) {
                    catalogError = e.getMessage();
                }
            }

            if (catalogue != null) {
                missing = new ArrayList<>();
                for (CwaClient.CwaBook book : catalogue) {
                    if (books == null || !isInstalled(book, books)) {
                        missing.add(book);
                    }
                }
            }

            StringBuilder note = new StringBuilder();
            if (books != null) {
                note.append(books.size()).append(" on device");
            } else {
                note.append("Kindle offline");
            }
            if (catalogue != null) {
                note.append(" · ").append(catalogue.size()).append(" in catalogue");
            } else if (catalogError != null) {
                note.append(" · catalogue unavailable: ").append(catalogError);
            } else {
                note.append(" · CWA not configured");
            }
            if (kindleError != null && catalogue == null) {
                note.append(" (").append(kindleError).append(")");
            }

            final List<BookEntry> finalBooks = books;
            final List<CwaClient.CwaBook> finalCatalogue = catalogue;
            final List<CwaClient.CwaBook> finalMissing = missing;
            final String finalNote = note.toString();
            ui.post(() -> {
                installed = finalBooks;
                catalog = finalCatalogue;
                catalogMissing = finalMissing;
                statusLabel.setText(finalNote);
                renderRows();
            });
        });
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
            for (CwaClient.CwaBook book : shelfBooks) {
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

        if (installed != null) {
            rows.add(Row.header("On the Kindle (" + installed.size() + ")"));
            for (BookEntry book : installed) {
                CwaClient.CwaBook match = matchFor(book, catalog);
                // A matched book gets its catalogue title: the file name
                // repeats the author, which the subtitle already shows.
                String title = (match != null && !match.title.isEmpty())
                        ? match.title
                        : book.baseName();
                String author = match == null ? "" : match.author;
                String subtitle = showPaths ? book.path : author;
                rows.add(Row.book(title, subtitle, book.path, true,
                        match == null ? "" : match.coverHref, false));
            }
        }

        if (catalogMissing != null && installed != null) {
            rows.add(Row.header("In CWA, not on the Kindle (" + catalogMissing.size() + ")"));
            for (CwaClient.CwaBook book : catalogMissing) {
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
            for (CwaClient.CwaBook book : catalog) {
                String subtitle = showPaths ? book.href : book.author;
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
     * Normalised containment: the catalogue title should appear inside the
     * device file name, or the other way round.
     */
    static boolean isInstalled(CwaClient.CwaBook book, List<BookEntry> installed) {
        String title = normalize(book.title);
        if (title.isEmpty()) {
            return false;
        }
        for (BookEntry entry : installed) {
            String name = normalize(entry.baseName());
            if (name.isEmpty()) {
                continue;
            }
            if (name.contains(title) || title.contains(name)) {
                return true;
            }
        }
        return false;
    }

    /** Catalogue entry for an on-device book, or null when unmatched. */
    static CwaClient.CwaBook matchFor(BookEntry entry, List<CwaClient.CwaBook> catalog) {
        if (catalog == null || catalog.isEmpty()) {
            return null;
        }
        String name = normalize(entry.baseName());
        if (name.isEmpty()) {
            return null;
        }
        for (CwaClient.CwaBook book : catalog) {
            String title = normalize(book.title);
            if (!title.isEmpty() && (name.contains(title) || title.contains(name))) {
                return book;
            }
        }
        return null;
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
                if (state != null && state.inBook && !state.book.equals(row.path)) {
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

            LinearLayout box = new LinearLayout(LibraryActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackgroundColor(CARD);
            box.setPadding(pad, dp(10), pad, dp(10));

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
                box.addView(subtitle);
            }
            if (row.showBadge) {
                box.addView(badgeView());
            }
            return box;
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
            int coverHeight = dp(150);

            LinearLayout box = new LinearLayout(LibraryActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);

            FrameLayout frame = new FrameLayout(LibraryActivity.this);
            frame.setBackgroundColor(CARD);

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

            box.addView(frame, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, coverHeight));

            TextView title = new TextView(LibraryActivity.this);
            title.setText(row.title);
            title.setTextColor(TEXT);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setPadding(0, dp(4), 0, 0);
            box.addView(title);

            if (row.subtitle != null && !row.subtitle.isEmpty()) {
                TextView subtitle = new TextView(LibraryActivity.this);
                subtitle.setText(row.subtitle);
                subtitle.setTextColor(MUTED);
                subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                subtitle.setMaxLines(1);
                subtitle.setEllipsize(TextUtils.TruncateAt.END);
                box.addView(subtitle);
            }

            if (row.showBadge) {
                box.addView(badgeView());
            }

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

    /** Small tag marking a catalogue book that is not on the device. */
    private TextView badgeView() {
        TextView badge = new TextView(this);
        badge.setText("NOT ON KINDLE");
        badge.setTextColor(BADGE);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(0, dp(2), 0, 0);
        return badge;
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

        private Row(boolean isHeader, String title, String subtitle, String path,
                    boolean onDevice, String coverUrl, boolean showBadge) {
            this.isHeader = isHeader;
            this.title = title;
            this.subtitle = subtitle;
            this.path = path;
            this.onDevice = onDevice;
            this.coverUrl = coverUrl == null ? "" : coverUrl;
            this.showBadge = showBadge;
        }

        static Row header(String text) {
            return new Row(true, text, "", "", false, "", false);
        }

        static Row book(String title, String subtitle, String path, boolean onDevice,
                        String coverUrl, boolean showBadge) {
            return new Row(false, title, subtitle, path, onDevice, coverUrl, showBadge);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

package dev.pageturner.core;

/**
 * One book known to the Kindle.
 *
 * <p>{@code name} is the file name, which is what a catalogue match has to work
 * with: Calibre's OPDS titles and the on-device file names are not identical,
 * so callers normalise before comparing.
 */
public final class BookEntry {

    public final String name;
    public final String path;

    public BookEntry(String name, String path) {
        this.name = name == null ? "" : name;
        this.path = path == null ? "" : path;
    }

    /** File name without its extension, for fuzzy catalogue matching. */
    public String baseName() {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    @Override
    public String toString() {
        return name;
    }
}

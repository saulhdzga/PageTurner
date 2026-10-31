package dev.pageturner.core;

/**
 * Reading progress for one book, read from the device's KOReader sidecar.
 *
 * <p>CWA publishes no per-book progress over OPDS, so this is the only honest
 * source: {@code percent_finished} from {@code <book>.sdr/metadata.<ext>.lua}.
 */
public final class ProgressEntry {

    public final String name;
    public final String path;
    public final int percent;

    public ProgressEntry(String name, String path, int percent) {
        this.name = name == null ? "" : name;
        this.path = path == null ? "" : path;
        this.percent = percent;
    }

    public String baseName() {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}

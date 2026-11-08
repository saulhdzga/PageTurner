package dev.pageturner.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * The verification record {@code publish.py} writes beside an audiobook pair.
 *
 * <p>A mismatch between {@code audio.m4b} and {@code alignment.json} is not
 * visible while playing: the file loads, the timings run, and the book simply
 * narrates the wrong sentences. The manifest is the only thing on the phone
 * that can tell the two files belong together, so it carries the size and
 * SHA-256 of both.
 *
 * <p>Audio is a few hundred megabytes and hashing it before every play would
 * stall the screen. The result is therefore cached in {@code verified.json}
 * keyed by the manifest's own hash plus each file's size and modification
 * time. Playback re-reads a kilobyte instead of re-hashing 283 MB, and any
 * change to either file invalidates the cache and forces one fresh hash.
 */
final class AudiobookManifest {

    static final String FILE = "manifest.json";
    private static final String VERIFIED = "verified.json";
    private static final int SCHEMA = 1;
    private static final String SHA256 = "[0-9a-fA-F]{64}";

    /** One artefact: the name in the folder, its size, and its digest. */
    static final class FileRef {
        final String name;
        final long bytes;
        final String sha256;

        FileRef(String name, long bytes, String sha256) {
            this.name = name;
            this.bytes = bytes;
            this.sha256 = sha256;
        }
    }

    final String render;
    final FileRef audio;
    final FileRef alignment;

    private AudiobookManifest(String render, FileRef audio, FileRef alignment) {
        this.render = render == null ? "" : render;
        this.audio = audio;
        this.alignment = alignment;
    }

    /**
     * Parses a manifest, rejecting anything playback could not verify.
     *
     * @throws IOException when the file is unreadable or does not describe two
     *                     hashable artefacts
     */
    static AudiobookManifest read(File file) throws IOException {
        JSONObject json;
        try {
            json = new JSONObject(readText(file));
        } catch (JSONException e) {
            throw new IOException("unparsable manifest.json: " + e.getMessage(), e);
        }
        int schema = json.optInt("schema", 0);
        if (schema != SCHEMA) {
            throw new IOException("manifest.json schema " + schema + ", expected " + SCHEMA);
        }
        return new AudiobookManifest(
                json.optString("render", ""),
                fileRef(json.optJSONObject("audio"), "audio"),
                fileRef(json.optJSONObject("alignment"), "alignment"));
    }

    private static FileRef fileRef(JSONObject json, String label) throws IOException {
        if (json == null) {
            throw new IOException("manifest.json has no " + label + " entry");
        }
        String name = json.optString("file", "");
        // The name becomes a path under the book folder, so a manifest must not
        // be able to point the verifier at another directory.
        if (name.isEmpty() || !new File(name).getName().equals(name)
                || "..".equals(name)) {
            throw new IOException("manifest.json names an unusable " + label + " file: " + name);
        }
        String sha256 = json.optString("sha256", "");
        if (!sha256.matches(SHA256)) {
            throw new IOException("manifest.json has a malformed sha256 for " + name);
        }
        return new FileRef(name, json.optLong("bytes", -1), sha256);
    }

    /**
     * Returns the manifest for {@code dir}, verifying the pair at most once.
     *
     * <p>A cached success returns without touching the audio, which is what
     * keeps playback from re-hashing hundreds of megabytes. A cache miss hashes
     * both files once and records the outcome, so the cost is paid at download
     * time or after the files actually changed.
     *
     * @return the manifest, or {@code null} when this publication predates them
     * @throws IOException when a file does not match the manifest
     */
    static AudiobookManifest verifyOnce(File dir, File file) throws IOException {
        if (!file.isFile()) {
            return null;
        }
        AudiobookManifest manifest = read(file);
        if (manifest.verified(dir)) {
            return manifest;
        }
        manifest.verify(dir);
        try {
            manifest.remember(dir);
        } catch (IOException e) {
            // A cache we cannot write only costs one more hash next time; it
            // must not stop a pair that has just verified.
        }
        return manifest;
    }

    /**
     * Hashes both artefacts and fails on the first one that does not match.
     * The message names the file and both digests, because "corrupt audiobook"
     * leaves the reader with nothing to fix.
     */
    void verify(File dir) throws IOException {
        verifyFile(dir, audio);
        verifyFile(dir, alignment);
    }

    private void verifyFile(File dir, FileRef ref) throws IOException {
        File file = new File(dir, ref.name);
        if (!file.isFile()) {
            throw new IOException(ref.name + " is missing (render " + render + ")");
        }
        if (ref.bytes >= 0 && file.length() != ref.bytes) {
            throw new IOException(ref.name + " is " + file.length()
                    + " bytes, manifest for render " + render + " says " + ref.bytes);
        }
        String actual = sha256(file);
        if (!ref.sha256.equalsIgnoreCase(actual)) {
            throw new IOException(ref.name + " does not match render " + render
                    + ": manifest expects " + shortSha(ref.sha256)
                    + ", file has " + shortSha(actual));
        }
    }

    /**
     * Drops a cached verification, e.g. when the files were replaced by an
     * older publication with no manifest to verify them against.
     */
    static void forget(File dir) {
        new File(dir, VERIFIED).delete();
    }

    /** True when the cache proves these exact bytes were verified before. */
    private boolean verified(File dir) {
        File cache = new File(dir, VERIFIED);
        if (!cache.isFile()) {
            return false;
        }
        try {
            JSONObject json = new JSONObject(readText(cache));
            if (json.optInt("schema", 0) != SCHEMA) {
                return false;
            }
            if (!sha256(new File(dir, FILE)).equalsIgnoreCase(
                    json.optString("manifest_sha256", ""))) {
                return false;
            }
            JSONObject files = json.optJSONObject("files");
            return unchanged(dir, files, audio) && unchanged(dir, files, alignment);
        } catch (IOException | JSONException e) {
            // A damaged cache is not a reason to refuse the book: it only
            // means the one-time hash has to run again.
            return false;
        }
    }

    /**
     * Compares the cached fingerprint with the file on disk. The embedded
     * digest must also be the manifest's, so a cache written for an older
     * manifest can never bless the current files.
     */
    private static boolean unchanged(File dir, JSONObject files, FileRef ref) {
        if (files == null) {
            return false;
        }
        JSONObject entry = files.optJSONObject(ref.name);
        if (entry == null) {
            return false;
        }
        File file = new File(dir, ref.name);
        return file.isFile()
                && entry.optLong("bytes", -1) == file.length()
                && entry.optLong("modified", -1) == file.lastModified()
                && entry.optString("sha256", "").equalsIgnoreCase(ref.sha256);
    }

    /** Records a successful verification for the next playback. */
    private void remember(File dir) throws IOException {
        JSONObject files = new JSONObject();
        try {
            putFingerprint(files, dir, audio);
            putFingerprint(files, dir, alignment);
            JSONObject json = new JSONObject()
                    .put("schema", SCHEMA)
                    .put("render", render)
                    .put("manifest_sha256", sha256(new File(dir, FILE)))
                    .put("files", files);
            writeAtomically(new File(dir, VERIFIED), json.toString());
        } catch (JSONException e) {
            throw new IOException("could not record the verification: " + e.getMessage(), e);
        }
    }

    private static void putFingerprint(JSONObject files, File dir, FileRef ref)
            throws JSONException {
        File file = new File(dir, ref.name);
        files.put(ref.name, new JSONObject()
                .put("bytes", file.length())
                .put("modified", file.lastModified())
                .put("sha256", ref.sha256));
    }

    private static void writeAtomically(File target, String text) throws IOException {
        File part = new File(target.getParentFile(), target.getName() + ".part");
        try (OutputStream out = new FileOutputStream(part)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!part.renameTo(target)) {
            part.delete();
            throw new IOException("could not write " + target.getName());
        }
    }

    private static String shortSha(String sha) {
        return sha.length() <= 12 ? sha : sha.substring(0, 12) + "...";
    }

    /** Streams the file through SHA-256; audio is far too large to read whole. */
    static String sha256(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable on this device", e);
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) {
            hex.append(Character.forDigit((b >> 4) & 0xf, 16))
                    .append(Character.forDigit(b & 0xf, 16));
        }
        return hex.toString();
    }

    private static String readText(File file) throws IOException {
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                text.append(buffer, 0, count);
            }
        }
        return text.toString();
    }
}

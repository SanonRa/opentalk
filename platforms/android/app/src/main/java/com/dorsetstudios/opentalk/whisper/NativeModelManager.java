// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/**
 * Persistent app-private native GGML Whisper model manager (Stage 1.4.1).
 *
 * - Strictly Android API 22+ compatible (zero java.nio.file usages): uses FileInputStream,
 *   FileOutputStream + fsync, and backup-with-rollback File.renameTo() for safe atomic updates.
 * - Enforces genuine SHA-256 + exact byte-size + GGML magic + multilingual validation on
 *   every verification/status/load path — never returns an unverified path to NativeWhisperEngine
 *   and never reports verified=true without checksum verification.
 */
public final class NativeModelManager {
    public static final String PINNED_HF_COMMIT = "f281eb45af861ab5e5297d23694b7d46e090c02c";
    public static final long FREE_SPACE_MARGIN_BYTES = 50L * 1024L * 1024L; // 50 MB safety margin
    private static final int MAX_DOWNLOAD_ATTEMPTS = 2;
    private static final byte[] GGML_MAGIC = new byte[] { 'l', 'm', 'g', 'g' };
    private static final String METADATA_FILENAME = "installed_model.json";

    public static final class ModelSpec {
        public final String id;
        public final String displayName;
        public final String filename;
        public final String downloadUrl;
        public final long expectedBytes;
        public final String expectedSha256;
        public final boolean recommended;

        public ModelSpec(
            String id,
            String displayName,
            String filename,
            String downloadUrl,
            long expectedBytes,
            String expectedSha256,
            boolean recommended
        ) {
            this.id = id;
            this.displayName = displayName;
            this.filename = filename;
            this.downloadUrl = downloadUrl;
            this.expectedBytes = expectedBytes;
            this.expectedSha256 = expectedSha256;
            this.recommended = recommended;
        }
    }

    public static final ModelSpec MODEL_BASE_Q5_1 = new ModelSpec(
        "ggml-base-q5_1",
        "Whisper Base Multilingual (Q5_1)",
        "ggml-base-q5_1.bin",
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/" + PINNED_HF_COMMIT + "/ggml-base-q5_1.bin",
        59_707_625L,
        "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898",
        false // Provisional: neither Tiny nor Base is marked recommended until benchmarked
    );

    public static final ModelSpec MODEL_TINY_Q5_1 = new ModelSpec(
        "ggml-tiny-q5_1",
        "Whisper Tiny Multilingual (Q5_1)",
        "ggml-tiny-q5_1.bin",
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/" + PINNED_HF_COMMIT + "/ggml-tiny-q5_1.bin",
        32_152_673L,
        "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7",
        false
    );

    public static final List<ModelSpec> CATALOG = Collections.unmodifiableList(
        Arrays.asList(MODEL_BASE_Q5_1, MODEL_TINY_Q5_1)
    );

    public interface MultilingualValidator {
        /** Returns null if valid multilingual GGML model, or error message if rejected. */
        String validate(File candidateFile);
    }

    public interface DownloadTransport {
        void downloadToStream(
            String url,
            long expectedBytes,
            AtomicBoolean cancelled,
            StreamConsumer consumer
        ) throws IOException;
    }

    public interface StreamConsumer {
        void onOpen(long contentLength) throws IOException;
        void onChunk(byte[] buf, int len) throws IOException;
    }

    public interface ProgressListener {
        void onProgress(String modelId, String status, long bytesDownloaded, long totalBytes, int percent);
    }

    interface FileRenamer {
        boolean rename(File src, File dst);
    }

    public static final class ModelStatus {
        public final String state; // "not_installed" | "downloading" | "installed" | "failed"
        public final String modelId;
        public final String displayName;
        public final String filename;
        public final long sizeBytes;
        public final long expectedBytes;
        public final String sha256;
        public final boolean verified;
        public final boolean multilingual;
        public final String localPath;
        public final String errorMessage;

        public ModelStatus(
            String state,
            String modelId,
            String displayName,
            String filename,
            long sizeBytes,
            long expectedBytes,
            String sha256,
            boolean verified,
            boolean multilingual,
            String localPath,
            String errorMessage
        ) {
            this.state = state;
            this.modelId = modelId;
            this.displayName = displayName;
            this.filename = filename;
            this.sizeBytes = sizeBytes;
            this.expectedBytes = expectedBytes;
            this.sha256 = sha256;
            this.verified = verified;
            this.multilingual = multilingual;
            this.localPath = localPath;
            this.errorMessage = errorMessage;
        }
    }

    private final File modelsDir;
    private final MultilingualValidator multilingualValidator;
    private final DownloadTransport transport;
    private final List<ModelSpec> catalog;
    private final long freeSpaceMarginBytes;
    private final FileRenamer fileRenamer;
    private final Object downloadLock = new Object();
    private final AtomicBoolean downloading = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private volatile HttpURLConnection activeConnection = null;
    private volatile String lastError = null;

    public NativeModelManager(File modelsDir, MultilingualValidator multilingualValidator) {
        this(modelsDir, multilingualValidator, null, CATALOG, FREE_SPACE_MARGIN_BYTES, File::renameTo);
    }

    public NativeModelManager(
        File modelsDir,
        MultilingualValidator multilingualValidator,
        DownloadTransport customTransport
    ) {
        this(modelsDir, multilingualValidator, customTransport, CATALOG, FREE_SPACE_MARGIN_BYTES, File::renameTo);
    }

    NativeModelManager(
        File modelsDir,
        MultilingualValidator multilingualValidator,
        DownloadTransport customTransport,
        List<ModelSpec> customCatalog,
        long freeSpaceMarginBytes
    ) {
        this(modelsDir, multilingualValidator, customTransport, customCatalog, freeSpaceMarginBytes, File::renameTo);
    }

    NativeModelManager(
        File modelsDir,
        MultilingualValidator multilingualValidator,
        DownloadTransport customTransport,
        List<ModelSpec> customCatalog,
        long freeSpaceMarginBytes,
        FileRenamer fileRenamer
    ) {
        this.modelsDir = modelsDir;
        this.multilingualValidator = multilingualValidator;
        this.transport = (customTransport != null) ? customTransport : this::defaultHttpDownload;
        this.catalog = (customCatalog != null && !customCatalog.isEmpty())
            ? Collections.unmodifiableList(customCatalog)
            : CATALOG;
        this.freeSpaceMarginBytes = Math.max(0L, freeSpaceMarginBytes);
        this.fileRenamer = (fileRenamer != null) ? fileRenamer : File::renameTo;
    }

    public List<ModelSpec> getCatalog() {
        return catalog;
    }

    private ModelSpec defaultSpec() {
        return catalog.get(0);
    }

    public ModelSpec resolveSpec(String modelId) {
        if (modelId == null || modelId.trim().isEmpty()) {
            return defaultSpec();
        }
        for (ModelSpec spec : catalog) {
            if (spec.id.equalsIgnoreCase(modelId.trim()) || spec.filename.equalsIgnoreCase(modelId.trim())) {
                return spec;
            }
        }
        return null;
    }

    public File getModelsDir() {
        return modelsDir;
    }

    /**
     * Returns the installed model File ONLY after genuine SHA-256, exact byte-size,
     * GGML magic, and multilingual validation pass. Never returns an unverified file.
     */
    public File getInstalledModelFile() {
        ModelStatus st = verifyInstalledModel();
        if (!"installed".equals(st.state) || !st.verified || !st.multilingual || st.localPath == null) {
            return null;
        }
        return new File(st.localPath);
    }

    /**
     * Reports current model status using genuine checksum + multilingual verification.
     * Call off the Android UI thread. Never reports verified=true without recalculating SHA-256.
     */
    public ModelStatus getModelStatus() {
        ModelSpec fallback = defaultSpec();
        if (downloading.get()) {
            ModelSpec spec = readPersistedSpec(null);
            if (spec == null) spec = fallback;
            return new ModelStatus(
                "downloading", spec.id, spec.displayName, spec.filename,
                0L, spec.expectedBytes, spec.expectedSha256, false, true, null, null
            );
        }

        String[] metaErr = new String[1];
        ModelSpec installed = readPersistedSpec(metaErr);
        if (metaErr[0] != null) {
            lastError = metaErr[0];
            return new ModelStatus(
                "failed", fallback.id, fallback.displayName, fallback.filename,
                0L, fallback.expectedBytes, fallback.expectedSha256,
                false, false, null, metaErr[0]
            );
        }
        if (installed != null) {
            File target = new File(modelsDir, installed.filename);
            String verifyErr = verifyCandidateFile(target, installed);
            if (verifyErr == null) {
                lastError = null;
                return new ModelStatus(
                    "installed", installed.id, installed.displayName, installed.filename,
                    target.length(), installed.expectedBytes, installed.expectedSha256,
                    true, true, target.getAbsolutePath(), null
                );
            }
            lastError = verifyErr;
            return new ModelStatus(
                "failed", installed.id, installed.displayName, installed.filename,
                target.isFile() ? target.length() : 0L, installed.expectedBytes, installed.expectedSha256,
                false, false, null, verifyErr
            );
        }

        if (lastError != null) {
            return new ModelStatus(
                "failed", fallback.id, fallback.displayName, fallback.filename,
                0L, fallback.expectedBytes, fallback.expectedSha256,
                false, true, null, lastError
            );
        }
        return new ModelStatus(
            "not_installed", fallback.id, fallback.displayName, fallback.filename,
            0L, fallback.expectedBytes, fallback.expectedSha256,
            false, true, null, null
        );
    }

    public ModelStatus verifyInstalledModel() {
        ModelSpec fallback = defaultSpec();
        String[] metaErr = new String[1];
        ModelSpec spec = readPersistedSpec(metaErr);
        if (metaErr[0] != null) {
            lastError = metaErr[0];
            return new ModelStatus(
                "failed", fallback.id, fallback.displayName, fallback.filename,
                0L, fallback.expectedBytes, fallback.expectedSha256,
                false, false, null, metaErr[0]
            );
        }
        if (spec == null) {
            return new ModelStatus(
                "not_installed", fallback.id, fallback.displayName, fallback.filename,
                0L, fallback.expectedBytes, fallback.expectedSha256,
                false, true, null, "No native Whisper model is installed."
            );
        }
        File target = new File(modelsDir, spec.filename);
        String err = verifyCandidateFile(target, spec);
        if (err != null) {
            lastError = err;
            return new ModelStatus(
                "failed", spec.id, spec.displayName, spec.filename,
                target.isFile() ? target.length() : 0L, spec.expectedBytes, spec.expectedSha256,
                false, false, null, err
            );
        }
        lastError = null;
        return new ModelStatus(
            "installed", spec.id, spec.displayName, spec.filename,
            target.length(), spec.expectedBytes, spec.expectedSha256,
            true, true, target.getAbsolutePath(), null
        );
    }

    public ModelStatus downloadModel(String requestedModelId, ProgressListener listener) {
        ModelSpec spec = resolveSpec(requestedModelId);
        if (spec == null) {
            String err = "Unknown native Whisper model ID: " + requestedModelId;
            lastError = err;
            return new ModelStatus("failed", String.valueOf(requestedModelId), "", "", 0L, 0L, "", false, false, null, err);
        }

        synchronized (downloadLock) {
            // Never re-download if this exact model is already installed and passes full SHA-256 + multilingual verification
            File finalFile = new File(modelsDir, spec.filename);
            if (finalFile.isFile() && verifyCandidateFile(finalFile, spec) == null) {
                try {
                    persistSpec(spec);
                } catch (IOException e) {
                    String err = "Failed to persist model metadata: " + e.getMessage();
                    lastError = err;
                    return new ModelStatus("failed", spec.id, spec.displayName, spec.filename, 0L, spec.expectedBytes, spec.expectedSha256, false, false, null, err);
                }
                lastError = null;
                if (listener != null) {
                    listener.onProgress(spec.id, "ready", spec.expectedBytes, spec.expectedBytes, 100);
                }
                return new ModelStatus(
                    "installed", spec.id, spec.displayName, spec.filename,
                    finalFile.length(), spec.expectedBytes, spec.expectedSha256,
                    true, true, finalFile.getAbsolutePath(), null
                );
            }

            if (!modelsDir.exists() && !modelsDir.mkdirs()) {
                String err = "Unable to create model storage directory: " + modelsDir.getAbsolutePath();
                lastError = err;
                return new ModelStatus("failed", spec.id, spec.displayName, spec.filename, 0L, spec.expectedBytes, spec.expectedSha256, false, true, null, err);
            }

            long usable = modelsDir.getUsableSpace();
            long required = spec.expectedBytes + freeSpaceMarginBytes;
            if (usable > 0 && usable < required) {
                String err = "Insufficient free storage (" + (usable / (1024 * 1024))
                    + " MB available; need at least " + (required / (1024 * 1024)) + " MB).";
                lastError = err;
                return new ModelStatus("failed", spec.id, spec.displayName, spec.filename, 0L, spec.expectedBytes, spec.expectedSha256, false, true, null, err);
            }

            downloading.set(true);
            cancelRequested.set(false);
            lastError = null;

            File partFile = new File(modelsDir, spec.filename + ".part");
            try {
                if (listener != null) {
                    listener.onProgress(spec.id, "initiate", 0L, spec.expectedBytes, 0);
                }

                IOException lastIo = null;
                for (int attempt = 1; attempt <= MAX_DOWNLOAD_ATTEMPTS; attempt++) {
                    deleteQuietly(partFile);
                    try {
                        downloadOnceToPart(spec, partFile, listener);
                        lastIo = null;
                        break;
                    } catch (IOException io) {
                        deleteQuietly(partFile);
                        lastIo = io;
                        if (cancelRequested.get()) {
                            break;
                        }
                    }
                }

                if (cancelRequested.get()) {
                    deleteQuietly(partFile);
                    String err = "Model download cancelled.";
                    lastError = err;
                    return new ModelStatus("failed", spec.id, spec.displayName, spec.filename, 0L, spec.expectedBytes, spec.expectedSha256, false, true, null, err);
                }
                if (lastIo != null) {
                    String err = "Download failed: " + lastIo.getMessage();
                    lastError = err;
                    return new ModelStatus("failed", spec.id, spec.displayName, spec.filename, 0L, spec.expectedBytes, spec.expectedSha256, false, true, null, err);
                }

                // Full integrity + GGML magic + SHA-256 + multilingual check BEFORE atomic replacement
                String verifyErr = verifyCandidateFile(partFile, spec);
                if (verifyErr != null) {
                    deleteQuietly(partFile);
                    lastError = verifyErr;
                    return new ModelStatus("failed", spec.id, spec.displayName, spec.filename, 0L, spec.expectedBytes, spec.expectedSha256, false, false, null, verifyErr);
                }

                safeReplaceWithRollback(partFile, finalFile);
                persistSpec(spec);

                // Clean up any other old model binaries only AFTER new model & metadata are verified and persisted
                for (ModelSpec other : catalog) {
                    if (!other.filename.equals(spec.filename)) {
                        deleteQuietly(new File(modelsDir, other.filename));
                        deleteQuietly(new File(modelsDir, other.filename + ".bak"));
                    }
                }

                if (listener != null) {
                    listener.onProgress(spec.id, "ready", spec.expectedBytes, spec.expectedBytes, 100);
                }
                return new ModelStatus(
                    "installed", spec.id, spec.displayName, spec.filename,
                    finalFile.length(), spec.expectedBytes, spec.expectedSha256,
                    true, true, finalFile.getAbsolutePath(), null
                );
            } catch (Exception e) {
                deleteQuietly(partFile);
                String err = e.getMessage() != null ? e.getMessage() : "Model installation failed.";
                lastError = err;
                return new ModelStatus("failed", spec.id, spec.displayName, spec.filename, 0L, spec.expectedBytes, spec.expectedSha256, false, false, null, err);
            } finally {
                downloading.set(false);
                activeConnection = null;
            }
        }
    }

    public boolean cancelDownload() {
        if (!downloading.get()) {
            return false;
        }
        cancelRequested.set(true);
        HttpURLConnection conn = activeConnection;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    /**
     * Deletes installed model files after caller has released any active native engine session.
     */
    public boolean deleteModel(Runnable beforeDeleteHook) {
        if (downloading.get()) {
            cancelDownload();
        }
        synchronized (downloadLock) {
            if (beforeDeleteHook != null) {
                beforeDeleteHook.run();
            }
            boolean deletedAny = false;
            for (ModelSpec spec : catalog) {
                File f = new File(modelsDir, spec.filename);
                if (f.exists() && f.delete()) deletedAny = true;
                deleteQuietly(new File(modelsDir, spec.filename + ".part"));
                deleteQuietly(new File(modelsDir, spec.filename + ".bak"));
            }
            File meta = new File(modelsDir, METADATA_FILENAME);
            if (meta.exists() && meta.delete()) deletedAny = true;
            deleteQuietly(new File(modelsDir, METADATA_FILENAME + ".part"));
            deleteQuietly(new File(modelsDir, METADATA_FILENAME + ".bak"));
            lastError = null;
            return deletedAny;
        }
    }

    private void downloadOnceToPart(ModelSpec spec, File partFile, ProgressListener listener) throws IOException {
        final long[] downloaded = new long[] { 0L };
        final int[] lastPct = new int[] { -1 };
        try (FileOutputStream fos = new FileOutputStream(partFile)) {
            transport.downloadToStream(spec.downloadUrl, spec.expectedBytes, cancelRequested, new StreamConsumer() {
                @Override
                public void onOpen(long contentLength) throws IOException {
                    if (contentLength > 0 && contentLength != spec.expectedBytes) {
                        throw new IOException(
                            "Unexpected Content-Length: expected " + spec.expectedBytes + " bytes, got " + contentLength
                        );
                    }
                }

                @Override
                public void onChunk(byte[] buf, int len) throws IOException {
                    if (cancelRequested.get()) {
                        throw new IOException("Cancelled");
                    }
                    fos.write(buf, 0, len);
                    downloaded[0] += len;
                    if (listener != null && spec.expectedBytes > 0) {
                        int pct = (int) Math.min(99L, (downloaded[0] * 100L) / spec.expectedBytes);
                        if (pct != lastPct[0]) {
                            lastPct[0] = pct;
                            listener.onProgress(spec.id, "progress", downloaded[0], spec.expectedBytes, pct);
                        }
                    }
                }
            });
            fos.flush();
            fos.getFD().sync();
        }
    }

    private void defaultHttpDownload(
        String urlStr,
        long expectedBytes,
        AtomicBoolean cancelled,
        StreamConsumer consumer
    ) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        activeConnection = conn;
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("User-Agent", "OpenTalk-Android/0.2.0");
        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            throw new IOException("HTTP " + code + " while downloading model.");
        }
        long contentLength = conn.getContentLengthLong();
        consumer.onOpen(contentLength);
        try (InputStream is = new BufferedInputStream(conn.getInputStream(), 65536)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) {
                if (cancelled.get()) {
                    throw new IOException("Cancelled");
                }
                consumer.onChunk(buf, n);
            }
        } finally {
            conn.disconnect();
            activeConnection = null;
        }
    }

    private String verifyCandidateFile(File file, ModelSpec spec) {
        if (!file.isFile()) {
            return "Model file missing: " + file.getAbsolutePath();
        }
        if (file.length() != spec.expectedBytes) {
            return "Model size mismatch: expected " + spec.expectedBytes + " bytes, got " + file.length();
        }
        if (!hasGgmlMagic(file)) {
            return "Invalid GGML magic header (expected 'lmgg').";
        }
        String sha;
        try {
            sha = computeSha256(file);
        } catch (Exception e) {
            return "Failed to compute model SHA-256: " + e.getMessage();
        }
        if (!sha.equalsIgnoreCase(spec.expectedSha256)) {
            return "Model SHA-256 mismatch: expected " + spec.expectedSha256 + ", got " + sha;
        }
        if (multilingualValidator != null) {
            String mlErr = multilingualValidator.validate(file);
            if (mlErr != null && !mlErr.isEmpty()) {
                return mlErr;
            }
        }
        return null;
    }

    private static boolean hasGgmlMagic(File file) {
        byte[] head = new byte[4];
        try (FileInputStream fis = new FileInputStream(file)) {
            return fis.read(head) == 4 && Arrays.equals(head, GGML_MAGIC);
        } catch (IOException e) {
            return false;
        }
    }

    static String computeSha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    /**
     * Android API 22-compatible safe atomic file replacement with rollback:
     * Moves any existing destination to `.bak`, renames `src` to `dst`, and restores
     * `.bak` back to `dst` if replacement fails so the previous valid file is preserved.
     */
    void safeReplaceWithRollback(File src, File dst) throws IOException {
        File backup = new File(dst.getParentFile(), dst.getName() + ".bak");
        boolean backedUp = false;
        if (dst.exists()) {
            deleteQuietly(backup);
            if (!fileRenamer.rename(dst, backup)) {
                throw new IOException("Failed to stage backup of existing file: " + dst.getName());
            }
            backedUp = true;
        }
        if (!fileRenamer.rename(src, dst)) {
            if (backedUp) {
                // Rollback: restore previous valid file
                fileRenamer.rename(backup, dst);
            }
            throw new IOException("Failed to atomically replace file: " + dst.getName());
        }
        if (backedUp) {
            deleteQuietly(backup);
        }
    }

    private void persistSpec(ModelSpec spec) throws IOException {
        if (!modelsDir.exists() && !modelsDir.mkdirs()) {
            throw new IOException("Unable to create metadata directory: " + modelsDir.getAbsolutePath());
        }
        JSONObject obj = new JSONObject();
        try {
            obj.put("modelId", spec.id);
            obj.put("filename", spec.filename);
            obj.put("expectedBytes", spec.expectedBytes);
            obj.put("expectedSha256", spec.expectedSha256);
        } catch (Exception e) {
            throw new IOException("Failed to encode model metadata JSON: " + e.getMessage(), e);
        }
        File metaPart = new File(modelsDir, METADATA_FILENAME + ".part");
        File meta = new File(modelsDir, METADATA_FILENAME);
        writeUtf8FileSynced(metaPart, obj.toString());
        safeReplaceWithRollback(metaPart, meta);
    }

    private ModelSpec readPersistedSpec(String[] outError) {
        File meta = new File(modelsDir, METADATA_FILENAME);
        if (meta.exists()) {
            if (!meta.isFile()) {
                if (outError != null) outError[0] = "Invalid model metadata path (not a regular file).";
                return null;
            }
            try {
                String raw = readUtf8File(meta);
                JSONObject obj = new JSONObject(raw);
                String id = obj.optString("modelId", "");
                String filename = obj.optString("filename", "");
                long expectedBytes = obj.optLong("expectedBytes", -1L);
                String expectedSha = obj.optString("expectedSha256", "");
                ModelSpec spec = resolveSpec(id);
                if (spec == null
                        || !spec.filename.equals(filename)
                        || spec.expectedBytes != expectedBytes
                        || !spec.expectedSha256.equalsIgnoreCase(expectedSha)) {
                    if (outError != null) {
                        outError[0] = "Model metadata is invalid or does not match pinned catalog provenance.";
                    }
                    return null;
                }
                return spec;
            } catch (Exception e) {
                if (outError != null) {
                    outError[0] = "Model metadata JSON is corrupted: " + e.getMessage();
                }
                return null;
            }
        }
        // Fallback discovery only when metadata does not exist at all (file still undergoes full SHA-256 verification)
        for (ModelSpec spec : catalog) {
            File f = new File(modelsDir, spec.filename);
            if (f.isFile()) {
                return spec;
            }
        }
        return null;
    }

    private static void writeUtf8FileSynced(File target, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(target)) {
            fos.write(bytes);
            fos.flush();
            fos.getFD().sync();
        }
    }

    private static String readUtf8File(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}

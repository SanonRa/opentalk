// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Unit, Integrity, API 22 Compatibility & Concurrency Tests for NativeModelManager (Stage 1.4.1).
 *
 * Covers:
 * - Download integrity verification & corruption rejection (SHA-256, Content-Length, GGML magic)
 * - Interrupted download recovery via retry
 * - Atomic replacement preserving existing installed model on bad download OR rename failure rollback
 * - Never re-downloading an already valid installed model
 * - Valid model remains installed & verified across manager recreation (app restart)
 * - Same-size installed model with a single changed byte is rejected by status, verify, getInstalledModelFile, and engine init
 * - Invalid/corrupted metadata cannot produce a verified status
 * - English-only model is rejected fail-closed
 * - Engine initialization fails closed on a corrupted installed model before JNI init
 * - Model status never reports verified=true without checksum verification
 * - Concurrent download + cancel safety
 * - Safe model deletion coordinated with an active inference lock
 */
public class NativeModelManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static byte[] makeValidGgmlBytes(int size, byte fill) {
        byte[] data = new byte[size];
        Arrays.fill(data, fill);
        data[0] = 'l';
        data[1] = 'm';
        data[2] = 'g';
        data[3] = 'g';
        return data;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    private static NativeModelManager.ModelSpec specFor(String id, String filename, byte[] payload) throws Exception {
        return new NativeModelManager.ModelSpec(
            id,
            "Test " + id,
            filename,
            "https://example.invalid/" + filename,
            payload.length,
            sha256Hex(payload),
            true
        );
    }

    @Test
    public void downloadSuccess_verify_persistAcrossRestart_andNeverRedownload() throws Exception {
        File modelsDir = tmp.newFolder("models_ok");
        byte[] payload = makeValidGgmlBytes(4096, (byte) 0x2A);
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", payload);
        AtomicInteger transportCalls = new AtomicInteger(0);

        NativeModelManager.DownloadTransport transport = (url, expected, cancelled, consumer) -> {
            transportCalls.incrementAndGet();
            consumer.onOpen(payload.length);
            consumer.onChunk(payload, payload.length);
        };

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            transport,
            Collections.singletonList(spec),
            0L
        );

        assertEquals("not_installed", mgr.getModelStatus().state);
        NativeModelManager.ModelStatus st = mgr.downloadModel(spec.id, null);
        assertEquals("installed", st.state);
        assertTrue(st.verified);
        assertEquals(1, transportCalls.get());
        assertFalse("Temp .part file must be removed after atomic rename",
            new File(modelsDir, spec.filename + ".part").exists());

        // Second download call must NOT re-download an already verified model
        NativeModelManager.ModelStatus st2 = mgr.downloadModel(spec.id, null);
        assertEquals("installed", st2.state);
        assertEquals("Valid installed model must never be re-downloaded", 1, transportCalls.get());

        // Simulate app restart with a fresh NativeModelManager instance
        NativeModelManager restarted = new NativeModelManager(
            modelsDir,
            f -> null,
            transport,
            Collections.singletonList(spec),
            0L
        );
        NativeModelManager.ModelStatus persisted = restarted.getModelStatus();
        assertEquals("installed", persisted.state);
        assertTrue(persisted.verified);
        assertEquals(spec.id, persisted.modelId);
        assertNotNull(restarted.getInstalledModelFile());
        assertEquals("installed", restarted.verifyInstalledModel().state);
    }

    @Test
    public void sameSizeModelWithSingleChangedByte_rejectedByStatusVerifyFileAndEngineInit() throws Exception {
        File modelsDir = tmp.newFolder("models_bitflip");
        byte[] payload = makeValidGgmlBytes(4096, (byte) 0x2A);
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", payload);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                consumer.onOpen(payload.length);
                consumer.onChunk(payload, payload.length);
            },
            Collections.singletonList(spec),
            0L
        );

        assertEquals("installed", mgr.downloadModel(spec.id, null).state);
        File installed = mgr.getInstalledModelFile();
        assertNotNull(installed);

        // Corrupt a single byte AFTER the GGML magic header while keeping exact byte length identical
        try (RandomAccessFile raf = new RandomAccessFile(installed, "rw")) {
            raf.seek(100);
            raf.writeByte(0xFF);
        }
        assertEquals("File length must remain identical", payload.length, installed.length());

        // getModelStatus() must NEVER report verified=true after corruption
        NativeModelManager.ModelStatus status = mgr.getModelStatus();
        assertEquals("failed", status.state);
        assertFalse("Corrupted same-size model must never report verified=true", status.verified);
        assertTrue("Error must report SHA-256 mismatch", status.errorMessage.contains("SHA-256"));

        // verifyInstalledModel() and getInstalledModelFile() must both reject it
        assertFalse(mgr.verifyInstalledModel().verified);
        assertNull("getInstalledModelFile() must never return a corrupted model path", mgr.getInstalledModelFile());

        // NativeWhisperEngine.ensureInitialized() must fail closed BEFORE JNI initialization
        NativeWhisperEngine engine = new NativeWhisperEngine();
        NativeWhisperEngine.InitResult init = engine.ensureInitialized(null, mgr);
        assertFalse("Engine must fail closed on corrupted installed model", init.ok);
        assertEquals(NativeWhisperEngine.STATUS_ERR_MODEL_CORRUPT, init.statusCode);
        assertTrue(init.errorMessage.contains("SHA-256"));
    }

    @Test
    public void invalidMetadata_cannotProduceVerifiedStatus() throws Exception {
        File modelsDir = tmp.newFolder("models_bad_meta");
        byte[] payload = makeValidGgmlBytes(2048, (byte) 0x33);
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", payload);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                consumer.onOpen(payload.length);
                consumer.onChunk(payload, payload.length);
            },
            Collections.singletonList(spec),
            0L
        );
        assertEquals("installed", mgr.downloadModel(spec.id, null).state);

        // Overwrite installed_model.json with invalid JSON
        File meta = new File(modelsDir, "installed_model.json");
        try (FileOutputStream fos = new FileOutputStream(meta)) {
            fos.write("{not-valid-json".getBytes(StandardCharsets.UTF_8));
        }

        NativeModelManager.ModelStatus st = mgr.getModelStatus();
        assertEquals("failed", st.state);
        assertFalse("Invalid metadata must never produce verified=true", st.verified);
        assertNull(mgr.getInstalledModelFile());

        // Overwrite with mismatched SHA-256 metadata
        try (FileOutputStream fos = new FileOutputStream(meta)) {
            fos.write(("{\"modelId\":\"ggml-base-q5_1\",\"filename\":\"ggml-base-q5_1.bin\",\"expectedBytes\":"
                + payload.length + ",\"expectedSha256\":\"0000\"}").getBytes(StandardCharsets.UTF_8));
        }
        NativeModelManager.ModelStatus st2 = mgr.getModelStatus();
        assertEquals("failed", st2.state);
        assertFalse("Tampered metadata must never produce verified=true", st2.verified);
        assertNull(mgr.getInstalledModelFile());
    }

    @Test
    public void modelStatus_neverReportsVerifiedWithoutChecksumVerification() throws Exception {
        File modelsDir = tmp.newFolder("models_unverified_file");
        byte[] expectedPayload = makeValidGgmlBytes(2048, (byte) 0x10);
        byte[] spoofedPayload = makeValidGgmlBytes(2048, (byte) 0x20); // valid GGML magic & exact same size, wrong digest
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", expectedPayload);

        // Place spoofed file directly into filesDir/models/ without going through downloadModel
        try (FileOutputStream fos = new FileOutputStream(new File(modelsDir, spec.filename))) {
            fos.write(spoofedPayload);
        }

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            null,
            Collections.singletonList(spec),
            0L
        );

        NativeModelManager.ModelStatus st = mgr.getModelStatus();
        assertFalse("getModelStatus() must never trust size+magic without SHA-256 verification", st.verified);
        assertEquals("failed", st.state);
        assertNull(mgr.getInstalledModelFile());
    }

    @Test
    public void replacementFailure_rollsBackAndRestoresPreviousValidModel() throws Exception {
        File modelsDir = tmp.newFolder("models_rollback");
        byte[] payloadV1 = makeValidGgmlBytes(2048, (byte) 0x1A);
        NativeModelManager.ModelSpec specV1 = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", payloadV1);

        // First install v1 cleanly
        NativeModelManager initialMgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                consumer.onOpen(payloadV1.length);
                consumer.onChunk(payloadV1, payloadV1.length);
            },
            Collections.singletonList(specV1),
            0L
        );
        assertEquals("installed", initialMgr.downloadModel(specV1.id, null).state);
        File existingFile = new File(modelsDir, specV1.filename);

        // Inject a FileRenamer that succeeds on backup (dst -> dst.bak) and rollback (dst.bak -> dst),
        // but fails on promoting the new .part file (part -> dst)
        NativeModelManager failingReplaceMgr = new NativeModelManager(
            modelsDir,
            f -> null,
            null,
            Collections.singletonList(specV1),
            0L,
            (src, dst) -> {
                if (src.getName().endsWith(".part") && dst.getName().equals(specV1.filename)) {
                    return false;
                }
                return src.renameTo(dst);
            }
        );

        File partFile = new File(modelsDir, specV1.filename + ".part");
        try (FileOutputStream fos = new FileOutputStream(partFile)) {
            fos.write(makeValidGgmlBytes(2048, (byte) 0x99));
        }

        boolean threw = false;
        try {
            failingReplaceMgr.safeReplaceWithRollback(partFile, existingFile);
        } catch (IOException expected) {
            threw = true;
        }
        assertTrue("Failed rename must throw IOException", threw);
        assertTrue("Previous valid model must be restored after rollback", existingFile.isFile());
        assertEquals("Restored model must still pass full SHA-256 verification",
            "installed", initialMgr.verifyInstalledModel().state);
    }

    @Test
    public void corruptedDownload_rejectedAndPartFileCleanedUp() throws Exception {
        File modelsDir = tmp.newFolder("models_corrupt");
        byte[] expectedPayload = makeValidGgmlBytes(2048, (byte) 0x11);
        byte[] corruptedPayload = makeValidGgmlBytes(2048, (byte) 0x99);
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", expectedPayload);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                consumer.onOpen(corruptedPayload.length);
                consumer.onChunk(corruptedPayload, corruptedPayload.length);
            },
            Collections.singletonList(spec),
            0L
        );

        NativeModelManager.ModelStatus st = mgr.downloadModel(spec.id, null);
        assertEquals("failed", st.state);
        assertTrue("Error must mention SHA-256 mismatch", st.errorMessage.contains("SHA-256"));
        assertNull(mgr.getInstalledModelFile());
        assertFalse(new File(modelsDir, spec.filename + ".part").exists());
    }

    @Test
    public void interruptedDownload_recoversCleanlyOnRetry() throws Exception {
        File modelsDir = tmp.newFolder("models_retry");
        byte[] payload = makeValidGgmlBytes(4096, (byte) 0x44);
        NativeModelManager.ModelSpec spec = specFor("ggml-tiny-q5_1", "ggml-tiny-q5_1.bin", payload);
        AtomicInteger attempts = new AtomicInteger(0);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                int n = attempts.incrementAndGet();
                consumer.onOpen(payload.length);
                if (n == 1) {
                    consumer.onChunk(Arrays.copyOf(payload, 512), 512);
                    throw new IOException("Simulated network drop");
                }
                consumer.onChunk(payload, payload.length);
            },
            Collections.singletonList(spec),
            0L
        );

        NativeModelManager.ModelStatus st = mgr.downloadModel(spec.id, null);
        assertEquals("installed", st.state);
        assertEquals(2, attempts.get());
        assertNotNull(mgr.getInstalledModelFile());
    }

    @Test
    public void atomicReplacement_preservesExistingInstalledModelWhenNewDownloadFails() throws Exception {
        File modelsDir = tmp.newFolder("models_preserve");
        byte[] basePayload = makeValidGgmlBytes(2048, (byte) 0x31);
        byte[] tinyExpected = makeValidGgmlBytes(1024, (byte) 0x52);
        byte[] tinyBad = makeValidGgmlBytes(1024, (byte) 0x77);
        NativeModelManager.ModelSpec baseSpec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", basePayload);
        NativeModelManager.ModelSpec tinySpec = specFor("ggml-tiny-q5_1", "ggml-tiny-q5_1.bin", tinyExpected);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                if (url.contains("base")) {
                    consumer.onOpen(basePayload.length);
                    consumer.onChunk(basePayload, basePayload.length);
                } else {
                    consumer.onOpen(tinyBad.length);
                    consumer.onChunk(tinyBad, tinyBad.length);
                }
            },
            Arrays.asList(baseSpec, tinySpec),
            0L
        );

        assertEquals("installed", mgr.downloadModel(baseSpec.id, null).state);
        NativeModelManager.ModelStatus failedReplace = mgr.downloadModel(tinySpec.id, null);
        assertEquals("failed", failedReplace.state);

        NativeModelManager.ModelStatus after = mgr.verifyInstalledModel();
        assertEquals("installed", after.state);
        assertEquals(baseSpec.id, after.modelId);
        assertTrue(new File(modelsDir, baseSpec.filename).isFile());
    }

    @Test
    public void multilingualValidationFailure_rejectsEnglishOnlyModelFailClosed() throws Exception {
        File modelsDir = tmp.newFolder("models_en_only");
        byte[] payload = makeValidGgmlBytes(2048, (byte) 0x61);
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", payload);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> "Rejected English-only model (is_multilingual=false).",
            (url, expected, cancelled, consumer) -> {
                consumer.onOpen(payload.length);
                consumer.onChunk(payload, payload.length);
            },
            Collections.singletonList(spec),
            0L
        );

        NativeModelManager.ModelStatus st = mgr.downloadModel(spec.id, null);
        assertEquals("failed", st.state);
        assertFalse(st.multilingual);
        assertTrue(st.errorMessage.contains("English-only"));
        assertNull(mgr.getInstalledModelFile());
    }

    @Test
    public void concurrentDownloadAndCancel_abortsCleanlyWithoutLeavingPartFile() throws Exception {
        File modelsDir = tmp.newFolder("models_cancel");
        byte[] payload = makeValidGgmlBytes(8192, (byte) 0x15);
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", payload);
        CountDownLatch started = new CountDownLatch(1);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                consumer.onOpen(payload.length);
                started.countDown();
                for (int i = 0; i < 64; i++) {
                    if (cancelled.get()) throw new IOException("Cancelled");
                    consumer.onChunk(new byte[128], 128);
                    try { Thread.sleep(15L); } catch (InterruptedException ignored) {}
                }
            },
            Collections.singletonList(spec),
            0L
        );

        AtomicReference<NativeModelManager.ModelStatus> result = new AtomicReference<>();
        Thread dlThread = new Thread(() -> result.set(mgr.downloadModel(spec.id, null)));
        dlThread.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertTrue("cancelDownload() must return true while download is active", mgr.cancelDownload());
        dlThread.join(3000L);

        assertNotNull(result.get());
        assertEquals("failed", result.get().state);
        assertTrue(result.get().errorMessage.toLowerCase(Locale.US).contains("cancelled"));
        assertFalse(new File(modelsDir, spec.filename + ".part").exists());
        assertNull(mgr.getInstalledModelFile());
    }

    @Test
    public void deleteModelWhileInferenceActive_waitsForReleaseHookBeforeDeletingFile() throws Exception {
        File modelsDir = tmp.newFolder("models_delete_active");
        byte[] payload = makeValidGgmlBytes(2048, (byte) 0x22);
        NativeModelManager.ModelSpec spec = specFor("ggml-base-q5_1", "ggml-base-q5_1.bin", payload);

        NativeModelManager mgr = new NativeModelManager(
            modelsDir,
            f -> null,
            (url, expected, cancelled, consumer) -> {
                consumer.onOpen(payload.length);
                consumer.onChunk(payload, payload.length);
            },
            Collections.singletonList(spec),
            0L
        );
        assertEquals("installed", mgr.downloadModel(spec.id, null).state);
        File modelFile = mgr.getInstalledModelFile();
        assertNotNull(modelFile);

        ReentrantLock inferenceLock = new ReentrantLock();
        AtomicBoolean fileExistedDuringInference = new AtomicBoolean(false);
        AtomicBoolean engineReleasedBeforeDelete = new AtomicBoolean(false);
        CountDownLatch inferenceStarted = new CountDownLatch(1);

        Thread activeInference = new Thread(() -> {
            inferenceLock.lock();
            try {
                inferenceStarted.countDown();
                try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                fileExistedDuringInference.set(modelFile.isFile());
            } finally {
                inferenceLock.unlock();
            }
        });
        activeInference.start();
        assertTrue(inferenceStarted.await(2, TimeUnit.SECONDS));

        boolean deleted = mgr.deleteModel(() -> {
            inferenceLock.lock();
            try {
                engineReleasedBeforeDelete.set(true);
            } finally {
                inferenceLock.unlock();
            }
        });
        activeInference.join(2000L);

        assertTrue("Model file must still exist while inference holds the engine lock", fileExistedDuringInference.get());
        assertTrue("Release hook must run before deleting file", engineReleasedBeforeDelete.get());
        assertTrue("deleteModel must remove installed model", deleted);
        assertFalse("Model file must be deleted after release", modelFile.exists());
        assertEquals("not_installed", mgr.getModelStatus().state);
    }
}

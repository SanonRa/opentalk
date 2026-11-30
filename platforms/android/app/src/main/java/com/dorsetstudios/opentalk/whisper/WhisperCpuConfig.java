// Copyright (c) 2026 Dorset Studios for OpenTalk-authored changes only.
// This file includes code derived from LiveBard; upstream rights and licence are unestablished. See docs/release/third-party-notices.md.
package com.dorsetstudios.opentalk.whisper;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

/**
 * big.LITTLE CPU thread count heuristic ported from LiveBard WhisperCpuConfig.kt.
 */
public final class WhisperCpuConfig {
    private WhisperCpuConfig() {}

    public static int computeOptimalThreads(boolean isThermallyConstrained, boolean isLowMemory) {
        int available = Runtime.getRuntime().availableProcessors();
        int highPerf = Math.max(2, countHighPerformanceCores(available));
        int baseThreads = Math.max(2, Math.min(highPerf, Math.min(available, 8)));
        if (isThermallyConstrained || isLowMemory) {
            return Math.max(2, baseThreads / 2);
        }
        return Math.min(4, baseThreads);
    }

    private static int countHighPerformanceCores(int fallbackAvailable) {
        try {
            File cpuDir = new File("/sys/devices/system/cpu");
            File[] files = cpuDir.listFiles(f -> f.getName().matches("cpu[0-9]+"));
            if (files == null || files.length == 0) {
                return Math.min(4, Math.max(2, fallbackAvailable));
            }
            List<Long> freqs = new ArrayList<>();
            long minFreq = Long.MAX_VALUE;
            long maxFreq = Long.MIN_VALUE;
            for (File core : files) {
                File maxFreqFile = new File(core, "cpufreq/cpuinfo_max_freq");
                if (maxFreqFile.exists()) {
                    try (BufferedReader br = new BufferedReader(new FileReader(maxFreqFile))) {
                        String line = br.readLine();
                        if (line != null) {
                            long val = Long.parseLong(line.trim());
                            freqs.add(val);
                            if (val < minFreq) minFreq = val;
                            if (val > maxFreq) maxFreq = val;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            if (freqs.isEmpty()) {
                return Math.min(4, Math.max(2, fallbackAvailable));
            }
            if (minFreq == maxFreq) {
                return freqs.size();
            }
            int count = 0;
            for (long f : freqs) {
                if (f > minFreq) count++;
            }
            return Math.max(2, count);
        } catch (Exception ignored) {
            return Math.min(4, Math.max(2, fallbackAvailable));
        }
    }
}

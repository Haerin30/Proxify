package com.proxify.audio;

import com.proxify.ProxifyMod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the bundled Windows WASAPI Process Loopback helper executable and buffers
 * incoming 48 kHz, 16-bit signed mono PCM frames (960 samples = 20 ms each) with a
 * small jitter buffer so Simple Voice Chat's MicThread never drops/resets Opus mid-song.
 */
public final class WasapiCaptureManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(WasapiCaptureManager.class);

    public static final int SAMPLE_RATE = 48000;
    public static final int FRAME_SAMPLES = 960; // 20 ms at 48 kHz mono
    private static final int FRAME_BYTES = FRAME_SAMPLES * 2;
    private static final int MAX_QUEUED_FRAMES = 12;      // 240 ms max queue depth
    private static final int JITTER_PREFILL_FRAMES = 3;   // 60 ms pre-buffer on stream start/resume
    private static final int MAX_UNDERRUN_HOLD_FRAMES = 3; // tolerate 60 ms clock jitter before pausing

    private static final String HELPER_RESOURCE = "/natives/windows-x64/proxify-wasapi-capture.exe";
    private static final String HELPER_FILENAME = "proxify-wasapi-capture-v2.exe";
    private static final short[] SILENCE_FRAME = new short[FRAME_SAMPLES];

    public enum CaptureState {
        STOPPED,
        STARTING,
        WAITING_FOR_PROCESS,
        CAPTURING,
        UNSUPPORTED_OS,
        ERROR
    }

    private final ArrayBlockingQueue<short[]> frameQueue = new ArrayBlockingQueue<>(MAX_QUEUED_FRAMES);
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile CaptureState state = CaptureState.STOPPED;
    private volatile String statusDetail = "";
    private volatile String currentProcessName = "Spotify.exe";
    private volatile Process helperProcess;

    // Live audio diagnostics for HUD & Settings screen
    private volatile float liveAudioLevel = 0.0f;
    private volatile long lastAudioPacketMs = 0L;

    // Jitter buffer state (accessed from SVC MicThread)
    private volatile boolean streamActive = false;
    private volatile int consecutiveUnderruns = 0;

    private Thread pcmReaderThread;
    private Thread statusReaderThread;

    public static boolean isWindows() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win");
    }

    public synchronized void start(String processName) {
        if (!isWindows()) {
            state = CaptureState.UNSUPPORTED_OS;
            statusDetail = "Windows 10/11 required";
            return;
        }

        String sanitized = (processName == null || processName.isBlank()) ? "Spotify.exe" : processName.trim();
        if (running.get() && sanitized.equalsIgnoreCase(currentProcessName)) {
            return;
        }

        stop();

        currentProcessName = sanitized;
        state = CaptureState.STARTING;
        statusDetail = sanitized;
        frameQueue.clear();
        streamActive = false;
        consecutiveUnderruns = 0;
        liveAudioLevel = 0.0f;

        try {
            Path helperExe = extractHelperBinary();
            ProcessBuilder pb = new ProcessBuilder(
                    helperExe.toAbsolutePath().toString(),
                    "--process",
                    sanitized
            );
            pb.redirectErrorStream(false);
            Process process = pb.start();
            this.helperProcess = process;
            running.set(true);

            statusReaderThread = new Thread(() -> readStatusLoop(process), "Proxify-StatusReader");
            statusReaderThread.setDaemon(true);
            statusReaderThread.start();

            pcmReaderThread = new Thread(() -> readPcmLoop(process), "Proxify-PcmReader");
            pcmReaderThread.setDaemon(true);
            pcmReaderThread.start();

            LOGGER.info("[Proxify] Started WASAPI process loopback capture for {}", sanitized);
        } catch (IOException e) {
            LOGGER.error("[Proxify] Failed to start WASAPI capture helper", e);
            state = CaptureState.ERROR;
            statusDetail = e.getMessage() != null ? e.getMessage() : "Failed to launch helper";
            running.set(false);
        }
    }

    public synchronized void stop() {
        running.set(false);
        Process proc = this.helperProcess;
        this.helperProcess = null;

        if (proc != null) {
            try {
                OutputStream stdin = proc.getOutputStream();
                stdin.write('q');
                stdin.flush();
                stdin.close();
            } catch (IOException ignored) {
            }
            if (proc.isAlive()) {
                proc.destroy();
                try {
                    if (!proc.waitFor(400, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    proc.destroyForcibly();
                }
            }
        }

        frameQueue.clear();
        streamActive = false;
        consecutiveUnderruns = 0;
        liveAudioLevel = 0.0f;
        if (state != CaptureState.UNSUPPORTED_OS) {
            state = CaptureState.STOPPED;
            statusDetail = "";
        }
    }

    public synchronized void restartIfRunning(String newProcessName) {
        if (running.get()) {
            start(newProcessName);
        } else {
            currentProcessName = (newProcessName == null || newProcessName.isBlank()) ? "Spotify.exe" : newProcessName.trim();
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public CaptureState getState() {
        return state;
    }

    public String getStatusDetail() {
        return statusDetail;
    }

    public String getCurrentProcessName() {
        return currentProcessName;
    }

    public boolean isReceivingAudio() {
        return running.get() && (System.currentTimeMillis() - lastAudioPacketMs) < 500L;
    }

    /**
     * Normalized 0.0..1.0 live audio level for UI metering.
     */
    public float getLiveAudioLevel() {
        if (!isReceivingAudio()) {
            return 0.0f;
        }
        return liveAudioLevel;
    }

    /**
     * Non-blocking jitter-buffered poll called from Simple Voice Chat's MergeClientSoundEvent every 20 ms.
     * Returns null when Spotify is paused/silent so Simple Voice Chat stops transmitting cleanly.
     */
    public short[] pollFrame() {
        if (!running.get()) {
            streamActive = false;
            consecutiveUnderruns = 0;
            return null;
        }

        if (!streamActive) {
            if (frameQueue.size() < JITTER_PREFILL_FRAMES) {
                return null;
            }
            streamActive = true;
            consecutiveUnderruns = 0;
        }

        short[] frame = frameQueue.poll();
        if (frame != null) {
            consecutiveUnderruns = 0;
            return frame;
        }

        // Brief clock-jitter bridge so SVC doesn't send premature stop packets / reset Opus
        consecutiveUnderruns++;
        if (consecutiveUnderruns <= MAX_UNDERRUN_HOLD_FRAMES) {
            return SILENCE_FRAME;
        }

        streamActive = false;
        consecutiveUnderruns = 0;
        return null;
    }

    private void readPcmLoop(Process process) {
        byte[] raw = new byte[FRAME_BYTES];
        try (InputStream in = process.getInputStream()) {
            while (running.get()) {
                int offset = 0;
                while (offset < FRAME_BYTES) {
                    int read = in.read(raw, offset, FRAME_BYTES - offset);
                    if (read < 0) {
                        throw new EOFException("WASAPI helper stdout closed");
                    }
                    offset += read;
                }

                short[] samples = new short[FRAME_SAMPLES];
                int peak = 0;
                for (int i = 0; i < FRAME_SAMPLES; i++) {
                    int lo = raw[i * 2] & 0xFF;
                    int hi = raw[i * 2 + 1];
                    short s = (short) ((hi << 8) | lo);
                    samples[i] = s;
                    int abs = s == Short.MIN_VALUE ? Short.MAX_VALUE : Math.abs(s);
                    if (abs > peak) {
                        peak = abs;
                    }
                }

                float level = Math.min(1.0f, peak / 24000.0f);
                liveAudioLevel = (liveAudioLevel * 0.6f) + (level * 0.4f);
                if (peak > 4) {
                    lastAudioPacketMs = System.currentTimeMillis();
                }

                // Drop oldest frame if queue is full so playback stays near real-time
                while (!frameQueue.offer(samples)) {
                    frameQueue.poll();
                }
            }
        } catch (EOFException ignored) {
            // Normal exit when helper stops
        } catch (IOException e) {
            if (running.get()) {
                LOGGER.warn("[Proxify] WASAPI PCM stream ended unexpectedly: {}", e.getMessage());
            }
        } finally {
            liveAudioLevel = 0.0f;
            if (running.get() && state != CaptureState.ERROR) {
                state = CaptureState.STOPPED;
                running.set(false);
            }
        }
    }

    private void readStatusLoop(Process process) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("STATUS:WAITING:")) {
                    state = CaptureState.WAITING_FOR_PROCESS;
                    statusDetail = line.substring("STATUS:WAITING:".length());
                } else if (line.startsWith("STATUS:CAPTURING:")) {
                    state = CaptureState.CAPTURING;
                    String[] parts = line.split(":", 5);
                    statusDetail = parts.length >= 4 ? parts[3] : currentProcessName;
                    LOGGER.info("[Proxify] WASAPI capturing audio: {}", line);
                } else if (line.startsWith("STATUS:RECONNECTING")) {
                    state = CaptureState.WAITING_FOR_PROCESS;
                    statusDetail = currentProcessName;
                    frameQueue.clear();
                    streamActive = false;
                } else if (line.startsWith("STATUS:ERROR:")) {
                    state = CaptureState.ERROR;
                    statusDetail = line.substring("STATUS:ERROR:".length());
                    LOGGER.error("[Proxify] WASAPI helper error: {}", statusDetail);
                } else {
                    LOGGER.debug("[Proxify-WASAPI] {}", line);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private Path extractHelperBinary() throws IOException {
        Path cacheDir = Path.of(System.getProperty("java.io.tmpdir"), ProxifyMod.MOD_ID);
        Files.createDirectories(cacheDir);
        Path targetExe = cacheDir.resolve(HELPER_FILENAME);

        byte[] bundledBytes;
        try (InputStream resourceStream = WasapiCaptureManager.class.getResourceAsStream(HELPER_RESOURCE)) {
            if (resourceStream == null) {
                throw new IOException("Missing bundled native helper: " + HELPER_RESOURCE);
            }
            bundledBytes = resourceStream.readAllBytes();
        }

        try {
            if (!Files.exists(targetExe) || Files.size(targetExe) != bundledBytes.length) {
                Files.write(targetExe, bundledBytes);
            }
            return targetExe;
        } catch (IOException e) {
            Path fallbackExe = Files.createTempFile(cacheDir, "proxify-wasapi-", ".exe");
            fallbackExe.toFile().deleteOnExit();
            Files.write(fallbackExe, bundledBytes);
            return fallbackExe;
        }
    }
}

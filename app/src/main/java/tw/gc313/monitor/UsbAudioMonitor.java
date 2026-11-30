package tw.gc313.monitor;

import android.annotation.SuppressLint;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.stream.Collectors;

final class UsbAudioMonitor {
    private static final String TAG = "UsbAudioMonitor";
    private static final int PCM = AudioFormat.ENCODING_PCM_16BIT;
    private static final int BLOCK_MS = 10;
    private static final int ROUTE_WAIT_MS = 500;
    private static final long RETRY_NANOS = 4_000_000L;

    enum State { STARTING, PLAYING, FAILED }

    private final Handler main;
    private final Consumer<State> stateChanged;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Session active;

    UsbAudioMonitor(Handler main, Consumer<State> stateChanged) {
        this.main = main;
        this.stateChanged = stateChanged;
    }

    static AudioDeviceInfo findInput(AudioManager audio, UsbManager usb, UsbDevice video) {
        List<AudioDeviceInfo> inputs = Arrays.stream(audio.getDevices(AudioManager.GET_DEVICES_INPUTS))
            .filter(device -> device.getType() == AudioDeviceInfo.TYPE_USB_DEVICE
                || device.getType() == AudioDeviceInfo.TYPE_USB_HEADSET)
            .collect(Collectors.toList());
        String videoName = normalize(video.getProductName());
        List<AudioDeviceInfo> matches = inputs.stream().filter(device -> {
            String name = normalize(device.getProductName());
            return (videoName.length() >= 6 && name.contains(videoName))
                || (isGc313Name(videoName) && isGc313Name(name));
        }).collect(Collectors.toList());
        if (matches.size() == 1) return matches.get(0);

        // Some USB audio descriptors use a generic display name. Only infer the
        // match when USB exposes one capture input and it belongs to this device.
        if (matches.isEmpty() && inputs.size() == 1 && hasAudioCaptureEndpoint(video)
            && usb.getDeviceList().values().stream()
                .filter(UsbAudioMonitor::hasAudioCaptureEndpoint).count() == 1) {
            return inputs.get(0);
        }
        return null;
    }

    private static String normalize(CharSequence name) {
        return name == null ? "" : name.toString().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static boolean isGc313Name(String name) {
        return name.contains("gc313") || name.contains("elitego");
    }

    private static boolean hasAudioCaptureEndpoint(UsbDevice device) {
        for (int index = 0; index < device.getInterfaceCount(); index++) {
            var usbInterface = device.getInterface(index);
            if (usbInterface.getInterfaceClass() != UsbConstants.USB_CLASS_AUDIO
                || usbInterface.getInterfaceSubclass() != 2) continue;
            for (int endpoint = 0; endpoint < usbInterface.getEndpointCount(); endpoint++) {
                var pipe = usbInterface.getEndpoint(endpoint);
                if (pipe.getDirection() == UsbConstants.USB_DIR_IN
                    && pipe.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC
                    && (pipe.getAttributes() & 0x30) == 0) return true;
            }
        }
        return false;
    }

    // Calls from the Activity and notifications all run on the main thread.
    void start(AudioDeviceInfo input) {
        if (active != null && active.input.getId() == input.getId()) return;
        stop();

        Session session = new Session(input);
        active = session;
        stateChanged.accept(State.STARTING);
        worker.execute(() -> run(session));
    }

    void stop() {
        if (active == null) return;
        active.stopped = true;
        active = null;
    }

    void close() {
        stop();
        worker.shutdownNow();
    }

    private void report(Session session, State state) {
        main.post(() -> {
            if (session != active) return;
            if (state == State.FAILED) active = null;
            stateChanged.accept(state);
        });
    }

    private void run(Session session) {
        if (session.stopped) return;
        try {
            LinkedHashSet<Integer> sampleRates = rates(session.input);
            formats:
            for (int channels : new int[] {2, 1}) {
                for (int rate : sampleRates) {
                    if (session.stopped) return;
                    if (tryMonitor(session, channels, rate)) break formats;
                }
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "USB audio monitoring failed", error);
        }
        if (!session.stopped) report(session, State.FAILED);
    }

    private static LinkedHashSet<Integer> rates(AudioDeviceInfo input) {
        LinkedHashSet<Integer> rates = new LinkedHashSet<>();
        rates.add(48_000);
        rates.add(44_100);
        for (int rate : input.getSampleRates()) {
            if (rate >= 8_000 && rate <= 192_000) rates.add(rate);
        }
        return rates;
    }

    // MonitorActivity checks RECORD_AUDIO before scheduling a session.
    @SuppressLint("MissingPermission")
    private boolean tryMonitor(Session session, int channels, int rate) {
        int inputMask = channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        int outputMask = channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int recordMinimum = AudioRecord.getMinBufferSize(rate, inputMask, PCM);
        int trackMinimum = AudioTrack.getMinBufferSize(rate, outputMask, PCM);
        if (recordMinimum <= 0 || trackMinimum <= 0) return false;

        int blockSamples = rate * BLOCK_MS / 1_000 * channels;
        int bufferBytes = 4 * blockSamples * Short.BYTES;
        AudioRecord recorder = null;
        AudioTrack speaker = null;
        boolean playing = false;
        try {
            recorder = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                .setAudioFormat(format(rate, inputMask))
                .setBufferSizeInBytes(Math.max(recordMinimum, bufferBytes))
                .build();
            if (!recorder.setPreferredDevice(session.input) || session.stopped) return false;
            recorder.startRecording();
            if (!waitForUsbRoute(session, recorder)) return false;

            speaker = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(format(rate, outputMask))
                .setBufferSizeInBytes(Math.max(trackMinimum, bufferBytes))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
            if (session.stopped || !isOnUsbRoute(session, recorder)) return false;
            speaker.play();
            playing = true;
            report(session, State.PLAYING);
            relay(session, recorder, speaker, new short[blockSamples]);
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            // An advertised device may reject a format. Once playback has started,
            // a route or stream error ends this session and lets the user retry.
            Log.d(TAG, "USB audio format or stream unavailable", error);
        } finally {
            try {
                if (speaker != null) {
                    try {
                        if (playing) {
                            speaker.pause();
                            speaker.flush();
                        }
                    } finally {
                        speaker.release();
                    }
                }
            } finally {
                if (recorder != null) recorder.release();
            }
        }
        return playing;
    }

    private static AudioFormat format(int rate, int channelMask) {
        return new AudioFormat.Builder().setEncoding(PCM).setSampleRate(rate).setChannelMask(channelMask).build();
    }

    private static boolean waitForUsbRoute(Session session, AudioRecord recorder) {
        long deadline = SystemClock.uptimeMillis() + ROUTE_WAIT_MS;
        while (!session.stopped && SystemClock.uptimeMillis() < deadline) {
            if (isOnUsbRoute(session, recorder)) return true;
            LockSupport.parkNanos(RETRY_NANOS);
        }
        return false;
    }

    private static boolean isOnUsbRoute(Session session, AudioRecord recorder) {
        AudioDeviceInfo routed = recorder.getRoutedDevice();
        return routed != null && routed.getId() == session.input.getId();
    }

    private static void relay(Session session, AudioRecord recorder, AudioTrack speaker, short[] buffer) {
        while (!session.stopped && isOnUsbRoute(session, recorder)) {
            int received = recorder.read(buffer, 0, buffer.length, AudioRecord.READ_NON_BLOCKING);
            if (received < 0) return;
            if (received == 0) {
                LockSupport.parkNanos(RETRY_NANOS);
                continue;
            }
            int offset = 0;
            // Recheck after reading and before each write so a new system route
            // cannot pass built-in microphone samples to the output.
            while (offset < received && !session.stopped && isOnUsbRoute(session, recorder)) {
                int written = speaker.write(buffer, offset, received - offset, AudioTrack.WRITE_NON_BLOCKING);
                if (written < 0) return;
                if (written == 0) LockSupport.parkNanos(RETRY_NANOS);
                offset += written;
            }
        }
    }

    private static final class Session {
        final AudioDeviceInfo input;
        volatile boolean stopped;

        Session(AudioDeviceInfo input) {
            this.input = input;
        }
    }
}

package audiotest.voip.gts4lv;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;

/**
 * Minimal test for voice-communication audio (VOIP_RX playback and VOIP_TX capture).
 *
 * Everything is logged under the tag {@value #TAG}. The activity can be driven from adb:
 * <pre>
 * adb shell am start -n audiotest.voip.gts4lv/.MainActivity \
 *     --es mode comm --es out speaker --es usage voice --es source voice \
 *     --ei rate 16000 --es action play --ei secs 5
 * </pre>
 */
public class MainActivity extends Activity {

    static final String TAG = "VoipAudioTest";

    private static final double TONE_HZ = 1000.0;
    private static final double TONE_AMPLITUDE = 0.5; // -6 dBFS

    private AudioManager am;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // Current selection
    private boolean commMode = true;
    private boolean outBt = false;
    private boolean usageVoice = true;
    private boolean sourceVoice = true;
    private int rate = 16000;
    private boolean lowLatency = false;
    private boolean recordFirst = false;
    private int retries = 0;
    private int playRate = 0; // 0 = same as rate

    private RadioGroup rgMode, rgOut, rgUsage, rgSource, rgRate;
    private TextView tvLabel, tvLevel, tvLog;
    private final ArrayDeque<String> logLines = new ArrayDeque<>();

    private volatile boolean running = false;
    private Thread playThread, recThread;
    private Runnable autoStop;

    private final AudioManager.OnCommunicationDeviceChangedListener commListener =
            device -> log("communication device changed -> " + describe(device));

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        am.addOnCommunicationDeviceChangedListener(getMainExecutor(), commListener);
        buildUi();
        logDeviceInfo();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.BLUETOOTH_CONNECT}, 1);
        }
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        stopAll();
        am.clearCommunicationDevice();
        am.setMode(AudioManager.MODE_NORMAL);
        am.removeOnCommunicationDeviceChangedListener(commListener);
        log("destroyed, mode reset to NORMAL");
        super.onDestroy();
    }

    // ---------------------------------------------------------------- adb control

    private void handleIntent(Intent in) {
        if (in == null || in.getExtras() == null) return;
        String v;
        if ((v = in.getStringExtra("mode")) != null) commMode = v.startsWith("comm");
        if ((v = in.getStringExtra("out")) != null) outBt = v.equals("bt");
        if ((v = in.getStringExtra("usage")) != null) usageVoice = v.equals("voice");
        if ((v = in.getStringExtra("source")) != null) sourceVoice = v.equals("voice");
        int r = in.getIntExtra("rate", 0);
        if (r == 16000 || r == 48000) rate = r;
        lowLatency = in.getBooleanExtra("lowlat", false);
        recordFirst = in.getBooleanExtra("recfirst", false);
        retries = in.getIntExtra("retries", 0);
        int pr = in.getIntExtra("playrate", 0);
        playRate = (pr == 16000 || pr == 48000) ? pr : 0;
        syncUiFromState();
        if ((v = in.getStringExtra("label")) != null) {
            tvLabel.setText(v);
            log("label: " + v);
        }
        String action = in.getStringExtra("action");
        int secs = in.getIntExtra("secs", 0);
        log("intent: action=" + action + " secs=" + secs + " " + selection());
        if (action == null) return;
        switch (action) {
            case "play":     start(true, false, false, secs); break;
            case "record":   start(false, true, false, secs); break;
            case "call":     start(true, true, false, secs); break;
            case "loopback": start(false, true, true, secs); break;
            case "apply":    applyRouting(); break;
            case "stop":     stopAll(); break;
            default:         log("unknown action " + action);
        }
    }

    // ---------------------------------------------------------------- routing

    private void applyRouting() {
        int mode = commMode ? AudioManager.MODE_IN_COMMUNICATION : AudioManager.MODE_NORMAL;
        am.setMode(mode);
        log("setMode(" + modeName(mode) + ") -> getMode()=" + modeName(am.getMode()));
        if (!commMode) {
            am.clearCommunicationDevice();
            log("clearCommunicationDevice()");
            logAudioState();
            return;
        }
        int wanted = outBt ? AudioDeviceInfo.TYPE_BLUETOOTH_SCO : AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        AudioDeviceInfo target = null;
        List<AudioDeviceInfo> devs = am.getAvailableCommunicationDevices();
        StringBuilder sb = new StringBuilder("available communication devices:");
        for (AudioDeviceInfo d : devs) {
            sb.append(" [").append(describe(d)).append(']');
            if (d.getType() == wanted && target == null) target = d;
        }
        log(sb.toString());
        if (target == null) {
            log("WARNING: no communication device of type " + typeName(wanted));
        } else {
            boolean ok = am.setCommunicationDevice(target);
            log("setCommunicationDevice(" + describe(target) + ") -> " + ok);
        }
        logAudioState();
    }

    // ---------------------------------------------------------------- start / stop

    private void start(boolean play, boolean record, boolean loopback, int secs) {
        stopAll();
        if ((record || loopback)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            log("ERROR: RECORD_AUDIO not granted");
            return;
        }
        applyRouting();
        running = true;
        log("START play=" + play + " record=" + record + " loopback=" + loopback + " " + selection());
        final int r = rate;
        final int pr = playRate != 0 ? playRate : rate;
        final boolean uv = usageVoice, sv = sourceVoice;
        // Optionally start capture first and playback 500 ms later, as many VoIP apps do.
        final long playDelay = (play && (record || loopback) && recordFirst) ? 500 : 0;
        if (record || loopback) {
            recThread = new Thread(() -> recordLoop(r, sv, uv, loopback), "record");
            recThread.start();
        }
        if (play) {
            playThread = new Thread(() -> {
                if (playDelay > 0) {
                    try {
                        Thread.sleep(playDelay);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                toneLoop(pr, uv);
            }, "play");
            playThread.start();
        }
        if (secs > 0) {
            autoStop = this::stopAll;
            ui.postDelayed(autoStop, secs * 1000L);
        }
    }

    private void stopAll() {
        if (autoStop != null) {
            ui.removeCallbacks(autoStop);
            autoStop = null;
        }
        if (!running && playThread == null && recThread == null) return;
        running = false;
        joinQuietly(playThread);
        joinQuietly(recThread);
        playThread = null;
        recThread = null;
        log("STOP");
        logAudioState();
    }

    private static void joinQuietly(Thread t) {
        if (t == null) return;
        try {
            t.join(2000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- audio

    private AudioTrack buildTrack(int sampleRate, boolean voice) {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(voice ? AudioAttributes.USAGE_VOICE_COMMUNICATION : AudioAttributes.USAGE_MEDIA)
                .setContentType(voice ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build();
        int min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(min * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(lowLatency ? AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                        : AudioTrack.PERFORMANCE_MODE_NONE)
                .build();
        t.addOnRoutingChangedListener((android.media.AudioRouting.OnRoutingChangedListener) router ->
                log("track routing changed -> " + describe(router.getRoutedDevice())), ui);
        log(String.format(Locale.ROOT,
                "AudioTrack usage=%s rate=%d lowLatency=%b perfMode=%d minBuf=%d state=%d session=%d",
                voice ? "VOICE_COMMUNICATION" : "MEDIA", sampleRate, lowLatency, t.getPerformanceMode(),
                min, t.getState(), t.getAudioSessionId()));
        return t;
    }

    private void toneLoop(int sampleRate, boolean voice) {
        AudioTrack t = null;
        // Like many VoIP apps, optionally retry when the track is rejected.
        for (int attempt = 0; t == null; attempt++) {
            try {
                t = buildTrack(sampleRate, voice);
            } catch (Exception e) {
                log("ERROR building AudioTrack (attempt " + (attempt + 1) + "): " + e);
                if (attempt >= retries || !running) return;
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
        int frames = sampleRate / 50; // 20 ms
        short[] buf = new short[frames];
        double phase = 0, step = 2 * Math.PI * TONE_HZ / sampleRate;
        long written = 0, lastReport = System.currentTimeMillis();
        t.play();
        log("track play(): playState=" + t.getPlayState() + " routed=" + describe(t.getRoutedDevice()));
        while (running) {
            for (int i = 0; i < frames; i++) {
                buf[i] = (short) (Math.sin(phase) * TONE_AMPLITUDE * Short.MAX_VALUE);
                phase += step;
                if (phase > 2 * Math.PI) phase -= 2 * Math.PI;
            }
            int n = t.write(buf, 0, frames);
            if (n < 0) {
                log("ERROR AudioTrack.write -> " + n);
                break;
            }
            written += n;
            long now = System.currentTimeMillis();
            if (now - lastReport >= 1000) {
                lastReport = now;
                log(String.format(Locale.ROOT,
                        "track written=%d head=%d underruns=%d routed=%s",
                        written, t.getPlaybackHeadPosition(), t.getUnderrunCount(),
                        describe(t.getRoutedDevice())));
            }
        }
        log(String.format(Locale.ROOT, "track end written=%d head=%d underruns=%d",
                written, t.getPlaybackHeadPosition(), t.getUnderrunCount()));
        t.stop();
        t.release();
    }

    @SuppressWarnings("MissingPermission")
    private void recordLoop(int sampleRate, boolean voiceSource, boolean voiceUsage, boolean loopback) {
        int src = voiceSource ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.MIC;
        int min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec;
        try {
            rec = new AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(min * 2)
                    .build();
        } catch (Exception e) {
            log("ERROR building AudioRecord: " + e);
            return;
        }
        log(String.format(Locale.ROOT, "AudioRecord source=%s rate=%d minBuf=%d state=%d session=%d",
                voiceSource ? "VOICE_COMMUNICATION" : "MIC", sampleRate, min, rec.getState(),
                rec.getAudioSessionId()));
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            log("ERROR AudioRecord not initialized");
            rec.release();
            return;
        }
        AudioTrack out = null;
        if (loopback) {
            try {
                out = buildTrack(sampleRate, voiceUsage);
                out.play();
            } catch (Exception e) {
                log("ERROR loopback track: " + e);
            }
        }
        rec.startRecording();
        log("record startRecording(): recordingState=" + rec.getRecordingState()
                + " routed=" + describe(rec.getRoutedDevice()));
        int frames = sampleRate / 50;
        short[] buf = new short[frames];
        double sumSq = 0;
        int peak = 0, count = 0, zeroBlocks = 0, blocks = 0;
        long lastReport = System.currentTimeMillis();
        while (running) {
            int n = rec.read(buf, 0, frames);
            if (n < 0) {
                log("ERROR AudioRecord.read -> " + n);
                break;
            }
            boolean allZero = true;
            for (int i = 0; i < n; i++) {
                int s = buf[i];
                sumSq += (double) s * s;
                int a = Math.abs(s);
                if (a > peak) peak = a;
                if (s != 0) allZero = false;
            }
            count += n;
            blocks++;
            if (allZero) zeroBlocks++;
            if (out != null) out.write(buf, 0, n);
            long now = System.currentTimeMillis();
            if (now - lastReport >= 500 && count > 0) {
                lastReport = now;
                double rms = Math.sqrt(sumSq / count);
                String line = String.format(Locale.ROOT,
                        "mic rms=%.1f dBFS peak=%.1f dBFS zeroBlocks=%d/%d routed=%s",
                        dbfs(rms), dbfs(peak), zeroBlocks, blocks, describe(rec.getRoutedDevice()));
                log(line);
                ui.post(() -> tvLevel.setText(line));
                sumSq = 0;
                peak = 0;
                count = 0;
                zeroBlocks = 0;
                blocks = 0;
            }
        }
        rec.stop();
        rec.release();
        if (out != null) {
            out.stop();
            out.release();
        }
        log("record end");
    }

    private static double dbfs(double v) {
        return v <= 0 ? -120.0 : 20 * Math.log10(v / 32768.0);
    }

    // ---------------------------------------------------------------- logging

    private void logDeviceInfo() {
        log("device " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + "), SDK "
                + Build.VERSION.SDK_INT);
        log("fingerprint " + Build.FINGERPRINT);
        for (Build.Partition p : Build.getFingerprintedPartitions()) {
            log("partition " + p.getName() + " " + p.getFingerprint());
        }
        log("output sample rate " + am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                + ", frames/buffer " + am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER));
        logAudioState();
    }

    private void logAudioState() {
        log("state mode=" + modeName(am.getMode())
                + " commDevice=" + describe(am.getCommunicationDevice())
                + " voiceCallVol=" + am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                + "/" + am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                + " musicVol=" + am.getStreamVolume(AudioManager.STREAM_MUSIC)
                + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                + " micMute=" + am.isMicrophoneMute());
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        ui.post(() -> {
            logLines.addLast(msg);
            while (logLines.size() > 40) logLines.removeFirst();
            if (tvLog != null) tvLog.setText(String.join("\n", logLines));
        });
    }

    private String selection() {
        return "mode=" + (commMode ? "IN_COMMUNICATION" : "NORMAL")
                + " out=" + (outBt ? "BT_SCO" : "SPEAKER")
                + " usage=" + (usageVoice ? "VOICE_COMMUNICATION" : "MEDIA")
                + " source=" + (sourceVoice ? "VOICE_COMMUNICATION" : "MIC")
                + " rate=" + rate
                + (lowLatency ? " lowlat" : "")
                + (recordFirst ? " recfirst" : "")
                + (retries > 0 ? " retries=" + retries : "")
                + (playRate != 0 ? " playrate=" + playRate : "");
    }

    private static String describe(AudioDeviceInfo d) {
        if (d == null) return "none";
        return typeName(d.getType()) + "#" + d.getId();
    }

    private static String typeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "SPEAKER";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "EARPIECE";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "BUILTIN_MIC";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "BT_SCO";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "BT_A2DP";
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return "BLE_HEADSET";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "WIRED_HEADSET";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "WIRED_HEADPHONES";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB_HEADSET";
            case AudioDeviceInfo.TYPE_TELEPHONY: return "TELEPHONY";
            default: return "TYPE_" + type;
        }
    }

    private static String modeName(int mode) {
        switch (mode) {
            case AudioManager.MODE_NORMAL: return "NORMAL";
            case AudioManager.MODE_RINGTONE: return "RINGTONE";
            case AudioManager.MODE_IN_CALL: return "IN_CALL";
            case AudioManager.MODE_IN_COMMUNICATION: return "IN_COMMUNICATION";
            case AudioManager.MODE_CALL_SCREENING: return "CALL_SCREENING";
            default: return "MODE_" + mode;
        }
    }

    // ---------------------------------------------------------------- UI

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        tvLabel = new TextView(this);
        tvLabel.setTextSize(40);
        root.addView(tvLabel);

        rgMode = group(root, "Audio mode", "NORMAL", "IN_COMMUNICATION");
        rgOut = group(root, "Output (communication device)", "Speaker", "Bluetooth SCO");
        rgUsage = group(root, "Playback usage", "MEDIA", "VOICE_COMMUNICATION");
        rgSource = group(root, "Capture source", "MIC", "VOICE_COMMUNICATION");
        rgRate = group(root, "Sample rate (mono)", "16000", "48000");
        syncUiFromState();
        RadioGroup.OnCheckedChangeListener l = (g, id) -> syncStateFromUi();
        for (RadioGroup g : new RadioGroup[]{rgMode, rgOut, rgUsage, rgSource, rgRate}) {
            g.setOnCheckedChangeListener(l);
        }

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        button(buttons, "Tone", v -> start(true, false, false, 0));
        button(buttons, "Mic", v -> start(false, true, false, 0));
        button(buttons, "Tone+Mic", v -> start(true, true, false, 0));
        button(buttons, "Loopback", v -> start(false, true, true, 0));
        button(buttons, "Stop", v -> stopAll());
        root.addView(buttons);

        tvLevel = new TextView(this);
        tvLevel.setText("mic level: -");
        tvLevel.setTextSize(16);
        root.addView(tvLevel);

        tvLog = new TextView(this);
        tvLog.setTextSize(11);
        tvLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        root.addView(tvLog);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    private RadioGroup group(LinearLayout parent, String title, String a, String b) {
        TextView t = new TextView(this);
        t.setText(title);
        parent.addView(t);
        RadioGroup g = new RadioGroup(this);
        g.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton ra = new RadioButton(this);
        ra.setText(a);
        ra.setId(View.generateViewId());
        RadioButton rb = new RadioButton(this);
        rb.setText(b);
        rb.setId(View.generateViewId());
        g.addView(ra);
        g.addView(rb);
        parent.addView(g);
        return g;
    }

    private void button(LinearLayout parent, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        parent.addView(b);
    }

    /** Index 1 = second option of a group. */
    private static void select(RadioGroup g, boolean second) {
        ((RadioButton) g.getChildAt(second ? 1 : 0)).setChecked(true);
    }

    private static boolean second(RadioGroup g) {
        return ((RadioButton) g.getChildAt(1)).isChecked();
    }

    private boolean syncing = false;

    private void syncUiFromState() {
        syncing = true;
        select(rgMode, commMode);
        select(rgOut, outBt);
        select(rgUsage, usageVoice);
        select(rgSource, sourceVoice);
        select(rgRate, rate == 48000);
        syncing = false;
    }

    private void syncStateFromUi() {
        if (syncing) return;
        commMode = second(rgMode);
        outBt = second(rgOut);
        usageVoice = second(rgUsage);
        sourceVoice = second(rgSource);
        rate = second(rgRate) ? 48000 : 16000;
    }
}

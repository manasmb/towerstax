package com.manas.manasmb.towerstax;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

public class SoundManager {

    private static final int SR = 22050;

    private static void tone(double freq, double gain, double dur, String type) {
        new Thread(() -> {
            try {
                int n = (int)(SR * dur);
                short[] buf = new short[n];
                for (int i = 0; i < n; i++) {
                    double t = (double)i / SR;
                    double s;
                    switch (type) {
                        case "square":
                            s = Math.sin(2 * Math.PI * freq * t) >= 0 ? 1.0 : -1.0;
                            break;
                        case "sawtooth":
                            s = 2 * (t * freq - Math.floor(t * freq + 0.5));
                            break;
                        default: // sine
                            s = Math.sin(2 * Math.PI * freq * t);
                    }
                    double env = Math.min(
                        Math.min(1.0, (double)i / (SR * 0.005)),
                        Math.min(1.0, (double)(n - i) / (SR * 0.01))
                    );
                    buf[i] = (short)(s * gain * env * 32767);
                }
                int minBuf = AudioTrack.getMinBufferSize(SR,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                AudioTrack track = new AudioTrack(AudioManager.STREAM_MUSIC, SR,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, n * 2), AudioTrack.MODE_STATIC);
                track.write(buf, 0, n);
                track.play();
                Thread.sleep((long)(dur * 1000) + 80);
                track.stop();
                track.release();
            } catch (Exception ignored) {}
        }).start();
    }

    public static void playPlace()    { tone(220, 0.12, 0.18, "sine"); }

    public static void playPerfect()  {
        tone(660, 0.22, 0.28, "sine");
        tone(990, 0.18, 0.22, "sine");
    }

    public static void playRisky()    {
        tone(110, 0.24, 0.28, "square");
        tone(80,  0.18, 0.20, "square");
    }

    public static void playDanger()   {
        tone(75, 0.35, 0.38, "sawtooth");
        tone(55, 0.28, 0.30, "sawtooth");
    }

    public static void playCollapse() {
        tone(55, 0.9,  0.50, "sawtooth");
        tone(38, 0.7,  0.38, "sawtooth");
    }

    public static void playGolden() {
        double[] freqs = {523, 659, 784, 1047};
        for (int i = 0; i < freqs.length; i++) {
            final double f = freqs[i];
            final long delay = i * 70L;
            new Thread(() -> {
                try {
                    if (delay > 0) Thread.sleep(delay);
                    tone(f, 0.28, 0.22, "sine");
                } catch (InterruptedException ignored) {}
            }).start();
        }
    }
}

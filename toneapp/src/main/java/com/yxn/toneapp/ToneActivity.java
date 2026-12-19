package com.yxn.toneapp;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.widget.TextView;

/**
 * Tiny diagnostic tone generator used only on test emulators/devices to exercise
 * per-app volume. It is not part of the 声控台 deliverable APK.
 */
public class ToneActivity extends Activity {
    private static final String TAG = "ToneTest";
    private volatile boolean running = true;
    private AudioTrack track;
    private Thread thread;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("测试音播放中 · 440 Hz");
        tv.setTextSize(22);
        tv.setGravity(Gravity.CENTER);
        setContentView(tv);
        startTone();
    }

    private void startTone() {
        int rate = 48000;
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int buffer = Math.max(min, 4096);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setBufferSizeInBytes(buffer * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        track.setVolume(1.0f);
        track.play();
        thread = new Thread(() -> {
            short[] samples = new short[1024];
            double phase = 0.0;
            while (running) {
                for (int i = 0; i < samples.length; i++) {
                    samples[i] = (short) (Math.sin(phase) * 9000.0);
                    phase += 2.0 * Math.PI * 440.0 / rate;
                    if (phase > 2.0 * Math.PI) phase -= 2.0 * Math.PI;
                }
                int written = track.write(samples, 0, samples.length, AudioTrack.WRITE_BLOCKING);
                if (written < 0) {
                    Log.w(TAG, "AudioTrack.write failed: " + written);
                    break;
                }
            }
        }, "tone-writer");
        thread.start();
        Log.i(TAG, "Tone started, uid=" + android.os.Process.myUid() + " session=" + track.getAudioSessionId());
    }

    @Override
    protected void onDestroy() {
        running = false;
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.stop();
                track.release();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }
}

package com.tesla.carwith;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Tesla CarWith Virtualizer v5.3.11.2
 * 原生 CarLink AudioPolicy (rl.a / uCarAudioPlaybackRecorder, MIX=17) 音频捕获引擎：
 * - 深度集成小米车联系统级权限 (android.permission.CAPTURE_AUDIO_OUTPUT)
 * - 动态注册 AudioPolicy (AudioMix.MIX_TYPE_PLAYERS, USAGE_MEDIA)，系统底层全混音捕获
 * - 覆盖全系统第三方播放器 (网易云音乐、QQ音乐、酷狗、抖音、微信、B站、系统导航等)
 * - 全双工低延迟 PCM 缓冲队列无缝对接特斯拉浏览器 Web Audio API
 */
public class CarlinkAudioCapture {
    private static final String TAG = "CarlinkAudioCapture";
    private static volatile Object sRecorderHelper = null; // instance of rl.a
    private static volatile AudioRecord sAudioRecord = null;
    private static volatile boolean sCapturing = false;
    private static volatile Thread sWorkerThread = null;

    public static boolean isCapturing() {
        return sCapturing;
    }

    public static synchronized boolean start(Context context) {
        if (sCapturing && sAudioRecord != null && sAudioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            Log.i(TAG, "Audio capture is already running.");
            return true;
        }

        stop();

        Context ctx = context;
        if (ctx == null) ctx = BridgeServer.sContext;
        if (ctx == null) {
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Method currentAppMethod = atClass.getMethod("currentApplication");
                ctx = (Context) currentAppMethod.invoke(null);
            } catch (Throwable ignored) {}
        }

        final int sampleRate = 44100;
        final int channelConfig = AudioFormat.CHANNEL_IN_STEREO; // 12
        final int audioFormat = AudioFormat.ENCODING_PCM_16BIT;  // 2
        final int minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat);
        final int bufSize = Math.max(minBuf * 2, 8192);

        // 1. 优先调用小米车联原生平台级 AudioPolicy 录音机 (rl.a / ll.a, MIX=17)
        if (ctx != null) {
            try {
                ClassLoader cl = ctx.getClassLoader();
                Class<?> rlaCls = null;
                try {
                    rlaCls = Class.forName("rl.a", true, cl);
                } catch (Throwable t1) {
                    try {
                        rlaCls = Class.forName("ll.a", true, cl);
                    } catch (Throwable ignored) {}
                }

                if (rlaCls != null) {
                    Log.i(TAG, "Found native CarLink AudioPlaybackRecorder class: " + rlaCls.getName());
                    Object helper = rlaCls.getConstructor(Context.class).newInstance(ctx);
                    Method cMethod = rlaCls.getMethod("c", int.class, int.class, int.class, int.class, int.class);
                    // c(sampleRate, channelConfig, audioFormat, bufSize, 17) -> AudioRecord sink
                    AudioRecord record = (AudioRecord) cMethod.invoke(helper, sampleRate, channelConfig, audioFormat, bufSize, 17);
                    if (record != null && record.getState() == AudioRecord.STATE_INITIALIZED) {
                        record.startRecording();
                        sRecorderHelper = helper;
                        sAudioRecord = record;
                        sCapturing = true;
                        startWorkerThread("Native-AudioPolicy-Worker");
                        Log.i(TAG, "[+] Successfully started native CarLink AudioPolicy (MIX=17) capture!");
                        return true;
                    } else {
                        Log.w(TAG, "Native rl.a returned null or uninitialized record");
                        if (record != null) {
                            try { record.release(); } catch (Throwable ignored) {}
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to start rl.a AudioPolicy capture: " + t.getMessage());
            }
        }

        // 2. 降级方案：直接创建 AudioRecord (REMOTE_SUBMIX / MIC / DEFAULT)
        Log.i(TAG, "Falling back to direct AudioRecord initialization...");
        int[] fallbackSources = new int[] {
            8 // MediaRecorder.AudioSource.REMOTE_SUBMIX
        };

        for (int src : fallbackSources) {
            try {
                AudioRecord record = new AudioRecord(src, sampleRate, channelConfig, audioFormat, bufSize);
                if (record.getState() == AudioRecord.STATE_INITIALIZED) {
                    record.startRecording();
                    sRecorderHelper = null;
                    sAudioRecord = record;
                    sCapturing = true;
                    startWorkerThread("Direct-AudioRecord-Worker-" + src);
                    Log.i(TAG, "[+] Successfully started direct AudioRecord capture with source: " + src);
                    return true;
                } else {
                    record.release();
                }
            } catch (Throwable ignored) {}
        }

        Log.e(TAG, "[-] All AudioRecord initialization attempts failed.");
        return false;
    }

    private static void startWorkerThread(String name) {
        sWorkerThread = new Thread(() -> {
            Log.i(TAG, "Audio capture worker started: " + name);
            final byte[] buffer = new byte[3528]; // ~20ms stereo 44.1kHz 16-bit PCM
            final AudioRecord record = sAudioRecord;

            while (sCapturing && record != null && record == sAudioRecord) {
                try {
                    int read = record.read(buffer, 0, buffer.length);
                    if (read > 0) {
                        byte[] chunk = new byte[read];
                        System.arraycopy(buffer, 0, chunk, 0, read);
                        BridgeServer.feedPcmData(chunk);
                    } else if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                        Log.w(TAG, "AudioRecord read error: " + read);
                        Thread.sleep(50);
                    } else {
                        Thread.sleep(10);
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable t) {
                    Log.w(TAG, "Audio capture loop exception: " + t.getMessage());
                    try { Thread.sleep(20); } catch (InterruptedException ignored) { break; }
                }
            }
            Log.i(TAG, "Audio capture worker exited: " + name);
        }, name);
        sWorkerThread.setPriority(Thread.MAX_PRIORITY);
        sWorkerThread.start();
    }

    public static synchronized void stop() {
        sCapturing = false;
        if (sWorkerThread != null) {
            try {
                sWorkerThread.interrupt();
            } catch (Throwable ignored) {}
            sWorkerThread = null;
        }

        if (sAudioRecord != null) {
            try {
                sAudioRecord.stop();
            } catch (Throwable ignored) {}

            if (sRecorderHelper != null) {
                try {
                    Method eMethod = sRecorderHelper.getClass().getMethod("e", AudioRecord.class);
                    eMethod.invoke(sRecorderHelper, sAudioRecord);
                    Log.i(TAG, "Unregistered CarLink AudioPolicy via rl.a.e()");
                } catch (Throwable t) {
                    Log.w(TAG, "Error unregistering AudioPolicy: " + t.getMessage());
                }
                sRecorderHelper = null;
            }

            try {
                sAudioRecord.release();
            } catch (Throwable ignored) {}
            sAudioRecord = null;
        }
        sRecorderHelper = null;
        Log.i(TAG, "[+] CarlinkAudioCapture stopped successfully.");
    }
}

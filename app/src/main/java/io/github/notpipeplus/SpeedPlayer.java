package io.github.notpipeplus;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

final class SpeedPlayer {

    interface Listener {
        void onPrepared(int videoWidth, int videoHeight);

        void onCompleted();

        void onError(String message);
    }

    private static final long AUDIO_LATENCY_US = 50000;
    private static final long LATE_DROP_US = 100000;
    private static final long EARLY_OK_US = 8000;
    private static final int SEEK_DEBOUNCE_MS = 200;
    private static final long NO_CLOCK = Long.MIN_VALUE;

    private static final class Sample {
        final byte[] data;
        final long pts;
        final boolean eos;

        Sample(byte[] data, long pts, boolean eos) {
            this.data = data;
            this.pts = pts;
            this.eos = eos;
        }
    }

    private static final Sample EOS = new Sample(null, 0, true);

    private final Context context;
    private final Surface surface;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private volatile float speed = 1.0f;
    private volatile boolean paused = true;
    private volatile boolean released = false;
    private volatile boolean completed = false;
    private volatile boolean errored = false;
    private volatile boolean preparedFired = false;
    private volatile int durationMs = 0;
    private volatile Session session;
    private volatile boolean seekPending = false;
    private volatile int seekTargetMs = 0;
    private volatile boolean forceSoftware = false;

    private String uri;

    void setForceSoftware(boolean v) {
        forceSoftware = v;
    }

    SpeedPlayer(Context context, Surface surface, Listener listener) {
        this.context = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.surface = surface;
        this.listener = listener;
    }

    /** UI Thread  */

    void start(String uri, int startMs, boolean play) {
        this.uri = uri;
        this.paused = !play;
        begin(Math.max(0, startMs) * 1000L);
    }

    void setSpeed(float s) {
        speed = s;
    }

    void pause() {
        paused = true;
        Session s = session;
        if (s != null) s.pauseTrack();
    }

    void resume() {
        if (released) return;
        if (completed) {
            paused = false;
            begin(0); // replay from the start
            return;
        }
        paused = false;
        Session s = session;
        if (s != null) s.playTrack();
    }

    void seekTo(int ms) {
        if (released) return;
        seekTargetMs = Math.max(0, ms);
        seekPending = true;
        handler.removeCallbacks(seekRunnable);
        handler.postDelayed(seekRunnable, SEEK_DEBOUNCE_MS);
    }

    int getCurrentPosition() {
        if (seekPending) return seekTargetMs;
        if (completed) return durationMs;
        Session s = session;
        if (s == null) return 0;
        long c = s.clockUs();
        if (c == NO_CLOCK) return (int) (s.startUs / 1000);
        int ms = (int) (c / 1000);
        if (durationMs > 0 && ms > durationMs) ms = durationMs;
        return Math.max(0, ms);
    }

    int getDuration() {
        return durationMs;
    }

    boolean isPlaying() {
        return !paused && !completed && !released && session != null;
    }

    void release() {
        released = true;
        handler.removeCallbacksAndMessages(null);
        Session s = session;
        session = null;
        if (s != null) s.cancel();
    }

    /** sessions */

    private final Runnable seekRunnable = new Runnable() {
        @Override
        public void run() {
            seekPending = false;
            begin(seekTargetMs * 1000L);
        }
    };

    private synchronized void begin(long posUs) {
        if (released) return;
        completed = false;
        Session prev = session;
        if (prev != null) prev.cancel();
        Session s = new Session(posUs, prev);
        session = s;
        s.launch();
    }

    private final class Session {
        final long startUs;
        volatile Session prev;
        volatile boolean cancelled;
        volatile boolean audioDone, videoDone;
        boolean fired;

        final ArrayBlockingQueue<Sample> audioQ = new ArrayBlockingQueue<Sample>(400);
        final ArrayBlockingQueue<Sample> videoQ = new ArrayBlockingQueue<Sample>(150);

        volatile Thread demuxThread, audioThread, videoThread;

        // Audio clock
        volatile AudioTrack track;
        volatile int sampleRate = 44100;
        volatile boolean clockValid;
        final Object segLock = new Object();
        final long[] segHead = new long[16];
        final long[] segMedia = new long[16];
        final float[] segSpeed = new float[16];
        int segCount = 0;

        Session(long startUs, Session prev) {
            this.startUs = startUs;
            this.prev = prev;
        }

        void launch() {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    demuxMain(Session.this);
                }
            }, "sp-demux");
            demuxThread = t;
            t.start();
        }

        void cancel() {
            cancelled = true;
            AudioTrack t = track;
            if (t != null) {
                // Unblocks a writer stuck on a full, paused track.
                try {
                    t.pause();
                } catch (Throwable ignored) {
                }
                try {
                    t.flush();
                } catch (Throwable ignored) {
                }
            }
        }

        void awaitEnd(long timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            Thread[] all = new Thread[] { demuxThread, audioThread, videoThread };
            for (int i = 0; i < all.length; i++) {
                Thread t = all[i];
                if (t == null || t == Thread.currentThread()) continue;
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return;
                try {
                    t.join(left);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        void pauseTrack() {
            AudioTrack t = track;
            if (t != null) {
                try {
                    t.pause();
                } catch (Throwable ignored) {
                }
            }
        }

        void playTrack() {
            AudioTrack t = track;
            if (t != null) {
                try {
                    t.play();
                } catch (Throwable ignored) {
                }
            }
        }

        void startClock(AudioTrack t, int sr, long baseMediaUs, float sp) {
            synchronized (segLock) {
                segCount = 0;
                addLocked(0, baseMediaUs, sp);
            }
            sampleRate = sr;
            track = t;
            clockValid = true;
        }

        /** From output frame {@code headFrames} on, the stretcher runs at the new speed */
        void changeSpeed(long headFrames, float sp) {
            synchronized (segLock) {
                int l = segCount - 1;
                long media = segMedia[l]
                        + (long) ((headFrames - segHead[l]) * 1000000.0 / sampleRate * segSpeed[l]);
                addLocked(headFrames, media, sp);
            }
        }

        private void addLocked(long head, long media, float sp) {
            if (segCount == segHead.length) {
                System.arraycopy(segHead, 1, segHead, 0, segCount - 1);
                System.arraycopy(segMedia, 1, segMedia, 0, segCount - 1);
                System.arraycopy(segSpeed, 1, segSpeed, 0, segCount - 1);
                segCount--;
            }
            segHead[segCount] = head;
            segMedia[segCount] = media;
            segSpeed[segCount] = sp;
            segCount++;
        }

        /** Media time of what is being heard right now */
        long clockUs() {
            AudioTrack t = track;
            if (!clockValid || t == null) return NO_CLOCK;
            long head;
            try {
                head = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            } catch (Throwable e) {
                return NO_CLOCK;
            }
            synchronized (segLock) {
                for (int i = segCount - 1; i >= 0; i--) {
                    if (segHead[i] <= head || i == 0) {
                        long d = head - segHead[i];
                        if (d < 0) d = 0;
                        return segMedia[i] + (long) (d * 1000000.0 / sampleRate * segSpeed[i]) - AUDIO_LATENCY_US;
                    }
                }
            }
            return NO_CLOCK;
        }
    }

    private void maybeComplete(Session s) {
        if (!s.audioDone || !s.videoDone || s.cancelled || released || session != s) return;
        synchronized (s) {
            if (s.fired) return;
            s.fired = true;
        }
        completed = true;
        try {
            listener.onCompleted();
        } catch (Throwable ignored) {
        }
    }

    private void fail(Session s, Throwable t) {
        if (released || s.cancelled || errored) return;
        errored = true;
        t.printStackTrace();
        try {
            listener.onError(String.valueOf(t));
        } catch (Throwable ignored) {
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static boolean offer(Session s, ArrayBlockingQueue<Sample> q, Sample sm) {
        while (!s.cancelled) {
            try {
                if (q.offer(sm, 100, TimeUnit.MILLISECONDS)) return true;
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    /* demux **/

    private void demuxMain(Session s) {
        MediaExtractor ex = null;
        try {
            Session p = s.prev;
            if (p != null) {
                // The previous session must release its hardware decoder first.
                p.awaitEnd(3000);
                s.prev = null;
            }
            if (s.cancelled) return;

            ex = new MediaExtractor();
            ex.setDataSource(context, Uri.parse(uri), null);

            int vt = -1, at = -1;
            MediaFormat vf = null, af = null;
            int maxIn = 1 << 20;
            long durUs = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/") && vt < 0) {
                    vt = i;
                    vf = f;
                } else if (mime.startsWith("audio/") && at < 0) {
                    at = i;
                    af = f;
                } else {
                    continue;
                }
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxIn = Math.max(maxIn, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                }
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    durUs = Math.max(durUs, f.getLong(MediaFormat.KEY_DURATION));
                }
            }
            if (vt < 0 || at < 0) {
                fail(s, new IllegalStateException("Need a video and an audio track"));
                return;
            }
            if (durUs > 0) durationMs = (int) (durUs / 1000);

            ex.selectTrack(vt);
            ex.selectTrack(at);
            if (s.startUs > 0) ex.seekTo(s.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            if (!preparedFired) {
                preparedFired = true;
                int w = vf.containsKey(MediaFormat.KEY_WIDTH) ? vf.getInteger(MediaFormat.KEY_WIDTH) : 0;
                int h = vf.containsKey(MediaFormat.KEY_HEIGHT) ? vf.getInteger(MediaFormat.KEY_HEIGHT) : 0;
                if (!released) {
                    try {
                        listener.onPrepared(w, h);
                    } catch (Throwable ignored) {
                    }
                }
            }

            final Session fs = s;
            final MediaFormat fvf = vf, faf = af;
            Thread a = new Thread(new Runnable() {
                @Override
                public void run() {
                    audioMain(fs, faf);
                }
            }, "sp-audio");
            Thread v = new Thread(new Runnable() {
                @Override
                public void run() {
                    videoMain(fs, fvf);
                }
            }, "sp-video");
            s.audioThread = a;
            s.videoThread = v;
            a.start();
            v.start();

            ByteBuffer buf = ByteBuffer.allocate(maxIn);
            while (!s.cancelled) {
                int ti = ex.getSampleTrackIndex();
                if (ti < 0) break;
                long pts = ex.getSampleTime();
                buf.clear();
                int size = ex.readSampleData(buf, 0);
                if (size < 0) break;
                if (ti == vt || ti == at) {
                    byte[] d = new byte[size];
                    System.arraycopy(buf.array(), buf.arrayOffset(), d, 0, size);
                    if (!offer(s, ti == vt ? s.videoQ : s.audioQ, new Sample(d, pts, false))) break;
                }
                ex.advance();
            }
            if (!s.cancelled) {
                offer(s, s.videoQ, EOS);
                offer(s, s.audioQ, EOS);
            }
        } catch (Throwable t) {
            fail(s, t);
        } finally {
            if (ex != null) {
                try {
                    ex.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** audio */

    private static AudioTrack createTrack(int sr, int ch) {
        int cfg = ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int min = AudioTrack.getMinBufferSize(sr, cfg, AudioFormat.ENCODING_PCM_16BIT);
        int buf = Math.max(min * 2, sr * ch * 2 / 5); // ~200 ms
        AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, sr, cfg,
                AudioFormat.ENCODING_PCM_16BIT, buf, AudioTrack.MODE_STREAM);
        if (t.getState() != AudioTrack.STATE_INITIALIZED) {
            t.release();
            throw new IllegalStateException("AudioTrack init failed");
        }
        return t;
    }

    private void audioMain(Session s, MediaFormat fmt) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        MediaCodec dec = null;
        AudioTrack track = null;
        try {
            dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            dec.configure(fmt, null, null, 0);
            dec.start();
            ByteBuffer[] inBufs = dec.getInputBuffers();
            ByteBuffer[] outBufs = dec.getOutputBuffers();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            int sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            TimeStretcher ts = null;
            short[] pcm = new short[8192];
            short[] chunk = new short[4096];
            long written = 0; // output frames handed to the AudioTrack
            float tempo = speed;
            boolean inEos = false, outEos = false;
            Sample pending = null;

            while (!s.cancelled && !outEos) {
                // Feed as many input buffers as are free.
                while (!inEos) {
                    if (pending == null) pending = s.audioQ.poll();
                    if (pending == null) break;
                    int ii = dec.dequeueInputBuffer(0);
                    if (ii < 0) break;
                    if (pending.eos) {
                        dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inEos = true;
                    } else {
                        ByteBuffer ib = inBufs[ii];
                        ib.clear();
                        ib.put(pending.data, 0, pending.data.length);
                        dec.queueInputBuffer(ii, 0, pending.data.length, pending.pts, 0);
                    }
                    pending = null;
                }

                int oi = dec.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    outBufs = dec.getOutputBuffers();
                    continue;
                }
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // HE-AAC decoders report the real (doubled) rate only
                    MediaFormat of = dec.getOutputFormat();
                    if (track == null) {
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    continue;
                }
                if (oi < 0) continue;

                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                int shorts = 0;
                if (info.size > 0) {
                    if (track == null) {
                        if (ch < 1 || ch > 2) throw new IllegalStateException("Unsupported channel count " + ch);
                        track = createTrack(sr, ch);
                        ts = new TimeStretcher(sr, ch);
                        tempo = speed;
                        ts.setTempo(tempo);
                        s.startClock(track, sr, info.presentationTimeUs, tempo);
                        if (!paused) track.play();
                    }
                    ByteBuffer ob = outBufs[oi];
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    shorts = info.size / 2;
                    if (pcm.length < shorts) pcm = new short[shorts];
                    ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm, 0, shorts);
                }
                dec.releaseOutputBuffer(oi, false);
                if (eos) outEos = true;

                if (shorts > 0 && track != null) {
                    float sp = speed;
                    if (sp != tempo) {
                        tempo = sp;
                        ts.setTempo(tempo);
                        s.changeSpeed(written, tempo); // everything written so far was stretched at the old speed
                    }
                    ts.put(pcm, 0, shorts);
                    int n;
                    while (!s.cancelled && (n = ts.receive(chunk, chunk.length)) > 0) {
                        int off = 0;
                        while (off < n && !s.cancelled) {
                            int w = track.write(chunk, off, n - off);
                            if (w < 0) throw new IllegalStateException("AudioTrack.write returned " + w);
                            if (w == 0) sleep(5);
                            off += w;
                        }
                        written += n / ch;
                    }
                }
            }

            // Let the already written audio play out before reporting the end
            if (!s.cancelled && track != null) {
                long lastHead = -1, stallSince = System.currentTimeMillis();
                while (!s.cancelled) {
                    long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    if (head >= written) break;
                    long now = System.currentTimeMillis();
                    if (head != lastHead) {
                        lastHead = head;
                        stallSince = now;
                    } else if (!paused && now - stallSince > 1500) {
                        break; // head stopped reporting: do not hang the end of the video
                    }
                    sleep(30);
                }
            }
            if (!s.cancelled) {
                s.audioDone = true;
                maybeComplete(s);
                // Keep the track alive
                while (!s.cancelled) sleep(50);
            }
        } catch (Throwable t) {
            fail(s, t);
        } finally {
            s.clockValid = false;
            s.track = null;
            if (track != null) {
                try {
                    track.stop();
                } catch (Throwable ignored) {
                }
                try {
                    track.release();
                } catch (Throwable ignored) {
                }
            }
            if (dec != null) {
                try {
                    dec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    dec.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** video */

    private static String pickDecoder(String mime, boolean preferSoftware) {
        String fallback = null;
        for (int i = 0; i < MediaCodecList.getCodecCount(); i++) {
            MediaCodecInfo ci = MediaCodecList.getCodecInfoAt(i);
            if (ci.isEncoder()) continue;
            for (String t : ci.getSupportedTypes()) {
                if (!t.equalsIgnoreCase(mime)) continue;
                String name = ci.getName();
                boolean sw = name.startsWith("OMX.google.") || name.startsWith("c2.android.");
                if (sw == preferSoftware) return name;
                if (fallback == null) fallback = name;
            }
        }
        return fallback;
    }

    private void videoMain(Session s, MediaFormat fmt) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        MediaCodec dec = null;
        try {
            if (!surface.isValid()) throw new IllegalStateException("Surface is not valid");

            String mime = fmt.getString(MediaFormat.KEY_MIME);
            boolean sw = forceSoftware;
            for (int attempt = 0; ; attempt++) {
                try {
                    String name = sw ? pickDecoder(mime, true) : null;
                    dec = name != null
                            ? MediaCodec.createByCodecName(name)
                            : MediaCodec.createDecoderByType(mime);
                    dec.configure(fmt, surface, null, 0);
                    dec.start();
                    break;
                } catch (Throwable t) {
                    if (dec != null) {
                        try {
                            dec.release();
                        } catch (Throwable ignored) {
                        }
                        dec = null;
                    }
                    if (sw || attempt > 0) throw new IllegalStateException(t);
                    sw = true;
                }
            }

            ByteBuffer[] inBufs = dec.getInputBuffers();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            boolean inEos = false, outEos = false;
            boolean preroll = true; // frames of the GOP before the seek target are decoded but not shown
            Sample pending = null;

            while (!s.cancelled && !outEos) {
                while (!inEos) {
                    if (pending == null) pending = s.videoQ.poll();
                    if (pending == null) break;
                    int ii = dec.dequeueInputBuffer(0);
                    if (ii < 0) break;
                    if (pending.eos) {
                        dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inEos = true;
                    } else {
                        ByteBuffer ib = inBufs[ii];
                        ib.clear();
                        ib.put(pending.data, 0, pending.data.length);
                        dec.queueInputBuffer(ii, 0, pending.data.length, pending.pts, 0);
                    }
                    pending = null;
                }

                int oi = dec.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED || oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (oi < 0) continue;

                boolean render = false;
                if (info.size > 0) {
                    long pts = info.presentationTimeUs;
                    if (preroll) {
                        // The first frame at the target is shown at once
                        render = pts >= s.startUs - 1000;
                        if (render) preroll = false;
                    } else {
                        render = true;
                        while (!s.cancelled && !s.audioDone) {
                            long clock = s.clockUs();
                            if (clock == NO_CLOCK) {
                                sleep(5);
                                continue;
                            }
                            long delay = pts - clock;
                            if (delay <= EARLY_OK_US) {
                                if (-delay > LATE_DROP_US) render = false;
                                break;
                            }
                            long ms = (long) (delay / 1000 / speed);
                            sleep(ms > 25 ? 20 : Math.max(1, ms - 2));
                        }
                        if (s.cancelled) render = false;
                    }
                }
                dec.releaseOutputBuffer(oi, render);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
            }

            if (!s.cancelled) {
                s.videoDone = true;
                maybeComplete(s);
                while (!s.cancelled) sleep(50);
            }
        } catch (Throwable t) {
            fail(s, t);
        } finally {
            if (dec != null) {
                try {
                    dec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    dec.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}

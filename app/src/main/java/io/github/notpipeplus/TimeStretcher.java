package io.github.notpipeplus;

final class TimeStretcher {
    private final int ch;
    private final int seqFrames; // window length
    private final int seekFrames; // size of the similarity search range
    private final int ovlFrames; // cross-fade length
    private final int midFrames; // frames copied verbatim between two cross-fades

    private float tempo = 1.0f;

    private short[] in = new short[16384];
    private int inLen = 0; // valid shorts in "in"
    private short[] out = new short[16384];
    private int outLen = 0; // valid shorts in "out"

    private final short[] mid; // tail of the previous window (overlap region)
    private final float[] midMono;
    private final float[] mono; // scratch: mono mix of the search region
    private boolean first = true;
    private double skipFract = 0;

    TimeStretcher(int sampleRate, int channels) {
        ch = channels;
        seqFrames = sampleRate * 60 / 1000;
        seekFrames = sampleRate * 20 / 1000;
        ovlFrames = sampleRate * 12 / 1000;
        midFrames = seqFrames - 2 * ovlFrames;
        mid = new short[ovlFrames * ch];
        midMono = new float[ovlFrames];
        mono = new float[seekFrames + ovlFrames];
    }

    void setTempo(float t) {
        tempo = t;
    }

    /** Feeds interleaved samples and processes everything that can be processed */
    void put(short[] src, int off, int shorts) {
        if (inLen + shorts > in.length) {
            short[] n = new short[Math.max(in.length * 2, inLen + shorts)];
            System.arraycopy(in, 0, n, 0, inLen);
            in = n;
        }
        System.arraycopy(src, off, in, inLen, shorts);
        inLen += shorts;
        process();
    }

    /** Number of output shorts ready to be taken */
    int available() {
        return outLen;
    }

    /** Copies up to {@code max} output shorts into dst */
    int receive(short[] dst, int max) {
        int n = Math.min(max, outLen);
        if (n <= 0) return 0;
        System.arraycopy(out, 0, dst, 0, n);
        outLen -= n;
        if (outLen > 0) System.arraycopy(out, n, out, 0, outLen);
        return n;
    }

    private void process() {
        final int c = ch;
        while (true) {
            double nominal = tempo * (seqFrames - ovlFrames);
            int skip = (int) (skipFract + nominal);
            int required = Math.max(skip + ovlFrames, seqFrames) + seekFrames;
            if (inLen / c < required) break;

            ensureOut(outLen + (ovlFrames + midFrames) * c);

            int offset = 0;
            if (first) {
                first = false; // nothing to cross-fade with yet
            } else {
                offset = bestOffset();
                int o = outLen;
                int base = offset * c;
                for (int j = 0; j < ovlFrames; j++) {
                    int iw = ovlFrames - j;
                    for (int k = 0; k < c; k++) {
                        out[o++] = (short) ((mid[j * c + k] * iw + in[base + j * c + k] * j) / ovlFrames);
                    }
                }
                outLen = o;
            }

            // The middle part goes out untouched.
            System.arraycopy(in, (offset + ovlFrames) * c, out, outLen, midFrames * c);
            outLen += midFrames * c;

            // The tail of this window is cross-faded with the start of the next one.
            System.arraycopy(in, (offset + seqFrames - ovlFrames) * c, mid, 0, ovlFrames * c);
            for (int j = 0; j < ovlFrames; j++) midMono[j] = monoAt(mid, j);

            skipFract += nominal;
            int adv = (int) skipFract;
            skipFract -= adv;
            System.arraycopy(in, adv * c, in, 0, inLen - adv * c);
            inLen -= adv * c;
        }
    }

    private void ensureOut(int shorts) {
        if (shorts > out.length) {
            short[] n = new short[Math.max(out.length * 2, shorts)];
            System.arraycopy(out, 0, n, 0, outLen);
            out = n;
        }
    }

    private float monoAt(short[] a, int frame) {
        if (ch == 1) return a[frame];
        return (a[frame * ch] + a[frame * ch + 1]) * 0.5f;
    }

    /** Offset (in frames, 0..seekFrames-1) */
    private int bestOffset() {
        final int n = seekFrames + ovlFrames;
        for (int i = 0; i < n; i++) mono[i] = monoAt(in, i);

        // Coarse pass
        int best = 0;
        float bestScore = -Float.MAX_VALUE;
        for (int off = 0; off < seekFrames; off += 4) {
            float s = score(off, 4);
            if (s > bestScore) {
                bestScore = s;
                best = off;
            }
        }
        // Fine pass around the coarse winner
        int lo = Math.max(0, best - 3);
        int hi = Math.min(seekFrames - 1, best + 3);
        bestScore = -Float.MAX_VALUE;
        for (int off = lo; off <= hi; off++) {
            float s = score(off, 2);
            if (s > bestScore) {
                bestScore = s;
                best = off;
            }
        }
        return best;
    }

    /** Normalized correlation of the previous tail with the input at the given offset */
    private float score(int off, int step) {
        float corr = 0f, norm = 0f;
        for (int j = 0; j < ovlFrames; j += step) {
            float v = mono[off + j];
            corr += v * midMono[j];
            norm += v * v;
        }
        return corr / (float) Math.sqrt(norm + 1f);
    }
}

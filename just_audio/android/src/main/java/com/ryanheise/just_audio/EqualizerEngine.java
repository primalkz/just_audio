package com.ryanheise.just_audio;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class EqualizerEngine {
    private static final int PEAK = 0;
    private static final int LOW_SHELF = 1;
    private static final double CEILING = 0.98;

    private static final class Settings {
        boolean on;
        double preamp = 1;
        double width = 1;
        double crossfeed;
        double[] bands = new double[0];
    }

    private static volatile Settings latest = new Settings();

    static void set(Map<String, Object> args) {
        Settings s = new Settings();
        s.on = (Boolean) args.get("on");
        s.preamp = Math.pow(10, number(args.get("preamp")) / 20);
        s.width = number(args.get("width"));
        s.crossfeed = number(args.get("crossfeed"));
        List<?> bands = (List<?>) args.get("bands");
        s.bands = new double[bands.size()];
        for (int i = 0; i < s.bands.length; i++) s.bands[i] = number(bands.get(i));
        latest = s;
    }

    private static double number(Object value) {
        return ((Number) value).doubleValue();
    }

    private Settings current;
    private double[][] coefs = new double[0][];
    private double[][] state = new double[0][];
    private double[] wet = new double[0];
    private int rate;
    private double mix;
    private double fade;
    private double gain = 1;
    private double release;
    private double lowpass;
    private double lowLeft;
    private double lowRight;

    void prepare(int sampleRate, int channels) {
        rate = sampleRate;
        wet = new double[channels];
        fade = 1.0 / (0.02 * rate);
        release = 1 - Math.exp(-1 / (0.15 * rate));
        lowpass = 1 - Math.exp(-2 * Math.PI * 700 / rate);
        current = null;
        coefs = new double[0][];
        state = new double[0][];
        reset();
    }

    void reset() {
        for (double[] z : state) Arrays.fill(z, 0);
        lowLeft = lowRight = 0;
        gain = 1;
        mix = latest.on ? 1 : 0;
    }

    void update() {
        Settings s = latest;
        if (s == current) return;
        int n = s.bands.length / 4;
        if (state.length != n) state = new double[n][wet.length * 2];
        coefs = new double[n][];
        for (int i = 0; i < n; i++) {
            coefs[i] = design((int) s.bands[i * 4], s.bands[i * 4 + 1], s.bands[i * 4 + 2], s.bands[i * 4 + 3]);
        }
        current = s;
    }

    private double[] design(int type, double freq, double db, double q) {
        if (db == 0 || freq >= rate * 0.49) return null;
        double a = Math.pow(10, db / 40);
        double w = 2 * Math.PI * freq / rate;
        double cos = Math.cos(w);
        double alpha = Math.sin(w) / (2 * q);
        double b0, b1, b2, a0, a1, a2;
        if (type == PEAK) {
            b0 = 1 + alpha * a;
            b1 = a1 = -2 * cos;
            b2 = 1 - alpha * a;
            a0 = 1 + alpha / a;
            a2 = 1 - alpha / a;
        } else {
            double c = type == LOW_SHELF ? cos : -cos;
            double sign = type == LOW_SHELF ? 1 : -1;
            double root = 2 * Math.sqrt(a) * alpha;
            b0 = a * ((a + 1) - (a - 1) * c + root);
            b1 = sign * 2 * a * ((a - 1) - (a + 1) * c);
            b2 = a * ((a + 1) - (a - 1) * c - root);
            a0 = (a + 1) + (a - 1) * c + root;
            a1 = sign * -2 * ((a - 1) + (a + 1) * c);
            a2 = (a + 1) + (a - 1) * c - root;
        }
        return new double[] {b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
    }

    void run(double[] frame) {
        if (!current.on && mix == 0) return;
        mix = current.on ? Math.min(1, mix + fade) : Math.max(0, mix - fade);
        for (int c = 0; c < wet.length; c++) {
            double x = frame[c] * current.preamp;
            for (int i = 0; i < coefs.length; i++) {
                double[] k = coefs[i];
                if (k == null) continue;
                double[] z = state[i];
                double y = k[0] * x + z[c * 2];
                z[c * 2] = k[1] * x - k[3] * y + z[c * 2 + 1];
                z[c * 2 + 1] = k[2] * x - k[4] * y;
                x = y;
            }
            wet[c] = x;
        }
        if (wet.length == 2) stereo();
        double peak = 0;
        for (double x : wet) peak = Math.max(peak, Math.abs(x));
        gain = Math.min(gain + (1 - gain) * release, peak > CEILING ? CEILING / peak : 1);
        for (int c = 0; c < wet.length; c++) frame[c] += (wet[c] * gain - frame[c]) * mix;
    }

    private void stereo() {
        double mid = (wet[0] + wet[1]) / 2;
        double side = (wet[0] - wet[1]) / 2 * current.width;
        double left = mid + side;
        double right = mid - side;
        lowLeft += (left - lowLeft) * lowpass;
        lowRight += (right - lowRight) * lowpass;
        double feed = current.crossfeed;
        wet[0] = (left + feed * lowRight) / (1 + feed);
        wet[1] = (right + feed * lowLeft) / (1 + feed);
    }
}

package com.ryanheise.just_audio;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioMixerAttributes;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.RequiresApi;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

final class UsbOutput implements DefaultAudioSink.AudioTrackProvider {
    interface Listener {
        void onChange(Map<String, Object> live);
    }

    static final boolean SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE;
    static volatile boolean wanted;
    static volatile Listener listener;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private static final class Pick {
        AudioDeviceInfo device;
        AudioMixerAttributes mixer;
        int bytes;
    }

    private final AudioManager manager;
    private final Map<Integer, Pick> picks = new HashMap<>();
    private Pick held;
    private android.media.AudioAttributes heldFor;

    UsbOutput(Context context) {
        manager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    }

    static boolean isUsb(AudioDeviceInfo device) {
        return device.isSink() && (device.getType() == AudioDeviceInfo.TYPE_USB_DEVICE
            || device.getType() == AudioDeviceInfo.TYPE_USB_HEADSET);
    }

    static int bytes(int encoding) {
        switch (encoding) {
        case AudioFormat.ENCODING_PCM_16BIT: return 2;
        case AudioFormat.ENCODING_PCM_24BIT_PACKED: return 3;
        case AudioFormat.ENCODING_PCM_32BIT: return 4;
        default: return 0;
        }
    }

    static Map<String, Object> info(Context context) {
        Map<String, Object> info = new HashMap<>();
        info.put("supported", SUPPORTED);
        if (!SUPPORTED) return info;
        AudioManager manager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!isUsb(device)) continue;
            TreeSet<Integer> rates = new TreeSet<>();
            for (AudioMixerAttributes mixer : manager.getSupportedMixerAttributes(device)) {
                if (usable(mixer)) rates.add(mixer.getFormat().getSampleRate());
            }
            info.put("device", device.getProductName().toString());
            info.put("rates", new ArrayList<>(rates));
            if (!rates.isEmpty()) break;
        }
        return info;
    }

    static boolean ready(Context context) {
        if (!wanted) return false;
        Object rates = info(context).get("rates");
        return rates != null && !((List<?>) rates).isEmpty();
    }

    @RequiresApi(34)
    private static boolean usable(AudioMixerAttributes mixer) {
        return mixer.getMixerBehavior() == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            && bytes(mixer.getFormat().getEncoding()) > 0;
    }

    synchronized boolean match(int rate, int channels) {
        int key = rate * 32 + channels;
        if (!picks.containsKey(key)) picks.put(key, wanted && SUPPORTED ? find(rate, channels) : null);
        return picks.get(key) != null;
    }

    @RequiresApi(34)
    private Pick find(int rate, int channels) {
        Pick best = null;
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!isUsb(device)) continue;
            for (AudioMixerAttributes mixer : manager.getSupportedMixerAttributes(device)) {
                AudioFormat format = mixer.getFormat();
                int bytes = bytes(format.getEncoding());
                if (!usable(mixer) || format.getSampleRate() != rate || format.getChannelCount() != channels
                    || best != null && bytes <= best.bytes) continue;
                best = new Pick();
                best.device = device;
                best.mixer = mixer;
                best.bytes = bytes;
            }
        }
        return best;
    }

    synchronized void forget() {
        picks.clear();
    }

    synchronized void release() {
        forget();
        letGo();
        tell(null);
    }

    private void letGo() {
        if (held != null) manager.clearPreferredMixerAttributes(heldFor, held.device);
        held = null;
    }

    private static void tell(Map<String, Object> live) {
        main.post(() -> {
            if (listener != null) listener.onChange(live);
        });
    }

    @Override
    public synchronized AudioTrack getAudioTrack(AudioSink.AudioTrackConfig config, AudioAttributes attributes,
            int session) {
        int channels = Integer.bitCount(config.channelConfig);
        Pick pick = config.encoding == C.ENCODING_PCM_FLOAT ? picks.get(config.sampleRate * 32 + channels) : null;
        if (pick == null) {
            letGo();
            tell(null);
            return DEFAULT.getAudioTrack(config, attributes, session);
        }
        return open(pick, config.bufferSize / 4 * pick.bytes,
            attributes.getAudioAttributesV21().audioAttributes, session);
    }

    @RequiresApi(34)
    private AudioTrack open(Pick pick, int size, android.media.AudioAttributes attributes, int session) {
        if (held != null && held.device.getId() != pick.device.getId()) letGo();
        AudioFormat format = pick.mixer.getFormat();
        boolean granted = manager.setPreferredMixerAttributes(attributes, pick.device, pick.mixer);
        held = pick;
        heldFor = attributes;
        AudioTrack track = new Track(attributes, format, size, session, pick.bytes);
        Map<String, Object> live = new HashMap<>();
        live.put("device", pick.device.getProductName().toString());
        live.put("rate", format.getSampleRate());
        live.put("bits", pick.bytes * 8);
        tell(granted ? live : null);
        return track;
    }

    static void pack(ByteBuffer in, int samples, int bytes, ByteBuffer out) {
        for (int i = 0; i < samples; i++) {
            int x = in.getInt();
            if (bytes == 4) {
                out.putInt(x);
            } else if (bytes == 3) {
                out.put((byte) (x >> 8)).put((byte) (x >> 16)).put((byte) (x >> 24));
            } else {
                out.putShort((short) Math.min(((x >> 15) + 1) >> 1, Short.MAX_VALUE));
            }
        }
    }

    private static final class Track extends AudioTrack {
        private final int bytes;
        private ByteBuffer out = ByteBuffer.allocateDirect(0);

        Track(android.media.AudioAttributes attributes, AudioFormat format, int size, int session, int bytes) {
            super(attributes, format, size, MODE_STREAM, session);
            this.bytes = bytes;
        }

        @Override
        public int write(ByteBuffer in, int size, int mode) {
            int samples = size / 4;
            if (out.capacity() < samples * bytes) {
                out = ByteBuffer.allocateDirect(samples * bytes).order(ByteOrder.LITTLE_ENDIAN);
            }
            out.clear();
            pack(in.duplicate().order(ByteOrder.nativeOrder()), samples, bytes, out);
            out.flip();
            int wrote = super.write(out, out.remaining(), mode);
            if (wrote <= 0) return wrote;
            int used = wrote / bytes * 4;
            in.position(in.position() + used);
            return used;
        }
    }
}

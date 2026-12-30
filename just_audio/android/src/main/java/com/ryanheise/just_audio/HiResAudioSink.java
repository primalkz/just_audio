package com.ryanheise.just_audio;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

final class HiResAudioSink extends ForwardingAudioSink {
    private final EqualizerEngine equalizer = new EqualizerEngine();
    private double[] frame;
    private int encoding;
    private ByteBuffer buffer = ByteBuffer.allocateDirect(0);
    private boolean pending;
    private final UsbOutput usb;
    private boolean direct;

    HiResAudioSink(AudioSink sink, UsbOutput usb) {
        super(sink);
        this.usb = usb;
    }

    @Override
    public void configure(Format format, int bufferSize, int[] outputChannels) throws ConfigurationException {
        encoding = format.pcmEncoding;
        direct = (hiRes() || encoding == C.ENCODING_PCM_16BIT) && usb.match(format.sampleRate, format.channelCount);
        if (direct || hiRes()) {
            frame = new double[format.channelCount];
            equalizer.prepare(format.sampleRate, frame.length);
            format = format.buildUpon().setPcmEncoding(C.ENCODING_PCM_FLOAT).build();
        }
        super.configure(format, bufferSize, outputChannels);
    }

    private boolean hiRes() {
        return encoding == C.ENCODING_PCM_24BIT || encoding == C.ENCODING_PCM_32BIT
            || encoding == C.ENCODING_PCM_FLOAT;
    }

    @Override
    public boolean handleBuffer(ByteBuffer input, long timeUs, int accessUnits)
            throws InitializationException, WriteException {
        if (!direct && !hiRes()) return super.handleBuffer(input, timeUs, accessUnits);
        if (!pending) {
            convert(input);
            pending = true;
        }
        if (!super.handleBuffer(buffer, timeUs, accessUnits)) return false;
        input.position(input.limit());
        pending = false;
        return true;
    }

    private void convert(ByteBuffer input) {
        ByteBuffer in = input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int size = in.remaining() / (encoding == C.ENCODING_PCM_24BIT ? 3 : encoding == C.ENCODING_PCM_16BIT ? 2 : 4) * 4;
        if (buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        buffer.clear();
        if (direct) {
            while (in.hasRemaining()) buffer.putInt(exact(in));
            buffer.flip();
            return;
        }
        equalizer.update();
        while (in.hasRemaining()) {
            for (int c = 0; c < frame.length; c++) frame[c] = sample(in);
            equalizer.run(frame);
            for (double x : frame) buffer.putFloat((float) x);
        }
        buffer.flip();
    }

    private int exact(ByteBuffer in) {
        switch (encoding) {
        case C.ENCODING_PCM_16BIT: return in.getShort() << 16;
        case C.ENCODING_PCM_24BIT: return (in.get() & 0xff) << 8 | (in.get() & 0xff) << 16 | in.get() << 24;
        case C.ENCODING_PCM_32BIT: return in.getInt();
        default: return (int) Math.rint(in.getFloat() * 2147483648.0);
        }
    }

    private double sample(ByteBuffer in) {
        if (encoding == C.ENCODING_PCM_FLOAT) return in.getFloat();
        if (encoding == C.ENCODING_PCM_32BIT) return in.getInt() / 2147483648.0;
        return ((in.get() & 0xff) | (in.get() & 0xff) << 8 | in.get() << 16) / 8388608.0;
    }

    @Override
    public void flush() {
        pending = false;
        equalizer.reset();
        super.flush();
    }

    @Override
    public void reset() {
        pending = false;
        super.reset();
        usb.forget();
    }

    @Override
    public void release() {
        super.release();
        usb.release();
    }
}

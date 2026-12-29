package com.ryanheise.just_audio;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import java.nio.ByteBuffer;

final class EqualizerAudioProcessor extends BaseAudioProcessor {
    private final EqualizerEngine equalizer = new EqualizerEngine();
    private double[] frame;

    @Override
    protected AudioFormat onConfigure(AudioFormat input) throws UnhandledAudioFormatException {
        if (input.encoding != C.ENCODING_PCM_16BIT) throw new UnhandledAudioFormatException(input);
        return new AudioFormat(input.sampleRate, input.channelCount, C.ENCODING_PCM_FLOAT);
    }

    @Override
    protected void onFlush() {
        frame = new double[inputAudioFormat.channelCount];
        equalizer.prepare(inputAudioFormat.sampleRate, frame.length);
    }

    @Override
    public void queueInput(ByteBuffer input) {
        ByteBuffer output = replaceOutputBuffer(input.remaining() * 2);
        equalizer.update();
        while (input.hasRemaining()) {
            for (int c = 0; c < frame.length; c++) frame[c] = input.getShort() / 32768.0;
            equalizer.run(frame);
            for (double x : frame) output.putFloat((float) x);
        }
        output.flip();
    }
}

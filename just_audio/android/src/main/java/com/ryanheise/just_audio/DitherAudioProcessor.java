package com.ryanheise.just_audio;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import java.nio.ByteBuffer;
import java.util.Random;

// tpdf dither, one lsb of triangular noise on the 16 bit path
final class DitherAudioProcessor extends BaseAudioProcessor {
    private final Random random = new Random();

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioFormat.NOT_SET;
        }
        return inputAudioFormat;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        ByteBuffer buffer = replaceOutputBuffer(inputBuffer.remaining());
        while (inputBuffer.remaining() >= 2) {
            int s = inputBuffer.getShort();
            s += random.nextInt(2) + random.nextInt(2) - 1;
            if (s > Short.MAX_VALUE) s = Short.MAX_VALUE;
            if (s < Short.MIN_VALUE) s = Short.MIN_VALUE;
            buffer.putShort((short) s);
        }
        buffer.flip();
    }
}

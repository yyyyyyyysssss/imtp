package org.imtp.desktop.media;

import lombok.extern.slf4j.Slf4j;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯 Java PCM 合成轻量铃声（无外部音频资源依赖），用于来电与去电提示音。
 */
@Slf4j
public class CallRingtone {

    private static final float SAMPLE_RATE = 16000f;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread thread;

    public void start(boolean incoming) {
        stop();
        running.set(true);
        thread = Thread.ofVirtual().name("call-ringtone").start(() -> {
            AudioFormat format = new AudioFormat(SAMPLE_RATE, 16, 1, true, false);
            try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
                line.open(format);
                line.start();
                while (running.get()) {
                    if (incoming) {
                        playTone(line, 523.25, 220, 0.14);
                        sleepQuiet(40);
                        if (!running.get()) break;
                        playTone(line, 659.25, 280, 0.14);
                        sleepQuiet(1600);
                    } else {
                        playTone(line, 440.0, 340, 0.09);
                        sleepQuiet(2200);
                    }
                }
                line.drain();
            } catch (Exception e) {
                log.debug("Ringtone audio unavailable: {}", e.getMessage());
            }
        });
    }

    public void stop() {
        running.set(false);
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void playTone(SourceDataLine line, double freq, int durationMs, double volume) {
        int samples = (int) (SAMPLE_RATE * durationMs / 1000.0);
        byte[] buf = new byte[samples * 2];
        int fadeSamples = Math.min(samples / 5, 400);
        for (int i = 0; i < samples; i++) {
            double env = 1.0;
            if (i < fadeSamples) {
                env = (double) i / fadeSamples;
            } else if (i > samples - fadeSamples) {
                env = (double) (samples - i) / fadeSamples;
            }
            double angle = 2.0 * Math.PI * i * freq / SAMPLE_RATE;
            short val = (short) (Math.sin(angle) * Short.MAX_VALUE * volume * env);
            buf[2 * i] = (byte) (val & 0xFF);
            buf[2 * i + 1] = (byte) ((val >> 8) & 0xFF);
        }
        line.write(buf, 0, buf.length);
    }

    private void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}

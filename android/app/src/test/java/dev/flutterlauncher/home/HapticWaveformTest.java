package dev.flutterlauncher.home;

import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

/** Host-side regression for on/off-only hardware and values outside Android's int range. */
public final class HapticWaveformTest {
    private static Map<String, Object> segment(long ms, long strength) {
        return Map.of("durationMs", ms, "amplitude", strength);
    }

    private static void expect(String code, Runnable action) {
        assertEquals(code, assertThrows(HostError.class, action::run).code);
    }

    @Test public void amplitudeFallbackPreservesTimingAndLoopOffset() {
        var steps = List.of(segment(20, 64), segment(15, 100), segment(30, 0), segment(40, 220));
        var timed = HapticWaveform.parse(steps, 1, false, true);
        assertTrue(timed.degraded());
        assertEquals(1, timed.repeat());
        assertArrayEquals(new long[]{20,15,30,40}, timed.timings());
        assertArrayEquals(new int[]{-1,-1,0,-1}, timed.amplitudes());
        var full = HapticWaveform.parse(steps, null, true, false);
        assertFalse(full.degraded());
        assertEquals(-1, full.repeat());
        assertArrayEquals(new int[]{64,100,0,220}, full.amplitudes());
        expect("unsupported", () -> HapticWaveform.parse(steps, null, false, false));
    }

    @Test public void rejectsOverflowAndSilentLoops() {
        var steps = List.of(segment(20, 64));
        expect("invalid_argument", () -> HapticWaveform.parse(steps, 1L << 32, true, true));
        expect("invalid_argument", () -> HapticWaveform.parse(List.of(segment(1, 1L << 32)), -1, true, true));
        expect("invalid_argument", () -> HapticWaveform.parse(List.of(segment(60000,-1), segment(1,0)), -1, true, false));
        expect("invalid_argument", () -> HapticWaveform.parse(List.of(segment(12,-1), segment(0,-1)), 1, true, false));
        expect("invalid_argument", () -> HapticWaveform.parse(List.of(segment(12,-1), segment(30,0)), 1, true, false));
    }
}

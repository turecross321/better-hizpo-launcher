package dev.hizpo.launcher;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ThermalMonitorTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void parseTempCHandlesMillidegreesDecidegreesDegreesAndInvalid() {
        assertEquals(92.554f, ThermalMonitor.parseTempC("92554"), 0.001f);
        assertEquals(45.0f, ThermalMonitor.parseTempC("45000\n"), 0.001f);
        assertEquals(102.34f, ThermalMonitor.parseTempC(" 102340 "), 0.001f);
        assertEquals(-5.0f, ThermalMonitor.parseTempC("-5000"), 0.001f);

        assertEquals(74.5f, ThermalMonitor.parseTempC("745"), 0.001f);

        assertEquals(68.0f, ThermalMonitor.parseTempC("68"), 0.001f);
        assertEquals(72.5f, ThermalMonitor.parseTempC("72.5\n"), 0.001f);
        assertEquals(0.0f, ThermalMonitor.parseTempC("0"), 0.001f);

        assertTrue(Float.isNaN(ThermalMonitor.parseTempC(null)));
        assertTrue(Float.isNaN(ThermalMonitor.parseTempC("")));
        assertTrue(Float.isNaN(ThermalMonitor.parseTempC("   ")));
        assertTrue(Float.isNaN(ThermalMonitor.parseTempC("not-a-number")));
        assertTrue(Float.isNaN(ThermalMonitor.parseTempC("-273000")));
        assertTrue(Float.isNaN(ThermalMonitor.parseTempC("250000")));
    }

    @Test
    public void classifyZoneMatchesCpuGpuDdrAndOther() {
        assertEquals(ThermalMonitor.ZoneKind.CPU, ThermalMonitor.classifyZone("cpu_thermal_zone\n"));
        assertEquals(ThermalMonitor.ZoneKind.CPU, ThermalMonitor.classifyZone("cpu-thermal"));
        assertEquals(ThermalMonitor.ZoneKind.CPU, ThermalMonitor.classifyZone("soc_thermal"));
        assertEquals(ThermalMonitor.ZoneKind.GPU, ThermalMonitor.classifyZone("gpu_thermal_zone"));
        assertEquals(ThermalMonitor.ZoneKind.DDR, ThermalMonitor.classifyZone("ddr_thermal_zone"));
        assertEquals(ThermalMonitor.ZoneKind.DDR, ThermalMonitor.classifyZone("dram-thermal"));
        assertEquals(ThermalMonitor.ZoneKind.OTHER, ThermalMonitor.classifyZone("battery"));
        assertEquals(ThermalMonitor.ZoneKind.OTHER, ThermalMonitor.classifyZone(null));
    }

    @Test
    public void computeThrottlePercentAndClockSummary() {
        assertEquals(18, ThermalMonitor.computeThrottlePercent(1_200_000, 1_464_000));
        assertEquals("1.20 / 1.46 GHz \u00b7 -18%",
                ThermalMonitor.formatClockSummary(1_008_000, 1_200_000, 1_464_000));

        assertEquals(0, ThermalMonitor.computeThrottlePercent(1_464_000, 1_464_000));
        assertEquals("1.46 / 1.46 GHz",
                ThermalMonitor.formatClockSummary(1_464_000, 1_464_000, 1_464_000));

        assertEquals(0, ThermalMonitor.computeThrottlePercent(1_600_000, 1_464_000));
        assertEquals(0, ThermalMonitor.computeThrottlePercent(0, 1_464_000));
        assertEquals("1.46 GHz", ThermalMonitor.formatClockSummary(0, 0, 1_464_000));
        assertEquals("\u2013", ThermalMonitor.formatClockSummary(0, 0, 0));
    }

    @Test
    public void thermalLevelTransitionsRespectHysteresis() {
        ThermalMonitor.Level lvl = ThermalMonitor.Level.COOL;
        assertFalse(lvl.isWarning());

        // Rising edge
        lvl = ThermalMonitor.nextLevel(lvl, 64.9f);
        assertEquals(ThermalMonitor.Level.COOL, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 65.0f);
        assertEquals(ThermalMonitor.Level.WARM, lvl);
        assertFalse(lvl.isWarning());

        lvl = ThermalMonitor.nextLevel(lvl, 74.9f);
        assertEquals(ThermalMonitor.Level.WARM, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 75.0f);
        assertEquals(ThermalMonitor.Level.THROTTLING, lvl);
        assertTrue(lvl.isWarning());

        lvl = ThermalMonitor.nextLevel(lvl, 87.9f);
        assertEquals(ThermalMonitor.Level.THROTTLING, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 88.0f);
        assertEquals(ThermalMonitor.Level.HOT, lvl);
        assertTrue(lvl.isWarning());

        // Falling edge with hysteresis (no flicker at 85..87.9 or 72..74.9)
        lvl = ThermalMonitor.nextLevel(lvl, 86.0f);
        assertEquals(ThermalMonitor.Level.HOT, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 85.0f);
        assertEquals(ThermalMonitor.Level.HOT, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 84.9f);
        assertEquals(ThermalMonitor.Level.THROTTLING, lvl);
        assertTrue(lvl.isWarning());

        lvl = ThermalMonitor.nextLevel(lvl, 73.5f);
        assertEquals(ThermalMonitor.Level.THROTTLING, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 72.0f);
        assertEquals(ThermalMonitor.Level.THROTTLING, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 71.9f);
        assertEquals(ThermalMonitor.Level.WARM, lvl);
        assertFalse(lvl.isWarning());

        lvl = ThermalMonitor.nextLevel(lvl, 62.0f);
        assertEquals(ThermalMonitor.Level.WARM, lvl);
        lvl = ThermalMonitor.nextLevel(lvl, 61.9f);
        assertEquals(ThermalMonitor.Level.COOL, lvl);

        // Large jumps & NaN fallback
        assertEquals(ThermalMonitor.Level.HOT, ThermalMonitor.nextLevel(ThermalMonitor.Level.COOL, 94.0f));
        assertEquals(ThermalMonitor.Level.COOL, ThermalMonitor.nextLevel(ThermalMonitor.Level.HOT, 50.0f));
        assertEquals(ThermalMonitor.Level.COOL, ThermalMonitor.nextLevel(ThermalMonitor.Level.HOT, Float.NaN));
    }

    @Test
    public void ringBufferPreservesChronologicalOrderAndWrapsCleanly() {
        ThermalMonitor.RingBuffer buf = new ThermalMonitor.RingBuffer(3);
        assertEquals(0, buf.size());
        assertFalse(buf.latest().hasAnyTemp());

        buf.push(sample(50f, 48f, 45f, 1L));
        buf.push(sample(60f, 58f, 55f, 2L));
        buf.push(sample(70f, 68f, 65f, 3L));
        assertEquals(3, buf.size());
        assertEquals(50f, buf.get(0).cpuC, 0.001f);
        assertEquals(60f, buf.get(1).cpuC, 0.001f);
        assertEquals(70f, buf.get(2).cpuC, 0.001f);
        assertEquals(70f, buf.latest().cpuC, 0.001f);

        // Overwrite oldest two entries
        buf.push(sample(80f, 77f, 74f, 4L));
        buf.push(sample(90f, 87f, 84f, 5L));
        assertEquals(3, buf.size());
        assertEquals(70f, buf.get(0).cpuC, 0.001f);
        assertEquals(80f, buf.get(1).cpuC, 0.001f);
        assertEquals(90f, buf.get(2).cpuC, 0.001f);
        assertEquals(90f, buf.latest().cpuC, 0.001f);

        float[] cpu = new float[3], gpu = new float[3], ddr = new float[3];
        int n = buf.copyTemps(cpu, gpu, ddr);
        assertEquals(3, n);
        assertEquals(70f, cpu[0], 0.001f);
        assertEquals(80f, cpu[1], 0.001f);
        assertEquals(90f, cpu[2], 0.001f);
        assertEquals(68f, gpu[0], 0.001f);
        assertEquals(84f, ddr[2], 0.001f);

        float[] tailCpu = new float[2];
        assertEquals(2, buf.copyTemps(tailCpu, null, null));
        assertEquals(80f, tailCpu[0], 0.001f);
        assertEquals(90f, tailCpu[1], 0.001f);

        buf.clear();
        assertEquals(0, buf.size());
        assertFalse(buf.latest().hasAnyTemp());
    }

    @Test
    public void readsSysfsThermalZonesAndCpufreqFiles() throws IOException {
        File thermalRoot = tmp.newFolder("thermal");
        writeFile(new File(thermalRoot, "thermal_zone0/type"), "cpu_thermal_zone\n");
        writeFile(new File(thermalRoot, "thermal_zone0/temp"), "92554\n");
        writeFile(new File(thermalRoot, "thermal_zone1/type"), "gpu_thermal_zone\n");
        writeFile(new File(thermalRoot, "thermal_zone1/temp"), "86100\n");
        writeFile(new File(thermalRoot, "thermal_zone2/type"), "ddr_thermal_zone\n");
        writeFile(new File(thermalRoot, "thermal_zone2/temp"), "71\n");

        File cpuRoot = tmp.newFolder("cpu");
        writeFile(new File(cpuRoot, "cpu0/cpufreq/scaling_cur_freq"), "1008000\n");
        writeFile(new File(cpuRoot, "cpu0/cpufreq/scaling_max_freq"), "1200000\n");
        writeFile(new File(cpuRoot, "cpu0/cpufreq/cpuinfo_max_freq"), "1464000\n");

        ThermalMonitor mon = new ThermalMonitor(thermalRoot, cpuRoot, null);
        ThermalMonitor.Sample s = mon.readOnceNow(1234L);
        assertEquals(92.554f, s.cpuC, 0.001f);
        assertEquals(86.100f, s.gpuC, 0.001f);
        assertEquals(71.0f, s.ddrC, 0.001f);
        assertEquals(92.554f, s.peakC, 0.001f);
        assertEquals(1_008_000, s.curFreqKhz);
        assertEquals(1_200_000, s.scalingMaxKhz);
        assertEquals(1_464_000, s.cpuinfoMaxKhz);
        assertEquals(18, s.throttlePct);
    }

    @Test
    public void railPowerButtonFitsCleanlyWithinRailHeight() {
        assertTrue(RailView.POWER_TOP > RailView.SEPARATOR);
        assertTrue(RailView.POWER_TOP + RailView.POWER_HEIGHT <= 600);
        assertTrue(RailView.POWER_HEIGHT >= 48);
    }

    private static ThermalMonitor.Sample sample(float cpu, float gpu, float ddr, long t) {
        return new ThermalMonitor.Sample(cpu, gpu, ddr, ThermalMonitor.peakTempC(cpu, gpu, ddr),
                1_200_000, 1_464_000, 1_464_000, 0, t);
    }

    private static void writeFile(File f, String content) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs());
        }
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}

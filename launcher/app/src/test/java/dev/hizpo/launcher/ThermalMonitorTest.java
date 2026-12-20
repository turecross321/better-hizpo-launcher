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
    public void ringBufferCopiesUsageHistoryChronologicallyAndWraps() {
        ThermalMonitor.RingBuffer buf = new ThermalMonitor.RingBuffer(3);
        buf.push(usageSample(10, 20, 40, 1L));
        buf.push(usageSample(30, -1, 45, 2L));
        buf.push(usageSample(50, 60, 50, 3L));
        buf.push(usageSample(75, 80, 55, 4L));

        int[] cpu = new int[3], gpu = new int[3], ram = new int[3];
        assertEquals(3, buf.copyUsage(cpu, gpu, ram));
        assertEquals(30, cpu[0]);
        assertEquals(50, cpu[1]);
        assertEquals(75, cpu[2]);
        assertEquals(-1, gpu[0]);
        assertEquals(60, gpu[1]);
        assertEquals(80, gpu[2]);
        assertEquals(45, ram[0]);
        assertEquals(50, ram[1]);
        assertEquals(55, ram[2]);

        int[] tailCpu = new int[2];
        assertEquals(2, buf.copyUsage(tailCpu, null, null));
        assertEquals(50, tailCpu[0]);
        assertEquals(75, tailCpu[1]);
    }

    @Test
    public void parseProcStatAndComputeCpuDelta() {
        long[] t1 = new long[2];
        assertTrue(ThermalMonitor.parseProcStat(
                "cpu  2037616 167625 1810195 1959488 2763 0 18158 0 0 0\ncpu0 1 2 3 4 5\n", t1));
        assertEquals(2037616L + 167625L + 1810195L + 1959488L + 2763L + 18158L, t1[0]);
        assertEquals(1959488L + 2763L, t1[1]);

        long[] t2 = new long[2];
        // +300 user, +100 system, +350 idle, +50 iowait => dTotal = 800, dIdle = 400 => 50%
        assertTrue(ThermalMonitor.parseProcStat(
                "cpu  2037916 167625 1810295 1959838 2813 0 18158 0 0 0", t2));
        assertEquals(50, ThermalMonitor.computeCpuPercent(t1[0], t1[1], t2[0], t2[1]));

        // Full load (0 idle delta) & completely idle (all idle delta)
        assertEquals(100, ThermalMonitor.computeCpuPercent(1000L, 400L, 1200L, 400L));
        assertEquals(0, ThermalMonitor.computeCpuPercent(1000L, 400L, 1200L, 600L));
        // Invalid / non-increasing deltas
        assertEquals(-1, ThermalMonitor.computeCpuPercent(0L, 0L, 1000L, 500L));
        assertEquals(-1, ThermalMonitor.computeCpuPercent(1000L, 500L, 1000L, 500L));
        assertEquals(-1, ThermalMonitor.computeCpuPercent(1000L, 500L, 900L, 400L));

        // 4-column kernel format without iowait
        long[] t4 = new long[2];
        assertTrue(ThermalMonitor.parseProcStat("cpu 100 50 50 200", t4));
        assertEquals(400L, t4[0]);
        assertEquals(200L, t4[1]);

        // Reject malformed or per-core lines
        assertFalse(ThermalMonitor.parseProcStat(null, t1));
        assertFalse(ThermalMonitor.parseProcStat("", t1));
        assertFalse(ThermalMonitor.parseProcStat("cpu0 100 200 300 400", t1));
        assertFalse(ThermalMonitor.parseProcStat("cpu 100 200 300", t1));
        assertFalse(ThermalMonitor.parseProcStat("cpu 100 bad 300 400", t1));
        assertFalse(ThermalMonitor.parseProcStat("cpu 0 0 0 0", t1));
    }

    @Test
    public void parsePvrGpuPercentHandlesValidAndOutOfRangeWraps() {
        String status = "Driver Status:   OK\n"
                + "Device ID: 0:128\n"
                + "Firmware Status: OK\n"
                + "GPU Utilisation: 76%\n"
                + "APM Event Count: 42\n";
        assertEquals(76, ThermalMonitor.parsePvrGpuPercent(status));
        assertEquals(0, ThermalMonitor.parsePvrGpuPercent("GPU Utilisation: 0%\n"));
        assertEquals(100, ThermalMonitor.parsePvrGpuPercent("  GPU Utilisation:   100% \r\n"));
        assertEquals(42, ThermalMonitor.parsePvrGpuPercent("GPU Utilization: 42%"));
        assertEquals(64, ThermalMonitor.parsePvrGpuPercent("GPU Utilisation: 64% (active)"));

        // Observed PowerVR wrap glitch (>100%) and negative values must be discarded (-1)
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent("GPU Utilisation: 11609%\n"));
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent("GPU Utilisation: 101%\n"));
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent("GPU Utilisation: -5%\n"));

        // Missing or malformed
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent(null));
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent(""));
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent("Driver Status: OK\n"));
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent("GPU Utilisation: N/A\n"));
        assertEquals(-1, ThermalMonitor.parsePvrGpuPercent("GPU Utilisation: 76abc\n"));
    }

    @Test
    public void parseMemInfoAndFormatRamSummary() {
        String meminfo = "MemTotal:        2097152 kB\n"
                + "MemFree:          184320 kB\n"
                + "MemAvailable:    1152088 kB\n"
                + "Buffers:           40960 kB\n"
                + "Cached:           819200 kB\n";
        int[] ram = new int[3];
        assertTrue(ThermalMonitor.parseMemInfo(meminfo, ram));
        assertEquals(923, ram[0]);   // usedMb
        assertEquals(2048, ram[1]);  // totalMb
        assertEquals(45, ram[2]);    // ramPct
        assertEquals("RAM 0.9 / 2.0 GB", ThermalMonitor.formatRamSummary(ram[0], ram[1]));
        assertEquals("RAM \u2013", ThermalMonitor.formatRamSummary(0, 0));

        // Fallback to MemFree + Buffers + Cached when MemAvailable is absent
        String legacyMeminfo = "MemTotal:        2097152 kB\n"
                + "MemFree:          524288 kB\n"
                + "Buffers:          262144 kB\n"
                + "Cached:           262144 kB\n";
        assertTrue(ThermalMonitor.parseMemInfo(legacyMeminfo, ram));
        assertEquals(1024, ram[0]);
        assertEquals(2048, ram[1]);
        assertEquals(50, ram[2]);

        // ActivityManager.MemoryInfo bytes path
        assertTrue(ThermalMonitor.computeRamStats(2L * 1024 * 1024 * 1024, 512L * 1024 * 1024, ram));
        assertEquals(1536, ram[0]);
        assertEquals(2048, ram[1]);
        assertEquals(75, ram[2]);

        // Invalid inputs
        assertFalse(ThermalMonitor.parseMemInfo(null, ram));
        assertFalse(ThermalMonitor.parseMemInfo("", ram));
        assertFalse(ThermalMonitor.parseMemInfo("MemTotal: 0 kB\nMemAvailable: 0 kB\n", ram));
        assertFalse(ThermalMonitor.computeRamStats(0L, 0L, ram));
        assertFalse(ThermalMonitor.computeRamStats(1024L, -1L, ram));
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
        assertEquals(-1, s.cpuPct);
        assertEquals(-1, s.gpuPct);
        assertEquals(-1, s.ramPct);
    }

    @Test
    public void readsProcStatPvrGpuAndMemInfoEndToEnd() throws IOException {
        File thermalRoot = tmp.newFolder("thermal2");
        File cpuRoot = tmp.newFolder("cpu2");
        File procStat = tmp.newFile("stat");
        File pvrStatus = tmp.newFile("pvr_status");
        File memInfo = tmp.newFile("meminfo");

        writeFile(procStat, "cpu  1000 0 500 2500 0 0 0 0 0 0\ncpu0 500 0 250 1250 0 0 0 0 0 0\n");
        writeFile(pvrStatus, "Driver Status: OK\nGPU Utilisation: 76%\n");
        writeFile(memInfo, "MemTotal:        2097152 kB\nMemAvailable:    1152088 kB\n");

        ThermalMonitor mon = new ThermalMonitor(thermalRoot, cpuRoot, procStat, pvrStatus, memInfo, null);

        // First read establishes CPU baseline (-1) while immediately reporting GPU & RAM
        ThermalMonitor.Sample s1 = mon.readOnceNow(1000L);
        assertEquals(-1, s1.cpuPct);
        assertEquals(76, s1.gpuPct);
        assertEquals(45, s1.ramPct);
        assertEquals(923, s1.ramUsedMb);
        assertEquals(2048, s1.ramTotalMb);
        assertTrue(s1.hasAnyUsage());
        assertTrue(s1.hasRam());

        // Second read: +600 user, +150 sys, +250 idle => dTotal = 1000, dIdle = 250 => 75% CPU
        writeFile(procStat, "cpu  1600 0 650 2750 0 0 0 0 0 0\n");
        writeFile(pvrStatus, "Driver Status: OK\nGPU Utilisation: 11609%\n");
        ThermalMonitor.Sample s2 = mon.readOnceNow(3000L);
        assertEquals(75, s2.cpuPct);
        assertEquals(-1, s2.gpuPct); // driver wrap discarded cleanly
        assertEquals(45, s2.ramPct);
    }

    @Test
    public void fanControlTurnsOnAt50AndOffAt45AcrossOutputsAndPolarity() throws IOException {
        File thermalRoot = tmp.newFolder("thermal_fan");
        File cpuRoot = tmp.newFolder("cpu_fan");
        File cpuTemp = new File(thermalRoot, "thermal_zone0/temp");
        writeFile(new File(thermalRoot, "thermal_zone0/type"), "cpu_thermal_zone\n");
        writeFile(cpuTemp, "44000\n");

        File fanCtrl = tmp.newFile("fan_ctrl");
        File ampCtrl = tmp.newFile("amp_ctrl");
        writeFile(fanCtrl, "0"); // default output: normal polarity (0 = off, 1 = on)
        writeFile(ampCtrl, "1"); // untouched when output is FAN

        ThermalMonitor mon = new ThermalMonitor(thermalRoot, cpuRoot, null, null, null, fanCtrl, ampCtrl, null);

        // 44 °C -> fan_ctrl stays 0 (off), amp_ctrl untouched
        mon.readOnceNow(1000L);
        assertEquals("0", readFileText(fanCtrl));
        assertEquals("1", readFileText(ampCtrl));

        // 49.9 °C -> still off
        writeFile(cpuTemp, "49900\n");
        mon.readOnceNow(2000L);
        assertEquals("0", readFileText(fanCtrl));

        // 50.0 °C -> turns ON (fan_ctrl=1)
        writeFile(cpuTemp, "50000\n");
        mon.readOnceNow(3000L);
        assertEquals("1", readFileText(fanCtrl));
        assertEquals("1", readFileText(ampCtrl));

        // 45.1 °C -> stays ON due to hysteresis
        writeFile(cpuTemp, "45100\n");
        mon.readOnceNow(4000L);
        assertEquals("1", readFileText(fanCtrl));

        // 45.0 °C -> turns OFF (fan_ctrl=0)
        writeFile(cpuTemp, "45000\n");
        mon.readOnceNow(5000L);
        assertEquals("0", readFileText(fanCtrl));

        // Switch to AMP bodge + inverted polarity (0 = on, 1 = off)
        mon.setFanOutput(null, ThermalMonitor.FAN_OUTPUT_AMP);
        mon.setFanInvert(null, true);
        writeFile(cpuTemp, "52000\n");
        mon.readOnceNow(6000L);
        assertEquals("0", readFileText(fanCtrl));
        assertEquals("0", readFileText(ampCtrl));

        writeFile(cpuTemp, "44000\n");
        mon.readOnceNow(7000L);
        assertEquals("1", readFileText(ampCtrl));
    }

    @Test
    public void fanModeAndCustomThresholdBehaveCorrectly() {
        // Manual On/Off ignore temperature
        assertTrue(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_ON, false, 20f, 60));
        assertTrue(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_ON, true, Float.NaN, 60));
        assertFalse(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_OFF, true, 95f, 40));
        assertFalse(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_OFF, false, Float.NaN, 40));

        // Custom 60 °C activation with 5 °C hysteresis (turns off <= 55 °C)
        assertFalse(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_AUTO, false, 59.9f, 60));
        assertTrue(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_AUTO, false, 60.0f, 60));
        assertTrue(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_AUTO, true, 55.1f, 60));
        assertFalse(ThermalMonitor.nextFanState(ThermalMonitor.FAN_MODE_AUTO, true, 55.0f, 60));

        // Polarity helper
        assertEquals((byte) '1', ThermalMonitor.sysfsByteForFan(true, false));
        assertEquals((byte) '0', ThermalMonitor.sysfsByteForFan(false, false));
        assertEquals((byte) '0', ThermalMonitor.sysfsByteForFan(true, true));
        assertEquals((byte) '1', ThermalMonitor.sysfsByteForFan(false, true));

        // Clamp bounds
        assertEquals(ThermalMonitor.FAN_TEMP_MIN, ThermalMonitor.clampFanTemp(10));
        assertEquals(ThermalMonitor.FAN_TEMP_MAX, ThermalMonitor.clampFanTemp(95));
        assertEquals(ThermalMonitor.FAN_MODE_AUTO, ThermalMonitor.clampFanMode(99));
        assertEquals(ThermalMonitor.FAN_OUTPUT_FAN, ThermalMonitor.clampFanOutput(99));
    }

    @Test
    public void wakeReapplyClampsColdFanImmediatelyAcrossNormalAndInvertedPolarity() throws IOException {
        File thermalRoot = tmp.newFolder("thermal_wake_cold");
        File cpuRoot = tmp.newFolder("cpu_wake_cold");
        File cpuTemp = new File(thermalRoot, "thermal_zone0/temp");
        writeFile(new File(thermalRoot, "thermal_zone0/type"), "cpu_thermal_zone\n");
        writeFile(cpuTemp, "55000\n");

        File fanCtrl = tmp.newFile("fan_ctrl_wake_cold");
        File ampCtrl = tmp.newFile("amp_ctrl_wake_cold");
        writeFile(fanCtrl, "0");
        writeFile(ampCtrl, "0");

        ThermalMonitor mon = new ThermalMonitor(thermalRoot, cpuRoot, null, null, null, fanCtrl, ampCtrl, null);
        mon.setFanOutput(null, ThermalMonitor.FAN_OUTPUT_AMP);
        // Sleep hot (55 °C) -> fanOn = true, amp_ctrl = '1'
        mon.readOnceNow(1000L);
        assertTrue(mon.isFanOn());
        assertEquals("1", readFileText(ampCtrl));

        // Wake cold (25 °C) with vendor resetting amp_ctrl to '1'
        writeFile(cpuTemp, "25000\n");
        writeFile(ampCtrl, "1");
        mon.reapplyFanFromLiveTemp();
        assertFalse(mon.isFanOn());
        assertEquals("0", readFileText(ampCtrl));

        // Repeat with fanInvert = true: sleep hot -> '0', wake cold with vendor drift '0' -> '1'
        mon.setFanInvert(null, true);
        writeFile(cpuTemp, "55000\n");
        mon.readOnceNow(2000L);
        assertTrue(mon.isFanOn());
        assertEquals("0", readFileText(ampCtrl));

        writeFile(cpuTemp, "25000\n");
        writeFile(ampCtrl, "0");
        mon.reapplyFanFromLiveTemp();
        assertFalse(mon.isFanOn());
        assertEquals("1", readFileText(ampCtrl));
    }

    @Test
    public void wakeDriftCheckReclampsAmpAndFanWithoutFullPoll() throws IOException {
        File thermalRoot = tmp.newFolder("thermal_wake_drift");
        File cpuRoot = tmp.newFolder("cpu_wake_drift");
        File cpuTemp = new File(thermalRoot, "thermal_zone0/temp");
        writeFile(new File(thermalRoot, "thermal_zone0/type"), "cpu_thermal_zone\n");
        writeFile(cpuTemp, "25000\n");

        File fanCtrl = tmp.newFile("fan_ctrl_wake_drift");
        File ampCtrl = tmp.newFile("amp_ctrl_wake_drift");
        writeFile(fanCtrl, "0");
        writeFile(ampCtrl, "0");

        ThermalMonitor mon = new ThermalMonitor(thermalRoot, cpuRoot, null, null, null, fanCtrl, ampCtrl, null);
        mon.setFanOutput(null, ThermalMonitor.FAN_OUTPUT_AMP);
        mon.reapplyFanFromLiveTemp();
        assertFalse(mon.isFanOn());
        assertEquals("0", readFileText(ampCtrl));

        // Vendor overwrites amp_ctrl back to ON ('1') mid-wake; drift check clamps it back to '0'
        writeFile(ampCtrl, "1");
        mon.reapplyFanIfDrifted();
        assertEquals("0", readFileText(ampCtrl));

        // Same when output is FAN_OUTPUT_FAN
        mon.setFanOutput(null, ThermalMonitor.FAN_OUTPUT_FAN);
        mon.reapplyFanFromLiveTemp();
        assertEquals("0", readFileText(fanCtrl));
        writeFile(fanCtrl, "1");
        mon.reapplyFanIfDrifted();
        assertEquals("0", readFileText(fanCtrl));
    }

    @Test
    public void manualFanModeOnStaysOnAcrossWakeReapplyAndDriftCheck() throws IOException {
        File thermalRoot = tmp.newFolder("thermal_wake_manual");
        File cpuRoot = tmp.newFolder("cpu_wake_manual");
        File cpuTemp = new File(thermalRoot, "thermal_zone0/temp");
        writeFile(new File(thermalRoot, "thermal_zone0/type"), "cpu_thermal_zone\n");
        writeFile(cpuTemp, "25000\n");

        File fanCtrl = tmp.newFile("fan_ctrl_wake_manual");
        File ampCtrl = tmp.newFile("amp_ctrl_wake_manual");
        writeFile(fanCtrl, "0");
        writeFile(ampCtrl, "0");

        ThermalMonitor mon = new ThermalMonitor(thermalRoot, cpuRoot, null, null, null, fanCtrl, ampCtrl, null);
        mon.setFanOutput(null, ThermalMonitor.FAN_OUTPUT_AMP);
        mon.setFanMode(null, ThermalMonitor.FAN_MODE_ON);

        mon.reapplyFanFromLiveTemp();
        assertTrue(mon.isFanOn());
        assertEquals("1", readFileText(ampCtrl));

        // Vendor writes OFF ('0') mid-wake; drift check restores ON ('1')
        writeFile(ampCtrl, "0");
        mon.reapplyFanIfDrifted();
        assertTrue(mon.isFanOn());
        assertEquals("1", readFileText(ampCtrl));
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

    private static ThermalMonitor.Sample usageSample(int cpuPct, int gpuPct, int ramPct, long t) {
        return new ThermalMonitor.Sample(55f, 52f, 49f, 55f,
                1_200_000, 1_464_000, 1_464_000, 0,
                cpuPct, gpuPct, ramPct, 1024, 2048, t);
    }

    private static String readFileText(File f) throws IOException {
        byte[] buf = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n = in.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n, StandardCharsets.UTF_8);
        }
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

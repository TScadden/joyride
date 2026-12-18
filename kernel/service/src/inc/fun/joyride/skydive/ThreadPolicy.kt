package inc.`fun`.joyride.skydive

import android.util.Log
import java.io.File

/**
 * How many inference threads the on-device engine should run (fix3).
 *
 * llama.cpp math scales with threads only until the little cores join
 * and start dragging the barrier: the right count on a big.LITTLE phone
 * is the number of PERFORMANCE cores. fix2's planners hard-coded 4,
 * which happens to match the Pixel 9a (Tensor G4: 1× Cortex-X4 +
 * 3× Cortex-A720 performance cores over 4× A520) but was a guess, not
 * a measurement. This policy reads each core's rated max frequency
 * from sysfs and counts the cores within 3/4 of the fastest — the
 * performance cluster(s) — falling back to 4 (capped by the visible
 * core count) when sysfs is unreadable. The counting rule is pure and
 * unit-tested; only the sysfs read touches the device.
 */
object ThreadPolicy {
    private const val TAG = "Joyride"
    private const val MAX_THREADS = 8

    @Volatile private var cached: Int = -1

    /** Performance-core count for this device, computed once. */
    fun deviceThreadCount(): Int {
        val hit = cached
        if (hit > 0) return hit
        val freqs = readCpuMaxFreqsKhz()
        val count = bigCoreCount(freqs,
            fallback = minOf(4, Runtime.getRuntime().availableProcessors())
                .coerceAtLeast(1))
        Log.i(TAG, "threads policy: maxFreqsKhz=$freqs -> threads=$count")
        cached = count
        return count
    }

    /**
     * Count cores whose max frequency is at least 3/4 of the fastest
     * core's — the performance cluster(s). [fallback] when the list is
     * empty or unusable. Result is clamped to 1..[MAX_THREADS].
     */
    fun bigCoreCount(maxFreqsKhz: List<Long>, fallback: Int): Int {
        val usable = maxFreqsKhz.filter { it > 0 }
        if (usable.isEmpty()) return fallback.coerceIn(1, MAX_THREADS)
        val fastest = usable.max()
        val threshold = fastest * 3 / 4
        return usable.count { it >= threshold }.coerceIn(1, MAX_THREADS)
    }

    /** Rated max frequency (kHz) of every visible CPU, in core order. */
    fun readCpuMaxFreqsKhz(): List<Long> {
        val cpus = File("/sys/devices/system/cpu")
            .listFiles { f -> f.isDirectory && f.name.matches(Regex("cpu\\d+")) }
            ?.sortedBy { it.name.removePrefix("cpu").toIntOrNull() ?: Int.MAX_VALUE }
            ?: return emptyList()
        return cpus.map { cpu ->
            runCatching {
                File(cpu, "cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrDefault(0L)
        }
    }
}

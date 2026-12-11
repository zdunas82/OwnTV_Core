package tv.own.owntv.player

/**
 * AV1 decoded in software, on a device with no hardware AV1 decoder for the file.
 *
 * The engine's FFmpeg carries dav1d, which decodes AV1 fast enough on big ARM cores (Cortex-A57 and
 * up) to play films above 1080p. The NVIDIA Shield is the case that asked for it: no hardware AV1,
 * a system software decoder that stops at 1080p, and a 10-bit AV1 film that played as sound over a
 * black screen on both engines. The >1080p decode guard still holds for every other codec, and for
 * AV1 on little cores (A53/A55 and kin), where software decoding that size stutters and, held long
 * enough, gets the app killed.
 */
internal object SoftwareAv1 {
    /** Little in-order ARM cores by `CPU part`: Cortex-A7, A35, A53, A55, A510, A520. */
    private val LITTLE_PARTS = setOf("0xc07", "0xd04", "0xd03", "0xd05", "0xd46", "0xd80")

    private val CPU_PART = Regex("""(?m)^CPU part\s*:\s*(0x[0-9a-fA-F]+)""")

    /** Cores listed in [cpuinfo] (the text of /proc/cpuinfo) that are not little cores. A layout
     *  without `CPU part` lines (x86, an emulator) counts none, so it never unlocks anything. */
    fun bigCores(cpuinfo: String): Int =
        CPU_PART.findAll(cpuinfo).count { it.groupValues[1].lowercase() !in LITTLE_PARTS }

    /** Four big cores or more: dav1d keeps up with AV1 above 1080p. Read once per process. */
    val strongCpu: Boolean by lazy {
        runCatching { bigCores(java.io.File("/proc/cpuinfo").readText()) >= MIN_BIG_CORES }.getOrDefault(false)
    }

    private const val MIN_BIG_CORES = 4
}

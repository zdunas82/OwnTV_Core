package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which CPUs may decode AV1 above 1080p in software: only those with four big cores or more. */
class SoftwareAv1Test {

    private fun cpuinfo(vararg parts: String) = parts.mapIndexed { i, part ->
        "processor\t: $i\nBogoMIPS\t: 38.40\nCPU implementer\t: 0x41\nCPU part\t: $part\nCPU revision\t: 1\n"
    }.joinToString("\n")

    @Test fun shieldsFourA57sAreBig() {
        assertEquals(4, SoftwareAv1.bigCores(cpuinfo("0xd07", "0xd07", "0xd07", "0xd07")))
    }

    @Test fun aQuadA53TvBoxHasNone() {
        assertEquals(0, SoftwareAv1.bigCores(cpuinfo("0xd03", "0xd03", "0xd03", "0xd03")))
    }

    @Test fun anA55BoxHasNoneEitherInUpperCase() {
        assertEquals(0, SoftwareAv1.bigCores(cpuinfo("0xD05", "0xD05", "0xD05", "0xD05")))
    }

    @Test fun bigLittleCountsOnlyTheBigCluster() {
        // Four A55 plus four A76: the A76s carry dav1d.
        val mixed = cpuinfo("0xd05", "0xd05", "0xd05", "0xd05", "0xd0b", "0xd0b", "0xd0b", "0xd0b")
        assertEquals(4, SoftwareAv1.bigCores(mixed))
    }

    @Test fun aLayoutWithoutCpuPartsUnlocksNothing() {
        assertEquals(0, SoftwareAv1.bigCores("processor\t: 0\nvendor_id\t: GenuineIntel\nmodel name\t: x86\n"))
        assertEquals(0, SoftwareAv1.bigCores(""))
    }
}

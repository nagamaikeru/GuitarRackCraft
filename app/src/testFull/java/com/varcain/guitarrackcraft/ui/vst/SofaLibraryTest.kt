package com.varcain.guitarrackcraft.ui.vst
import org.junit.Assert.assertEquals
import org.junit.Test
class SofaLibraryTest {
    @Test fun namesAreSafe() {
        assertEquals("my_HRTF", SofaLibrary.safeStem("my HRTF.sofa"))
        assertEquals("HRTF", SofaLibrary.safeStem("....SOFA"))
        assertEquals("x", SofaLibrary.safeStem("x.SOFA"))
    }
    @Test(expected = IllegalArgumentException::class)
    fun rejectsOtherFileTypes() { SofaLibrary.safeStem("plugin.exe") }
}

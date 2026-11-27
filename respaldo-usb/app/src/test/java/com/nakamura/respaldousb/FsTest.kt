package com.nakamura.respaldousb

import org.junit.Assert.assertEquals
import org.junit.Test

class FsTest {
    private val mounts = listOf(
        "/dev/block/dm-50 /data f2fs rw,lazytime 0 0",
        "/dev/fuse /storage/1A2B-3C4D fuse rw,lazytime,nosuid,nodev 0 0",
        "/dev/block/vold/public:8,1 /mnt/media_rw/1A2B-3C4D vfat rw,dirsync,nosuid 0 0",
        "/dev/block/vold/public:8,17 /mnt/media_rw/9F00-AA11 exfat rw,dirsync,nosuid 0 0",
    )

    @Test
    fun detectsFormat() {
        assertEquals(UsbFs.FAT32, Usb.parseFs(mounts, "1A2B-3C4D")?.first)
        assertEquals(UsbFs.EXFAT, Usb.parseFs(mounts, "9f00-aa11")?.first)
        assertEquals(null, Usb.parseFs(mounts, "0000-0000"))
    }
}

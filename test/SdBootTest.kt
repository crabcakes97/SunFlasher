package com.cronch.sunflasher

fun check(name: String, cond: Boolean) {
    println((if (cond) "PASS " else "FAIL ") + name)
    if (!cond) kotlin.system.exitProcess(1)
}

fun main() {
    // 1: normal phone, SD in slot
    val d1 = """
DEV mmcblk0 0 61071360 /sys/devices/platform/soc/mmcblk0/block/mmcblk0
MODEL mmcblk0
DEV mmcblk1 1 62333952 /sys/devices/platform/soc/mmcblk1/block/mmcblk1
MODEL mmcblk1 SD32G
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
/dev/block/mmcblk1p1 /storage/1234-5678 vfat rw 0 0
""".trimIndent()
    val s1 = SdBoot.parseScan(d1) {}
    check("1 cards", s1.cards.map { it.name } == listOf("mmcblk1"))
    check("1 kind", s1.cards[0].kind == "SD slot")
    check("1 size", s1.cards[0].sizeBytes == 62333952L * 512)
    check("1 internal", s1.internalDisk == "mmcblk0")

    // 2: /data behind dm, USB reader + empty reader slot
    val d2 = """
DEV mmcblk0 0 61071360 /sys/devices/x/mmcblk0
MODEL mmcblk0
DEV sda 1 31277232 /sys/devices/platform/usb1/1-1/block/sda
MODEL sda USB Card Reader
DEV sdb 1 0 /sys/devices/platform/usb1/1-1/block/sdb
MODEL sdb USB Card Reader
SLAVES dm-47 mmcblk0p77
MOUNTS
/dev/block/dm-47 /data f2fs rw 0 0
""".trimIndent()
    val s2 = SdBoot.parseScan(d2) {}
    check("2 cards", s2.cards.map { it.name } == listOf("sda"))
    check("2 kind", s2.cards[0].kind == "USB reader")
    check("2 internal via dm", s2.internalDisk == "mmcblk0")
    check("2 empty excluded", s2.excluded.any { it.startsWith("sdb") })

    // 3: hostile sysfs — internal claims removable, mmcblk1 backs /data
    val d3 = """
DEV mmcblk0 1 61071360 /sys/devices/x/mmcblk0
MODEL mmcblk0
DEV mmcblk1 1 62333952 /sys/devices/x/mmcblk1
MODEL mmcblk1
MOUNTS
/dev/block/mmcblk1p9 /data ext4 rw 0 0
""".trimIndent()
    val s3 = SdBoot.parseScan(d3) {}
    check("3 no cards offered", s3.cards.isEmpty())
    check("3 both excluded", s3.excluded.size == 2)

    // 4: wholeDisk
    check("wd mmc part", SdBoot.wholeDisk("/dev/block/mmcblk0p12") == "mmcblk0")
    check("wd sd part", SdBoot.wholeDisk("/dev/block/sda1") == "sda")
    check("wd whole", SdBoot.wholeDisk("/dev/block/mmcblk1") == "mmcblk1")
    check("wd by-name null", SdBoot.wholeDisk("/dev/block/by-name/userdata") == null)
    check("wd dm null", SdBoot.wholeDisk("/dev/block/dm-47") == null)
    println("ALL PASS")
}

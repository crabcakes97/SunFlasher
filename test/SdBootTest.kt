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

    // 4: Samsung-style slot — real card, removable=0 (the 1.2.0 bug)
    val d4 = """
UID 0
DEV mmcblk0 0 122142720 /sys/devices/platform/soc/mmcblk0/block/mmcblk0
MODEL mmcblk0
PART mmcblk0 userdata
PART mmcblk0 super
DEV mmcblk1 0 62333952 /sys/devices/platform/soc/mmcblk1/block/mmcblk1
MODEL mmcblk1 SD32G
MOUNTS
/dev/block/dm-47 /data f2fs rw 0 0
/dev/block/mmcblk1p1 /storage/1234-5678 vfat rw 0 0
SLAVES dm-47 mmcblk0p77
""".trimIndent()
    val s4 = SdBoot.parseScan(d4) {}
    check("4 samsung card listed", s4.cards.map { it.name } == listOf("mmcblk1"))
    check("4 removable flag carried", !s4.cards[0].removable)
    check("4 mounted surfaced", s4.cards[0].mountedAt == "/storage/1234-5678")
    check("4 root ok", s4.rootOk)
    check("4 seen diag", s4.seen.size == 2 && s4.seen[0].verdict.startsWith("internal storage"))

    // 5: USB reader removable=0 with card; empty reader size 0
    val d5 = """
UID 0
DEV mmcblk0 0 61071360 /sys/devices/x/mmcblk0
MODEL mmcblk0
DEV sda 0 31277232 /sys/devices/platform/usb1/1-1/block/sda
MODEL sda USB Card Reader
DEV sdb 0 0 /sys/devices/platform/usb1/1-1/block/sdb
MODEL sdb USB Card Reader
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
""".trimIndent()
    val s5 = SdBoot.parseScan(d5) {}
    check("5 usb fixed-flag listed", s5.cards.map { it.name } == listOf("sda"))
    check("5 empty reader excluded", s5.excluded.any { it.startsWith("sdb") })

    // 6: disk with internal partitions never lists, even mmcblk1 removable=1
    val d6 = """
UID 0
DEV mmcblk0 0 61071360 /sys/devices/x/mmcblk0
MODEL mmcblk0
DEV mmcblk1 1 62333952 /sys/devices/x/mmcblk1
MODEL mmcblk1
PART mmcblk1 userdata
PART mmcblk1 vendor
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
""".trimIndent()
    val s6 = SdBoot.parseScan(d6) {}
    // 1.2.2: internal positively known (mmcblk0 backs /data), so a
    // card with Android partitions lists with a warning — rewriting
    // an sdboot card is the point. Blind scans still withhold (11).
    check("6 android-part card listed", s6.cards.map { it.name } == listOf("mmcblk1"))
    check("6 warning set", s6.cards[0].warning != null)

    // 7: scan without root is flagged, not "no card"
    val d7 = """
UID 2000
DEV mmcblk1 0 62333952 /sys/devices/x/mmcblk1
MODEL mmcblk1
MOUNTS
""".trimIndent()
    val s7 = SdBoot.parseScan(d7) {}
    check("7 root missing flagged", !s7.rootOk)

    // 8: wholeDisk
    check("wd mmc part", SdBoot.wholeDisk("/dev/block/mmcblk0p12") == "mmcblk0")
    check("wd sd part", SdBoot.wholeDisk("/dev/block/sda1") == "sda")
    check("wd whole", SdBoot.wholeDisk("/dev/block/mmcblk1") == "mmcblk1")
    check("wd by-name null", SdBoot.wholeDisk("/dev/block/by-name/userdata") == null)
    check("wd dm null", SdBoot.wholeDisk("/dev/block/dm-47") == null)

    // 9: UFS Motorola — internal sda, boot LUN sdb, SD is mmcblk0
    // (the 1.2.1 hard mmcblk0 exclusion hid this card completely)
    val d9 = """
UID 0
IDOUT uid=0(root) gid=0(root)
PHONE moto g play - 2026 16
DEV sda removable=0 sectors=238698496 path=/sys/devices/platform/soc/1d84000.ufshc/host0/target0:0:0/0:0:0:0/block/sda
MODEL sda MT6835
PART sda userdata
PART sda super
DEV sdb removable=0 sectors=8192 path=/sys/devices/platform/soc/1d84000.ufshc/host0/target0:0:0/0:0:0:1/block/sdb
MODEL sdb
DEV mmcblk0 removable=1 sectors=62333952 path=/sys/devices/platform/soc/11230000.mmc/mmc_host/mmc0/mmc0:aaaa/block/mmcblk0
MODEL mmcblk0 SD32G
SLAVES dm-47 sda12
BYNAME userdata /dev/block/sda12
BYNAME super /dev/block/sda11
VOLD public:179,1 /dev/block/mmcblk0p1
DEVBLOCK mmcblk0 mmcblk0p1 sda sda12 sdb
PARTITIONS
major minor  #blocks  name
   8        0  119349248 sda
 179        0   31166976 mmcblk0
 179        1   31165952 mmcblk0p1
VOLUMES
public:179,1 mounted 1234-5678
private mounted null
MOUNTS
/dev/block/dm-47 /data f2fs rw 0 0
/dev/block/mmcblk0p1 /storage/1234-5678 vfat rw 0 0
END
""".trimIndent()
    val s9 = SdBoot.parseScan(d9) {}
    check("9 ufs moto card listed", s9.cards.map { it.name } == listOf("mmcblk0"))
    check("9 internal is sda", s9.internalDisk == "sda")
    check("9 boot lun excluded", s9.excluded.any { it.startsWith("sdb") })
    check("9 mounted surfaced", s9.cards[0].mountedAt == "/storage/1234-5678")
    check("9 report has verdicts", s9.report.contains("mmcblk0") && s9.report.contains("LISTED"))

    // 10: sdboot card (boot/system partitions) on eMMC phone lists
    val d10 = """
UID 0
DEV mmcblk0 removable=0 sectors=61071360 path=/sys/devices/x/mmcblk0
MODEL mmcblk0
PART mmcblk0 userdata
DEV mmcblk1 removable=1 sectors=62333952 path=/sys/devices/x/mmcblk1
MODEL mmcblk1
PART mmcblk1 boot
PART mmcblk1 system
PART mmcblk1 vendor
BYNAME userdata /dev/block/mmcblk0p77
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
END
""".trimIndent()
    val s10 = SdBoot.parseScan(d10) {}
    check("10 sdboot card listed", s10.cards.map { it.name } == listOf("mmcblk1"))
    check("10 warning names partitions", s10.cards[0].warning!!.contains("boot"))

    // 11: blind scan — no mounts, no by-name. Questionable withheld.
    val d11 = """
UID 0
DEV mmcblk0 removable=0 sectors=61071360 path=/sys/devices/x/mmcblk0
MODEL mmcblk0
DEV mmcblk1 removable=1 sectors=62333952 path=/sys/devices/x/mmcblk1
MODEL mmcblk1
PART mmcblk1 userdata
MOUNTS
END
""".trimIndent()
    val s11 = SdBoot.parseScan(d11) {}
    check("11 blind scan offers nothing questionable", s11.cards.isEmpty())
    check("11 report says unidentified", s11.report.contains("COULD NOT IDENTIFY"))

    // 12: sysfs blind, /proc/partitions + volumes carry the card
    val d12 = """
UID 0
BYNAME userdata /dev/block/mmcblk0p77
VOLD public:179,65 /dev/block/mmcblk1p1
PARTITIONS
major minor  #blocks  name
 179        0   30535680 mmcblk0
 179       64   31166976 mmcblk1
 179       65   31165952 mmcblk1p1
VOLUMES
public:179,65 mounted ABCD-1234
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
END
""".trimIndent()
    val s12 = SdBoot.parseScan(d12) {}
    check("12 partitions-source card listed", s12.cards.map { it.name } == listOf("mmcblk1"))
    check("12 size from partitions", s12.cards[0].sizeBytes == 31166976L * 1024)
    check("12 mounted from volumes", s12.cards[0].mountedAt == "/storage/ABCD-1234")

    // 13: field-shift regression — removable cat failed, sectors fine
    val d13 = """
UID 0
DEV mmcblk0 removable=0 sectors=61071360 path=/sys/devices/x/mmcblk0
MODEL mmcblk0
DEV mmcblk1 removable=? sectors=62333952 path=/sys/devices/x/mmcblk1
MODEL mmcblk1
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
END
""".trimIndent()
    val s13 = SdBoot.parseScan(d13) {}
    check("13 missing removable still lists", s13.cards.map { it.name } == listOf("mmcblk1"))
    check("13 size intact", s13.cards[0].sizeBytes == 62333952L * 512)

    // 14: PARTNAME garbage does not exclude; adoptable card withheld
    val d14 = """
UID 0
DEV mmcblk0 removable=0 sectors=61071360 path=/sys/devices/x/mmcblk0
MODEL mmcblk0
DEV mmcblk1 removable=1 sectors=62333952 path=/sys/devices/x/mmcblk1
MODEL mmcblk1
PART mmcblk1 \x00garbage!!
PART mmcblk1 Some Random Name
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
END
""".trimIndent()
    val s14 = SdBoot.parseScan(d14) {}
    check("14 garbage partnames list clean", s14.cards.map { it.name } == listOf("mmcblk1") && s14.cards[0].warning == null)

    val d15 = """
UID 0
DEV mmcblk0 removable=0 sectors=61071360 path=/sys/devices/x/mmcblk0
MODEL mmcblk0
DEV mmcblk1 removable=1 sectors=62333952 path=/sys/devices/x/mmcblk1
MODEL mmcblk1
MOUNTS
/dev/block/mmcblk1p2 /data f2fs rw 0 0
END
""".trimIndent()
    val s15 = SdBoot.parseScan(d15) {}
    check("15 adoptable card never offered", s15.cards.isEmpty())

    // 16: USB reader on usb bus lists; empty dump still reports
    val d16 = """
UID 0
DEV mmcblk0 removable=0 sectors=61071360 path=/sys/devices/x/mmcblk0
MODEL mmcblk0
DEV sda removable=1 sectors=31277232 path=/sys/devices/platform/soc/usb1/1-1/1-1:1.0/host0/target0:0:0/0:0:0:0/block/sda
MODEL sda USB Card Reader
MOUNTS
/dev/block/mmcblk0p77 /data f2fs rw 0 0
END
""".trimIndent()
    val s16 = SdBoot.parseScan(d16) {}
    check("16 usb reader listed", s16.cards.map { it.name } == listOf("sda") && s16.cards[0].kind == "USB reader")

    val s17 = SdBoot.parseScan("") {}
    check("17 empty dump reports, no root", s17.cards.isEmpty() && !s17.rootOk && s17.report.isNotEmpty())
    println("ALL PASS")
}

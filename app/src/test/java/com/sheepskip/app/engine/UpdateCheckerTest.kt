package com.sheepskip.app.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateCheckerTest {
    @get:Rule val temp = TemporaryFolder()
    private val pkg = "com.sheepskip.app"

    @Test fun cleanupRemovesInstalledAndOlderButRetainsUninstalledAndUnknownFiles() {
        val dir = temp.newFolder("update")
        val versions = mapOf("old" to 79L, "current" to 80L, "next" to 81L,
            "foreign" to 79L, "invalid" to 0L)
        val files = (versions.keys + "broken" + "throws").associateWith {
            File(dir, "sheepskip-$it.apk").apply { writeText("fixture") }
        }
        val unrelated = File(dir, "other.apk").apply { writeText("keep") }
        val partial = File(dir, "sheepskip-next.apk.part").apply { writeText("keep") }
        val folder = File(dir, "sheepskip-folder.apk").apply { mkdir() }
        val outside = temp.newFile("sheepskip-outside.apk")
        val count = UpdateChecker.cleanupInstalledApks(dir, 80, pkg) { file ->
            val name = file.name.removePrefix("sheepskip-").removeSuffix(".apk")
            if (name == "throws") error("unreadable")
            versions[name]?.let { (if (name == "foreign") "another.app" else pkg) to it }
        }
        assertEquals(2, count)
        assertFalse(files.getValue("old").exists())
        assertFalse(files.getValue("current").exists())
        for (name in listOf("next", "foreign", "invalid", "broken", "throws")) {
            assertTrue(name, files.getValue(name).exists())
        }
        assertTrue(unrelated.exists()); assertTrue(partial.exists())
        assertTrue(folder.isDirectory); assertTrue(outside.exists())
    }

    @Test fun cancelledOrFailedInstallationKeepsDownloadedNewVersionUntilInstalled() {
        val dir = temp.newFolder("update")
        val apk = File(dir, "sheepskip-2.2.261208.81.apk").apply { writeText("fixture") }
        assertEquals(0, UpdateChecker.cleanupInstalledApks(dir, 80, pkg) { pkg to 81L })
        assertTrue(apk.exists())
        assertEquals(1, UpdateChecker.cleanupInstalledApks(dir, 81, pkg) { pkg to 81L })
        assertFalse(apk.exists())
        assertEquals(0, UpdateChecker.cleanupInstalledApks(dir, 81, pkg) { pkg to 81L })
    }

    @Test fun unavailableInstalledVersionDoesNotRemoveAnything() {
        val dir = temp.newFolder("update")
        val apk = File(dir, "sheepskip-old.apk").apply { writeText("fixture") }
        assertEquals(0, UpdateChecker.cleanupInstalledApks(dir, 0, pkg) { error("must not parse") })
        assertTrue(apk.exists())
        assertEquals(0, UpdateChecker.cleanupInstalledApks(File(dir, "missing"), 81, pkg) { pkg to 79L })
    }
}

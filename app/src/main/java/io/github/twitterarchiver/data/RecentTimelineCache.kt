package io.github.twitterarchiver.data

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal object RecentTimelineCache {
    private var generation = 0L
    private var clearing = false

    @Synchronized fun epoch(): Long? = generation.takeUnless { clearing }

    @Synchronized fun beginClear() {
        generation++
        clearing = true
    }

    @Synchronized fun endClear() {
        clearing = false
    }

    @Synchronized fun write(epoch: Long?, file: File, bytes: ByteArray) {
        if (clearing || epoch != generation) return
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            temp.parentFile?.mkdirs()
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.io.IOException) {
            android.util.Log.w("RecentTimelineCache", "Timeline cache write failed", e)
        } finally {
            temp.delete()
        }
    }
}

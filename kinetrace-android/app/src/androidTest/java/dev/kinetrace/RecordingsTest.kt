package dev.kinetrace

import android.content.Context
import java.io.File
import java.nio.file.Files

/** Only touch an isolated test folder, never the device's recordings. */
internal fun checkRecordings(context: Context) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "recordings").toFile()
    try {
        check(Recording.list(root).isEmpty())
        fun clip(id: Long) = Clip(File(root,id.toString()).apply { mkdir() })
        val original = clip(1000)
        original.original.writeText("one")
        val square = clip(2000)
        square.rendered(true).writeText("two")
        val full = clip(3000)
        val owned = listOf(full.original,full.rendered(false),full.rendered(true),full.track,
            full.stats,File(full.dir,"render-123.tmp.mp4"))
        owned.forEach { it.writeText("data") }
        val other = File(full.dir,"unrelated.mp4").apply { writeText("keep") }
        val nested = File(full.dir,"nested").apply { mkdir() }
        val link = File(root,"4000")
        Files.createSymbolicLink(link.toPath(),original.dir.toPath())
        val records = Recording.list(root)
        check(records.map { it.timestamp } == listOf(3000L,2000L,1000L))
        check(records[2].videos.single().second == original.original)
        check(records[1].videos.single().second == square.rendered(true))
        val first = records.first()
        check(first.videos.size == 3 && first.videos.last().second == full.rendered(false))
        check(first.bytes == owned.size * 4L)
        check(first.delete())
        check(owned.none { it.exists() } && nested.isDirectory && other.readText() == "keep")
        check(Recording.list(root).size == 2 && original.original.isFile && square.rendered(true).isFile)
        check(link.delete())
        check(records[1].delete() && !square.dir.exists())
        check(records[2].delete() && !original.dir.exists())
        check(Recording.list(root).isEmpty())
    } finally { root.deleteRecursively() }
}

package dev.kinetrace

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal fun Context.recordingsFolder() = File(getExternalFilesDir(null) ?: filesDir, "KineTrace")

internal class Clip(val dir: File) {
    val original = File(dir, "original.mp4")
    val track = File(dir, "track.jsonl")
    val stats = File(dir, "track.jsonl.csv")
    fun rendered(square: Boolean) = File(dir, if (square) "square.mp4" else "follow.mp4")
}

/** A snapshot of one recording. The last video is the default for playback. */
internal class Recording private constructor(
    private val dir: File,
    val timestamp: Long,
    val videos: List<Pair<Int, File>>,
    private val files: List<File>
) {
    val bytes = files.sumOf { it.length() }

    // Only delete the files included in the confirmation. Never traverse a
    // subdirectory or remove other files added to the recording directory.
    fun delete(): Boolean {
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return false
        var success = true
        for (file in files) {
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && !file.delete()) success = false
        }
        if (dir.list()?.isEmpty() == true) dir.delete()
        return success
    }

    companion object {
        fun list(folder: File): List<Recording> = folder.listFiles().orEmpty().mapNotNull { dir ->
            val time = dir.name.toLongOrNull() ?: return@mapNotNull null
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return@mapNotNull null
            val clip = Clip(dir)
            val files = dir.listFiles().orEmpty().filter {
                Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
            }
            // Even if processing failed or tracking data is missing, keep
            // any surviving original or rendered video available.
            val videos = listOf(
                R.string.original to clip.original,
                R.string.square to clip.rendered(true),
                R.string.reframed to clip.rendered(false)
            ).filter { it.second in files }
            if (videos.isEmpty()) return@mapNotNull null
            val owned = files.filter { file ->
                file == clip.track || file == clip.stats || videos.any { it.second == file } ||
                    file.name == "capture.tmp.mp4" || file.name.matches(renderTemp)
            }
            Recording(dir, time, videos, owned)
        }.sortedByDescending { it.timestamp }

        private val renderTemp = Regex("""render--?[0-9]+\.tmp\.mp4""")
    }
}

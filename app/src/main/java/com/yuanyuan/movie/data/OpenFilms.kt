package com.yuanyuan.movie.data

/**
 * Only full, unmodified films from Blender's official Open Movies channel.
 * These are progressive files from PeerTube files[].fileUrl, not the watch pages,
 * CMS endpoints, trailers, silent streams or fragmented HLS segments.
 * Keep this list out of Prefs, catalog/search aggregation and source probes.
 */
internal object OpenFilms {
    private const val KEY = "yy_blender_open_films"
    private const val STUDIO_CREDIT = "(CC) Blender Foundation | studio.blender.org"

    class Film(
        val title: String,
        val director: String,
        val duration: String,
        val fps: Int,
        val bytes: Long,
        val id: String,
        val watchUrl: String,
        val attribution: String,
        val licenseVersion: String,
        val rightsUrl: String,
        fileId: String = id
    ) {
        val mediaUrl = "https://video.blender.org/object-storage/web_videos/$fileId-1080.mp4"
        val licenseUrl = "https://creativecommons.org/licenses/by/$licenseVersion/"
        val license = "CC BY $licenseVersion"

        fun movie(): Movie {
            val episode = Episode("正片", mediaUrl, "video/mp4")
            val line = PlayLine("Blender Foundation · $license", listOf(episode))
            return Movie(
                name = title, type = "动画短片", director = director, remarks = "1080p · $duration",
                sourceKey = KEY, sourceName = "Blender Open Movies", vodId = id,
                directLines = listOf(line)
            )
        }
    }

    // No network or poster prefetch when the sheet opens. Recheck files[].width,
    // height, hasAudio and the MP4 byte range before changing a selected rendition.
    val films = listOf(
        Film(
            "Glass Half", "Beorn Leonard", "3:13", 24, 41_836_933L,
            "64222c8a-c4c7-4b3b-9850-7fb2078edcf6",
            "https://video.blender.org/w/dnayqfMS4PAE9pSZ3kyVUb",
            STUDIO_CREDIT, "3.0", "https://studio.blender.org/projects/glass-half/pages/licensing/"
        ),
        Film(
            "WING IT!", "Rik Schutte", "3:58", 24, 226_484_097L,
            "bd0084a5-1d26-4816-ab5e-1bad9e2fb990",
            "https://video.blender.org/w/pkDDcE7HiLU3UTGmRV1nJG",
            STUDIO_CREDIT, "4.0", "https://studio.blender.org/projects/wing-it/pages/licensing/",
            fileId = "9178581e-4d24-4a67-adf2-a30eadfaf32f"
        ),
        Film(
            "Big Buck Bunny", "Sacha Goedegebure", "10:34", 60, 276_266_905L,
            "6402b77c-b61f-4a06-96ca-c8420a2becf4",
            "https://video.blender.org/w/dmhvQNzwBnrWy1iYzVv5g7",
            "© 2008 Blender Foundation / www.bigbuckbunny.org", "3.0", "https://peach.blender.org/about/"
        )
    )

    // Scope the no-history policy to this entry point, never a title or domain.
    fun owns(movie: Movie): Boolean = movie.sourceKey == KEY && films.any { film ->
        movie.vodId == film.id && movie.directLines?.singleOrNull()?.episodes?.singleOrNull()?.url == film.mediaUrl
    }
}

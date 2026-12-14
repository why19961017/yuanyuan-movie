package com.yuanyuan.movie.data

import okhttp3.HttpUrl

internal enum class CastAssetKind { PLAYLIST, SEGMENT, OTHER }
internal data class CastAsset(val url: HttpUrl, val kind: CastAssetKind)

internal data class CastPlaylist(
    val text: String,
    val segments: List<CastAsset>,
    val variant: CastAsset?,
    val static: Boolean
) {
    companion object {
        private const val STREAM = "#EXT-X-STREAM-INF:"
        private const val SMOOTH_BITRATE = 1_800_000L
        private const val DEFAULT_BITRATE = 2_500_000L
        private val attributes = Regex("""(?:^|,)([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
        private val videoCodecs = listOf("avc", "hvc", "hev", "dv", "vp", "av01", "mp4v")
        private val uriTags = setOf("#EXT-X-MEDIA", "#EXT-X-KEY", "#EXT-X-SESSION-KEY", "#EXT-X-MAP",
            "#EXT-X-RENDITION-REPORT", "#EXT-X-PRELOAD-HINT", "#EXT-X-SESSION-DATA")

        private data class Variant(val index: Int, val values: Map<String, String>) {
            val codecs = values["CODECS"].orEmpty().lowercase().split(',')
            val resolution = values["RESOLUTION"].orEmpty().split('x').mapNotNull { it.toIntOrNull() }
            val bandwidth = values["BANDWIDTH"]?.toLongOrNull()?.takeIf { it > 0 } ?: Long.MAX_VALUE
            val video = resolution.size == 2 || codecs.any { codec -> videoCodecs.any { codec.startsWith(it) } }
            val compatible = codecs.all {
                it.isEmpty() || it.startsWith("avc") || it.startsWith("mp4a")
            }
            fun fits(limit: Long) = bandwidth <= limit &&
                (resolution.size != 2 || (resolution.min() <= 720 && resolution.max() <= 1280))
        }

        /** 保留所选视频档位依赖的音轨、字幕和初始化信息。 */
        fun rewrite(raw: String, base: HttpUrl, path: (CastAsset) -> String,
                    cachedStreams: Set<HttpUrl>? = null, smooth: Boolean = false): CastPlaylist {
            val lines = raw.removePrefix("\uFEFF").lineSequence().map { it.trim() }.toList()
            require(lines.firstOrNull() == "#EXTM3U")
            require(lines.none {
                it.startsWith("#EXT-X-DEFINE:") || it.startsWith("#EXT-X-CONTENT-STEERING:") ||
                    it.startsWith("#EXT-X-PART:") || it.startsWith("#EXT-X-SKIP:")
            })
            val variants = lines.mapIndexedNotNull { i, line ->
                if (!line.startsWith(STREAM)) return@mapIndexedNotNull null
                require(lines.getOrNull(i + 1)?.let { it.isNotEmpty() && !it.startsWith('#') } == true)
                Variant(i, values(line.substringAfter(':')))
            }
            val available = if (cachedStreams == null) variants else variants.filter {
                base.resolve(lines[it.index + 1]) in cachedStreams
            }
            require(variants.isEmpty() || available.isNotEmpty())
            val video = available.filter { it.video }.ifEmpty {
                available.filter { it.values["CODECS"].isNullOrEmpty() }.ifEmpty { available }
            }
            val compatible = video.filter { it.compatible }.ifEmpty { video }
            val limit = if (smooth) SMOOTH_BITRATE else DEFAULT_BITRATE
            val chosen = if (cachedStreams != null) {
                video.maxWithOrNull(compareBy<Variant> { it.resolution.fold(1L) { size, dimension -> size * dimension } }
                    .thenBy { it.bandwidth })
            } else compatible.filter { it.fits(limit) }.maxByOrNull { it.bandwidth }
                ?: compatible.minByOrNull { it.bandwidth }
            val drop = variants.filter { it != chosen }.flatMap { listOf(it.index, it.index + 1) }.toSet()
            val segments = ArrayList<CastAsset>()
            var variant: CastAsset? = null
            val ranged = lines.any { it.startsWith("#EXT-X-BYTERANGE:") }
            fun asset(uri: String, kind: CastAssetKind): CastAsset =
                CastAsset(requireNotNull(base.resolve(uri)?.takeIf { it.noCredentials }), kind)
            val text = buildString(raw.length) {
                for ((i, line) in lines.withIndex()) {
                    if (i in drop || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) continue
                    if (line.isEmpty()) continue
                    if (!line.startsWith('#')) {
                        val entry = asset(line, if (chosen == null) CastAssetKind.SEGMENT else CastAssetKind.PLAYLIST)
                        if (chosen != null) variant = entry else if (!ranged) segments.add(entry)
                        appendLine(path(entry))
                        continue
                    }
                    if (line.startsWith("#EXT-X-MEDIA:") && chosen != null) {
                        val info = values(line.substringAfter(':'))
                        if (chosen.values[info["TYPE"]] != info["GROUP-ID"]) continue
                        if (cachedStreams != null && info["URI"]?.let { base.resolve(it) !in cachedStreams } == true) continue
                    }
                    val tag = line.substringBefore(':')
                    val args = line.substringAfter(':', "")
                    if (tag == "#EXT-X-KEY" || tag == "#EXT-X-SESSION-KEY") {
                        require(values(args)["KEYFORMAT"].let { it == null || it == "identity" })
                    }
                    if (tag !in uriTags) {
                        appendLine(line)
                        continue
                    }
                    val mapped = attributes.replace(args) { match ->
                        if (match.groupValues[1] != "URI") match.value else {
                            val uri = match.groupValues[2].removeSurrounding("\"")
                            val kind = if (tag == "#EXT-X-MEDIA" || tag == "#EXT-X-RENDITION-REPORT") {
                                CastAssetKind.PLAYLIST
                            } else CastAssetKind.OTHER
                            val separator = if (match.value.startsWith(',')) "," else ""
                            "${separator}URI=\"${path(asset(uri, kind))}\""
                        }
                    }
                    appendLine("$tag:$mapped")
                }
            }
            return CastPlaylist(text, segments, variant, lines.contains("#EXT-X-ENDLIST"))
        }

        private fun values(args: String): Map<String, String> =
            attributes.findAll(args).associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("\"") }
    }
}

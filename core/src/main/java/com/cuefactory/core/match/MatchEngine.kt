package com.cuefactory.core.match

import com.cuefactory.core.cue.CueLoader
import com.cuefactory.core.cue.SplitCueValidation
import com.cuefactory.core.model.AmbiguousMatch
import com.cuefactory.core.model.AudioSource
import com.cuefactory.core.model.CueOrigin
import com.cuefactory.core.model.CueParseResult
import com.cuefactory.core.model.CueSheet
import com.cuefactory.core.model.CueSource
import com.cuefactory.core.model.MatchReport
import com.cuefactory.core.model.MatchRule
import com.cuefactory.core.model.MatchedAlbum
import com.cuefactory.core.model.UnmatchedAudio
import java.io.File
import java.io.IOException

/** Matches external CUEs within their own directory, then uses embedded CUEs for remaining audio. */
class MatchEngine(
    private val cueLoader: CueLoader = CueLoader(),
    private val charsetName: String? = null,
) {
    fun match(
        audioSources: List<AudioSource>,
        externalCues: List<CueSource>,
        embeddedByAudioPath: Map<String, CueSource> = emptyMap(),
    ): MatchReport {
        val matched = mutableListOf<MatchedAlbum>()
        val ambiguous = mutableListOf<AmbiguousMatch>()
        val unmatched = mutableListOf<UnmatchedAudio>()
        val errors = mutableListOf<String>()
        val usedAudio = mutableSetOf<String>()
        val usedCue = mutableSetOf<String>()
        val audios = audioSources.distinctBy { it.path }
        val cuesByDir = externalCues.filter { it.origin == CueOrigin.External }.distinctBy { it.path }
            .groupBy { normalizeDir(parentOf(it.path)) }
        val parsedByDir = cuesByDir.mapValues { (_, cues) ->
            cues.mapNotNull { cue ->
                loadOrReport(cue, errors)?.let { sheet ->
                    if (canUseNameFallback(sheet)) ParsedCue(cue, sheet) else {
                        errors += "${cue.path}: FILE must refer to an audio filename in the same directory"
                        null
                    }
                }
            }
        }

        fun resolve(audios: List<AudioSource>, cues: List<ParsedCue>, rule: MatchRule, label: String) {
            if (audios.isEmpty() || cues.isEmpty()) return
            if (audios.size == 1 && cues.size == 1) {
                val a = audios.single()
                val c = cues.single()
                matched += MatchedAlbum(a, c.source, c.sheet, rule)
            } else {
                ambiguous += AmbiguousMatch(audios, cues.map { it.source }, label)
            }
            audios.forEach { usedAudio += it.path }
            cues.forEach { usedCue += it.source.path }
        }

        for ((dir, localAudio) in audios.groupBy { normalizeDir(it.parentDir) }) {
            val localCues = parsedByDir[dir].orEmpty()
            val byFileName = localAudio.groupBy { it.fileName.lowercase() }
            val byStem = localAudio.groupBy { basenameNoExt(it.fileName).lowercase() }
            // Reserve explicit local references before any weaker name-based heuristic.
            val byDirective = localCues.groupBy { localFileName(it.sheet.files.single().name)?.lowercase() }
            for ((fileName, candidates) in byFileName) {
                val hits = byDirective[fileName].orEmpty()
                val sameStem = candidates.size == 1 && hits.size == 1 &&
                    basenameNoExt(hits.single().source.displayName).equals(basenameNoExt(candidates.single().fileName), ignoreCase = true)
                resolve(candidates, hits, if (sameStem) MatchRule.Basename else MatchRule.CueFileDirective,
                    "Multiple audio/CUE candidates for FILE $fileName in $dir")
            }

            val byCueStem = localCues.filter { it.source.path !in usedCue }
                .groupBy { basenameNoExt(it.source.displayName).lowercase() }
            for ((stem, hits) in byCueStem) {
                resolve(byStem[stem].orEmpty().filter { it.path !in usedAudio }, hits, MatchRule.Basename,
                    "Multiple audio/CUE candidates for basename $stem in $dir")
            }

            // Do not create a new 'unique' pair by removing stronger matches or broken CUEs.
            val remainingAudio = localAudio.filter { it.path !in usedAudio }
            val remainingCues = localCues.filter { it.source.path !in usedCue }
            if (localAudio.size == 1 && cuesByDir[dir]?.size == 1) {
                resolve(remainingAudio, remainingCues, MatchRule.UniquePairInDirectory, "")
            } else if (remainingAudio.size > 1 || remainingCues.size > 1) {
                resolve(remainingAudio, remainingCues, MatchRule.UniquePairInDirectory,
                    "Ambiguous audio/CUE set in $dir")
            }
        }

        for (audio in audios) {
            if (audio.path in usedAudio) continue
            val embedded = embeddedByAudioPath[audio.path]?.takeUnless { it.origin == CueOrigin.External }
            val sheet = embedded?.let { loadOrReport(it, errors) }
            if (embedded != null && sheet != null) {
                matched += MatchedAlbum(audio, embedded, sheet, MatchRule.EmbeddedCue)
            } else {
                val reason = if (embedded == null) "No matching local or embedded CUE" else "Embedded CUE is unusable"
                unmatched += UnmatchedAudio(audio, reason)
            }
        }
        return MatchReport(matched, ambiguous, unmatched, errors)
    }

    /** Manual confirmation does not bypass single-source validation. */
    fun confirm(audio: AudioSource, cue: CueSource, sheet: CueSheet? = null): MatchedAlbum? = catchingInputFailure {
        val resolved = sheet ?: loadSheet(cue)
        SplitCueValidation.tracks(resolved)
        MatchedAlbum(audio, cue, resolved, MatchRule.UserConfirmed)
    }

    /** Charset overrides apply only to external bytes, never to already decoded embedded text. */
    fun reparseWithCharset(album: MatchedAlbum, charsetName: String?): MatchedAlbum? = catchingInputFailure {
        val cue = if (album.cue.origin == CueOrigin.External) album.cue.copy(charsetName = charsetName) else album.cue
        album.copy(cue = cue, sheet = loadSheet(cue, charsetName))
    }

    private fun loadOrReport(cue: CueSource, errors: MutableList<String>): CueSheet? =
        catchingInputFailure(onError = { errors += "${cue.path}: ${it.message ?: it.javaClass.simpleName}" }) { loadSheet(cue) }

    private fun loadSheet(cue: CueSource, defaultCharset: String? = charsetName): CueSheet {
        val result = if (cue.origin == CueOrigin.External) {
            val file = File(cue.path)
            require(file.isFile) { "External CUE is not a readable file" }
            cueLoader.load(file.readBytes(), charsetName = cue.charsetName ?: defaultCharset).parse
        } else {
            val text = requireNotNull(cue.preloadedText) { "Embedded CUE text is unavailable" }
            cueLoader.loadDecodedText(text, cue.charsetName ?: "UTF-8")
        }
        val sheet = when (result) {
            is CueParseResult.Success -> result.sheet
            is CueParseResult.Failure -> {
                val line = result.lineNumber?.let { "Line $it: " }.orEmpty()
                throw IllegalArgumentException(line + result.message)
            }
        }
        SplitCueValidation.tracks(sheet)
        return sheet
    }

    private inline fun <T> catchingInputFailure(onError: (Exception) -> Unit = {}, block: () -> T): T? =
        try {
            block()
        } catch (e: IOException) {
            onError(e)
            null
        } catch (e: IllegalArgumentException) {
            onError(e)
            null
        } catch (e: SecurityException) {
            onError(e)
            null
        }

    private data class ParsedCue(val source: CueSource, val sheet: CueSheet)

    companion object {
        fun basenameNoExt(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
            .let { base -> base.lastIndexOf('.').takeIf { it > 0 }?.let { base.substring(0, it) } ?: base }

        fun fileDirectiveMatches(sheet: CueSheet, audioFileName: String): Boolean =
            sheet.files.singleOrNull()?.name?.let(::localFileName)?.equals(audioFileName, ignoreCase = true) == true

        fun sameParent(a: String, b: String): Boolean = normalizeDir(a) == normalizeDir(b)

        fun parentOf(path: String): String = File(path).parent.orEmpty()

        fun normalizeDir(dir: String): String = File(dir.ifEmpty { "." }).absoluteFile.normalize().path

        private fun canUseNameFallback(sheet: CueSheet): Boolean = sheet.files.single().name.let {
            it.isEmpty() || localFileName(it) != null
        }

        private fun localFileName(reference: String): String? {
            var name = reference.replace('\\', '/')
            while (name.startsWith("./")) name = name.removePrefix("./")
            return name.takeUnless { it.isBlank() || it == "." || it == ".." || '/' in it || ':' in it }
        }
    }
}
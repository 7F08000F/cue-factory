package com.cuefactory.app

import com.cuefactory.core.model.AmbiguousMatch
import com.cuefactory.core.model.JobState
import com.cuefactory.core.model.MatchedAlbum
import com.cuefactory.core.model.SplitJob
import com.cuefactory.core.model.UnmatchedAudio
import com.cuefactory.core.scan.DirectoryScanner
import com.cuefactory.core.settings.AppSettings

/** The ViewModel owns one business state; screens only subscribe to their projection. */
internal data class UiState(
    val settings: AppSettings = AppSettings(),
    val scanPathInput: String = "",
    val scanning: Boolean = false,
    val preparingJobs: Boolean = false,
    val scanProgress: DirectoryScanner.Progress? = null,
    val scanErrors: List<String> = emptyList(),
    val matched: List<MatchedAlbum> = emptyList(),
    val ambiguous: List<AmbiguousMatch> = emptyList(),
    val unmatched: List<UnmatchedAudio> = emptyList(),
    val selectedMatchedPaths: Set<String> = emptySet(),
    val jobs: List<SplitJob> = emptyList(),
    val statusMessage: String? = null,
    val activeTab: Int = 0,
    val hasAllFilesAccess: Boolean = false,
)

data class ShellUiState(val activeTab: Int, val activeJobs: Int, val statusMessage: String?)

data class ScanUiState(
    val scanPathInput: String,
    val scanning: Boolean,
    val preparingJobs: Boolean,
    val scanProgress: DirectoryScanner.Progress?,
    val scanErrors: List<String>,
    val matched: List<MatchedAlbum>,
    val ambiguous: List<AmbiguousMatch>,
    val unmatched: List<UnmatchedAudio>,
    val selectedMatchedPaths: Set<String>,
    val cueCharset: String?,
    val hasAllFilesAccess: Boolean,
)

data class SettingsUiState(val settings: AppSettings, val hasAllFilesAccess: Boolean)

internal fun UiState.toShellUiState() = ShellUiState(
    activeTab,
    jobs.count { it.state == JobState.Running || it.state == JobState.Pending || it.state == JobState.Cancelling },
    statusMessage,
)

internal fun UiState.toScanUiState() = ScanUiState(
    scanPathInput, scanning, preparingJobs, scanProgress, scanErrors, matched, ambiguous, unmatched,
    selectedMatchedPaths, settings.cueCharset, hasAllFilesAccess,
)

internal fun UiState.toSettingsUiState() = SettingsUiState(settings, hasAllFilesAccess)

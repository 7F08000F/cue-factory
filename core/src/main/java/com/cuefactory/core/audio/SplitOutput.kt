package com.cuefactory.core.audio

import com.cuefactory.core.model.FileConflictPolicy
import com.cuefactory.core.model.SplitError
import com.cuefactory.core.model.SplitOutcome
import com.cuefactory.core.output.OutputFileTransaction
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/** Common publish boundary for all three split methods. Never exposes a partial as final output. */
internal object SplitOutput {
    fun write(
        source: File,
        output: File,
        policy: FileConflictPolicy,
        cancelled: () -> Boolean,
        trackIndex: Int,
        trackNumber: Int,
        encode: (File) -> SplitOutcome,
    ): SplitOutcome = try {
        OutputFileTransaction.open(source, output, policy, cancelled).use { transaction ->
            if (transaction.skipped) {
                SplitOutcome.Skipped(trackIndex, trackNumber, transaction.target.absolutePath)
            } else {
                when (val outcome = encode(checkNotNull(transaction.temporary))) {
                    is SplitOutcome.Success -> {
                        val published = transaction.commit()
                        if (published == null) SplitOutcome.Skipped(trackIndex, trackNumber, transaction.target.absolutePath)
                        else outcome.copy(outputPath = published.absolutePath)
                    }
                    else -> outcome
                }
            }
        }
    } catch (e: Exception) {
        failure(trackIndex, trackNumber, e)
    }

    fun failure(trackIndex: Int, trackNumber: Int, error: Exception): SplitOutcome.Failure =
        SplitOutcome.Failure(
            trackIndex,
            trackNumber,
            when {
                error is CancellationException || error is InterruptedException || Thread.currentThread().isInterrupted -> SplitError.Cancelled
                error is IOException -> SplitError.IoError
                else -> SplitError.EncoderError
            },
            error.message ?: error.toString(),
        )
}
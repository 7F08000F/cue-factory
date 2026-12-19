package com.cuefactory.core.output

import com.cuefactory.core.model.FileConflictPolicy
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * One destination lease shared by all splitter instances in this process.
 * Write and validate [temporary] before [commit]; close only removes our own temporary file.
 * Nothing deletes the previous destination, including on failed overwrites.
 *
 * Non-overwrite moves use the provider's no-replace contract under the lease. Overwrites require
 * a same-directory atomic rename; unsupported providers fail closed (never copy over a good file).
 * Other applications do not participate in the lease and should not edit a destination mid-write.
 */
internal class OutputFileTransaction private constructor(
    private val requested: File,
    private val source: File,
    private val policy: FileConflictPolicy,
    private val cancelled: () -> Boolean,
    private val key: String,
    private val entry: Lease,
) : Closeable {
    var target: File = requested
        private set
    var temporary: File? = null
        private set
    var skipped: Boolean = false
        private set
    private var closed = false

    private fun prepare() {
        checkCancelled()
        ensureNotSource(target)
        val parent = target.parentFile ?: throw IOException("Output has no parent: $target")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create output directory: $parent")
        }
        when (policy) {
            FileConflictPolicy.Skip -> if (exists(target)) {
                requireRegularDestination(target)
                skipped = true
                return
            }
            FileConflictPolicy.Suffix -> target = availableSuffix()
            FileConflictPolicy.Overwrite -> if (exists(target)) requireRegularDestination(target)
        }
        ensureNotSource(target)
        temporary = File.createTempFile(".cuefactory-", ".partial.flac", parent)
    }

    /** Returns null for a skipped destination (including a file that appeared during encoding). */
    fun commit(): File? = synchronized(publicationLock) { commitLocked() }

    private fun commitLocked(): File? {
        check(!closed) { "Transaction is closed" }
        checkCancelled()
        if (skipped) return null
        val staged = temporary ?: throw IOException("Missing staged output")
        if (!staged.isFile || staged.length() == 0L) throw IOException("Empty staged output")
        ensureNotSource(target)
        if (policy == FileConflictPolicy.Overwrite) {
            if (exists(target)) requireRegularDestination(target)
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            while (true) {
                checkCancelled()
                ensureNotSource(target)
                try {
                    // No REPLACE_EXISTING: never fall back to a destructive copy.
                    Files.move(staged.toPath(), target.toPath())
                    break
                } catch (e: java.nio.file.FileAlreadyExistsException) {
                    if (policy == FileConflictPolicy.Skip) {
                        requireRegularDestination(target)
                        skipped = true
                        return null
                    }
                    target = availableSuffix()
                }
            }
        }
        temporary = null
        return target
    }

    private fun availableSuffix(): File {
        var candidate = requested
        var number = 1
        while (exists(candidate)) {
            checkCancelled()
            candidate = File(requested.parentFile, "${requested.nameWithoutExtension} ($number)" +
                requested.extension.let { if (it.isEmpty()) "" else ".$it" })
            number++
        }
        return candidate
    }

    private fun ensureNotSource(file: File) {
        if (file.canonicalFile == source.canonicalFile ||
            (file.exists() && Files.isSameFile(file.toPath(), source.toPath()))
        ) throw IOException("Refusing to write over source audio: $file")
    }

    private fun requireRegularDestination(file: File) {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile) {
            throw IOException("Destination is not a regular file: $file")
        }
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException("cancelled")
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            temporary?.delete()
        } finally {
            entry.lock.unlock()
            synchronized(leases) {
                entry.users--
                if (entry.users == 0) leases.remove(key)
            }
        }
    }

    private class Lease(val lock: ReentrantLock = ReentrantLock(), var users: Int = 0)

    companion object {
        private val leases = mutableMapOf<String, Lease>()
        private val publicationLock = Any()
        private fun exists(file: File) = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

        fun open(
            source: File,
            requested: File,
            policy: FileConflictPolicy,
            cancelled: () -> Boolean = { false },
        ): OutputFileTransaction {
            // Canonical keys also serialize requests via different spellings/symlinked parents.
            val key = requested.canonicalPath
            val entry = synchronized(leases) { leases.getOrPut(key) { Lease() }.also { it.users++ } }
            var acquired = false
            try {
                while (!acquired) {
                    if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException("cancelled")
                    acquired = entry.lock.tryLock(100, TimeUnit.MILLISECONDS)
                }
                val transaction = OutputFileTransaction(requested.absoluteFile, source, policy, cancelled, key, entry)
                try {
                    transaction.prepare()
                    return transaction
                } catch (e: Exception) {
                    transaction.temporary?.delete()
                    throw e
                }
            } catch (e: Exception) {
                if (acquired) entry.lock.unlock()
                synchronized(leases) {
                    entry.users--
                    if (entry.users == 0) leases.remove(key)
                }
                if (e is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException("cancelled while waiting for destination")
                }
                throw e
            }
        }
    }
}

package com.github.devapro.pttdroid.server.domain

/** Non-blocking, bounded observation of an authorized talk burst. No storage I/O under relay locks. */
interface ArchiveCapture {
    fun frame(payload: ByteArray)
    fun joined(session: PttSession)
    fun left(session: PttSession)
    fun finish(reason: String)
}

package dev.hansholz.beamover.files

import android.content.Context
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.net.stream.FileSink
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap

class DownloadsSink(private val context: Context) : FileSink {
    private val committed = ConcurrentSkipListMap<Int, Pair<FileMeta, String>>()

    /** In the order of the transfer, under the names they got in Downloads. */
    val saved: List<Pair<FileMeta, String>> get() = committed.values.toList()

    private val used = ConcurrentHashMap.newKeySet<String>()
    private val existing by lazy { Downloads.namesInBeamOverFolder(context) }

    /** With many files one look at the folder is cheaper than a question per file. */
    private fun isTaken(name: String): Boolean = name.lowercase() in used ||
        ((if (used.size >= ASK_EACH) existing else null)?.contains(name.lowercase()) ?: Downloads.isTaken(context, name))

    override fun begin(meta: FileMeta, index: Int): FileSink.Target {
        val download = Downloads.create(context, meta.name, meta.mime, taken = ::isTaken)
        used += download.name.lowercase()
        val output = try {
            Downloads.open(context, download.uri, meta.size)
        } catch (e: Throwable) {
            Downloads.delete(context, download)
            throw e
        }
        return object : FileSink.Target {
            override val output = output

            override fun commit(): String {
                val name = Downloads.publish(context, download)
                committed[index] = meta.copy(name = name) to download.uri.toString()
                return download.uri.toString()
            }

            override fun discard() = Downloads.delete(context, download)
        }
    }

    private companion object {
        const val ASK_EACH = 8
    }
}

package dev.hansholz.beamover.localsend

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure

/**
 * A map in the order of [items] that finds its keys by binary search. The sender of an offer chooses the ids of its
 * files: with ids of equal hash codes, a hash map would keep Kotlin/Native busy for minutes.
 */
internal class IdMap<V>(items: List<Pair<String, V>>) : AbstractMap<String, V>() {
    private class Item<V>(override val key: String, override val value: V) : Map.Entry<String, V>

    private val ordered = items.map { (id, value) -> Item(id, value) }
    private val sorted = ordered.sortedBy { it.key }

    init {
        require((1..sorted.lastIndex).none { sorted[it - 1].key == sorted[it].key }) { "an id twice" }
    }

    override val entries: Set<Map.Entry<String, V>> = object : AbstractSet<Map.Entry<String, V>>() {
        override val size get() = ordered.size
        override fun iterator() = ordered.iterator()
    }

    override fun get(key: String): V? = sorted.binarySearchBy(key) { it.key }.let { if (it < 0) null else sorted[it].value }

    override fun containsKey(key: String): Boolean = get(key) != null
}

internal object OfferedFilesSerializer : KSerializer<Map<String, FileDto>> {
    private val map = MapSerializer(String.serializer(), FileDto.serializer())
    override val descriptor: SerialDescriptor = map.descriptor

    override fun serialize(encoder: Encoder, value: Map<String, FileDto>) = map.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): Map<String, FileDto> = decoder.decodeStructure(descriptor) {
        val files = ArrayList<Pair<String, FileDto>>()
        while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            val id = decodeStringElement(descriptor, index)
            files += id to decodeSerializableElement(descriptor, decodeElementIndex(descriptor), FileDto.serializer())
        }
        IdMap(files)
    }
}

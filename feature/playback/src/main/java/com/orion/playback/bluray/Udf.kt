package com.orion.playback.bluray

import com.orion.network.MediaPath
import com.orion.network.MediaReader
import java.io.IOException
import java.util.Locale

/** A byte range of the image file. */
data class Extent(val offset: Long, val length: Long)

/** [embedded] holds the content of small files stored inside their entry. */
class UdfFile(val size: Long, val extents: List<Extent>, val embedded: ByteArray? = null)

class UdfException(message: String) : IOException(message)

/**
 * Read-only index of a UDF 1.02–2.60 image (Blu-ray discs use 2.50 with a metadata partition).
 * It lists files and their extents; it does not decrypt anything. Encrypted discs stay unplayable.
 */
class UdfImage private constructor(private val files: Map<String, UdfFile>, private val folders: Map<String, List<String>>) {

    fun file(path: MediaPath): UdfFile? = files[key(path)]

    fun list(folder: MediaPath): List<String> = folders[key(folder)].orEmpty()

    fun exists(path: MediaPath): Boolean = key(path) in files || key(path) in folders

    /** Positional reader over one file of the image, built on a reader of the whole image. */
    fun open(path: MediaPath, image: MediaReader): MediaReader {
        val file = file(path) ?: throw UdfException("Not found in image: $path")
        return ExtentReader(image, file)
    }

    private class ExtentReader(private val image: MediaReader, private val file: UdfFile) : MediaReader {
        private val starts = LongArray(file.extents.size).also { array ->
            var total = 0L
            file.extents.forEachIndexed { index, extent -> array[index] = total; total += extent.length }
        }
        override val length: Long = file.size

        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= file.size) return -1
            file.embedded?.let { bytes ->
                val count = minOf(length.toLong(), bytes.size - position).toInt()
                if (count <= 0) return -1
                System.arraycopy(bytes, position.toInt(), buffer, offset, count)
                return count
            }
            val index = starts.binarySearch(position).let { if (it >= 0) it else -it - 2 }
            if (index < 0) return -1
            val extent = file.extents[index]
            val within = position - starts[index]
            if (within >= extent.length) return -1
            val count = minOf(length.toLong(), extent.length - within, file.size - position).toInt()
            return image.read(extent.offset + within, buffer, offset, count)
        }

        override fun close() = image.close()
    }

    companion object {
        private const val SECTOR = 2048
        private const val MAX_ENTRIES = 50_000

        private fun key(path: MediaPath) = path.segments.joinToString("/") { it.uppercase(Locale.ROOT) }

        fun read(image: MediaReader): UdfImage = Parser(image).parse()
    }

    private class PartitionMap(val type: Int, val partitionNumber: Int, val metadataFile: Long = -1)

    private class Parser(private val image: MediaReader) {
        private val partitions = mutableMapOf<Int, Long>()
        private val maps = mutableListOf<PartitionMap>()
        private var metadataExtents: List<Extent>? = null
        private val files = mutableMapOf<String, UdfFile>()
        private val folders = mutableMapOf<String, MutableList<String>>()
        private var entries = 0

        fun parse(): UdfImage {
            val anchor = sector(256L)
            if (tag(anchor) != 2) throw UdfException("No UDF anchor")
            val vdsLength = int(anchor, 16)
            val vdsStart = int(anchor, 20)
            var fsd: Triple<Long, Int, Int>? = null
            var blockSize = SECTOR
            for (index in 0 until minOf(vdsLength / SECTOR, 64)) {
                val descriptor = sector(vdsStart + index.toLong())
                when (tag(descriptor)) {
                    5 -> partitions[short(descriptor, 22)] = int(descriptor, 188).toLong() and 0xffffffffL
                    6 -> {
                        blockSize = int(descriptor, 212)
                        fsd = Triple(int(descriptor, 252).toLong() and 0xffffffffL, short(descriptor, 256), int(descriptor, 248))
                        val count = int(descriptor, 268)
                        var position = 440
                        repeat(minOf(count, 8)) {
                            val type = descriptor[position].toInt() and 0xff
                            val length = descriptor[position + 1].toInt() and 0xff
                            if (length == 0) throw UdfException("Bad partition map")
                            when (type) {
                                1 -> maps += PartitionMap(1, short(descriptor, position + 4))
                                2 -> {
                                    val identifier = String(descriptor, position + 5, 23, Charsets.ISO_8859_1).trimEnd('\u0000', ' ')
                                    maps += if (identifier.startsWith("*UDF Metadata Partition")) {
                                        PartitionMap(2, short(descriptor, position + 38),
                                            int(descriptor, position + 40).toLong() and 0xffffffffL)
                                    } else {
                                        // Sparable and virtual partitions are mapped as plain partitions; disc images
                                        // of pressed Blu-ray discs do not use them.
                                        PartitionMap(1, short(descriptor, position + 38))
                                    }
                                }
                                else -> throw UdfException("Unknown partition map")
                            }
                            position += length
                        }
                    }
                    8 -> break
                }
            }
            if (blockSize != SECTOR) throw UdfException("Unsupported block size")
            val fileSet = fsd ?: throw UdfException("No logical volume")
            maps.indexOfFirst { it.type == 2 }.takeIf { it >= 0 }?.let { index ->
                val map = maps[index]
                val base = partitionStart(map.partitionNumber)
                val entry = sector(base + map.metadataFile)
                metadataExtents = allocation(entry, physicalRef = maps.indexOfFirst { it.type == 1 && it.partitionNumber == map.partitionNumber }).extents
            }
            val fsdSector = sector(resolve(fileSet.second, fileSet.first))
            if (tag(fsdSector) != 256) throw UdfException("No file set descriptor")
            val rootBlock = int(fsdSector, 404).toLong() and 0xffffffffL
            val rootRef = short(fsdSector, 408)
            walk(rootRef, rootBlock, emptyList(), 0)
            return UdfImage(files, folders)
        }

        private fun walk(partition: Int, block: Long, path: List<String>, depth: Int) {
            if (depth > 16) throw UdfException("Directory tree too deep")
            val entry = sector(resolve(partition, block))
            val own = allocation(entry, partition)
            val directoryKey = path.joinToString("/") { it.uppercase(Locale.ROOT) }
            val children = folders.getOrPut(directoryKey) { mutableListOf() }
            val data = own.embedded ?: readExtents(own.extents, own.size)
            var position = 0
            while (position + 38 <= data.size) {
                if (tag(data, position) != 257) break
                val characteristics = data[position + 18].toInt() and 0xff
                val nameLength = data[position + 19].toInt() and 0xff
                val childBlock = int(data, position + 24).toLong() and 0xffffffffL
                val childRef = short(data, position + 28)
                val implementationLength = short(data, position + 36)
                val nameStart = position + 38 + implementationLength
                val total = (38 + implementationLength + nameLength + 3) and 3.inv()
                val parent = characteristics and 0x08 != 0
                val deleted = characteristics and 0x04 != 0
                if (!parent && !deleted && nameLength > 0 && nameStart + nameLength <= data.size) {
                    if (++entries > MAX_ENTRIES) throw UdfException("Too many entries")
                    val name = decodeName(data, nameStart, nameLength)
                    if (MediaPath.validSegment(name)) {
                        children += name
                        val childPath = path + name
                        if (characteristics and 0x02 != 0) {
                            walk(childRef, childBlock, childPath, depth + 1)
                        } else {
                            val childEntry = sector(resolve(childRef, childBlock))
                            val child = allocation(childEntry, childRef)
                            files[childPath.joinToString("/") { it.uppercase(Locale.ROOT) }] = UdfFile(child.size, child.extents, child.embedded)
                        }
                    }
                }
                position += total
            }
        }

        /** Returns the information length and the byte extents of a (extended) file entry. */
        private fun allocation(entry: ByteArray, physicalRef: Int): Allocation {
            val type = tag(entry)
            val (eaOffset, adOffset, start) = when (type) {
                261 -> Triple(168, 172, 176)
                266 -> Triple(208, 212, 216)
                else -> throw UdfException("Expected file entry, found tag $type")
            }
            val size = long(entry, 56)
            val adType = short(entry, 34) and 7
            val eaLength = int(entry, eaOffset)
            val adLength = int(entry, adOffset)
            val first = start + eaLength
            if (eaLength < 0 || adLength < 0 || first + adLength > entry.size) throw UdfException("Bad allocation")
            if (adType == 3) return Allocation(size, emptyList(), entry.copyOfRange(first, first + adLength))
            val extents = mutableListOf<Extent>()
            var descriptors = entry
            var position = first
            var end = first + adLength
            var guard = 0
            while (position < end && guard++ < 4096) {
                val rawLength = int(descriptors, position)
                val extentType = (rawLength ushr 30) and 3
                val length = (rawLength and 0x3fffffff).toLong()
                if (length == 0L) break
                val block = int(descriptors, position + 4).toLong() and 0xffffffffL
                val reference = if (adType == 1) short(descriptors, position + 8) else physicalRef
                position += if (adType == 1) 16 else 8
                when (extentType) {
                    0 -> extents += map(reference, block, length)
                    1, 2 -> extents += Extent(-1, length)
                    3 -> {
                        descriptors = sector(resolve(reference, block))
                        if (tag(descriptors) != 258) throw UdfException("Bad allocation continuation")
                        val lengthOfDescriptors = int(descriptors, 20)
                        position = 24
                        end = 24 + minOf(lengthOfDescriptors, SECTOR - 24)
                    }
                }
            }
            if (adType != 0 && adType != 1) throw UdfException("Unsupported allocation type")
            if (extents.any { it.offset < 0 }) throw UdfException("Sparse files are not supported")
            return Allocation(size, merge(extents))
        }

        private class Allocation(val size: Long, val extents: List<Extent>, val embedded: ByteArray? = null)

        private fun readExtents(extents: List<Extent>, size: Long): ByteArray {
            if (size > 16L * 1024 * 1024) throw UdfException("Directory too large")
            val data = ByteArray(size.toInt())
            var filled = 0
            for (extent in extents) {
                val count = minOf(extent.length, (size - filled)).toInt()
                readFully(extent.offset, data, filled, count)
                filled += count
                if (filled >= size) break
            }
            return data
        }

        private fun map(reference: Int, block: Long, length: Long): List<Extent> {
            val map = maps.getOrNull(reference) ?: throw UdfException("Bad partition reference")
            if (map.type == 1) return listOf(Extent((partitionStart(map.partitionNumber) + block) * SECTOR, length))
            val result = mutableListOf<Extent>()
            var logical = block * SECTOR
            var remaining = length
            while (remaining > 0) {
                val physical = metadataOffset(map, logical)
                val available = metadataAvailable(logical)
                val count = minOf(remaining, available)
                result += Extent(physical, count)
                logical += count
                remaining -= count
            }
            return result
        }

        private fun resolve(reference: Int, block: Long): Long = map(reference, block, SECTOR.toLong()).first().offset / SECTOR

        private fun metadataOffset(map: PartitionMap, logicalOffset: Long): Long {
            var start = 0L
            for (extent in metadataExtents ?: throw UdfException("No metadata file")) {
                if (logicalOffset < start + extent.length) return extent.offset + (logicalOffset - start)
                start += extent.length
            }
            throw UdfException("Metadata block out of range")
        }

        private fun metadataAvailable(logicalOffset: Long): Long {
            var start = 0L
            for (extent in metadataExtents.orEmpty()) {
                if (logicalOffset < start + extent.length) return start + extent.length - logicalOffset
                start += extent.length
            }
            throw UdfException("Metadata block out of range")
        }

        private fun partitionStart(number: Int) = partitions[number] ?: throw UdfException("Unknown partition $number")

        private fun merge(extents: List<Extent>): List<Extent> {
            val result = mutableListOf<Extent>()
            for (extent in extents) {
                val last = result.lastOrNull()
                if (last != null && last.offset + last.length == extent.offset) result[result.lastIndex] = Extent(last.offset, last.length + extent.length)
                else result += extent
            }
            return result
        }

        private fun sector(index: Long): ByteArray = ByteArray(SECTOR).also { readFully(index * SECTOR, it, 0, SECTOR) }

        private fun readFully(position: Long, buffer: ByteArray, offset: Int, length: Int) {
            var done = 0
            while (done < length) {
                val count = image.read(position + done, buffer, offset + done, length - done)
                if (count < 0) throw UdfException("Unexpected end of image")
                done += count
            }
        }

        private fun decodeName(data: ByteArray, start: Int, length: Int): String = when (data[start].toInt() and 0xff) {
            8 -> String(data, start + 1, length - 1, Charsets.ISO_8859_1)
            16 -> String(data, start + 1, (length - 1) and 1.inv(), Charsets.UTF_16BE)
            else -> ""
        }

        private fun tag(data: ByteArray, offset: Int = 0) = short(data, offset)
        private fun short(data: ByteArray, offset: Int) = (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)
        private fun int(data: ByteArray, offset: Int) = short(data, offset) or (short(data, offset + 2) shl 16)
        private fun long(data: ByteArray, offset: Int) = (int(data, offset).toLong() and 0xffffffffL) or (int(data, offset + 4).toLong() shl 32)
    }
}

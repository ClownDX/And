package com.autopatcher.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object BinaryXmlEditor {
    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_XML = 0x0003
    private const val CHUNK_RESOURCE_MAP = 0x0180
    private const val CHUNK_START_TAG = 0x0102
    private const val CHUNK_END_TAG = 0x0103
    private const val ATTR_NAME_RES_ID = 0x01010003
    private const val ATTR_VALUE_RES_ID = 0x01010024
    private const val ATTR_RESOURCE_ID = 0x01010025

    fun patchManifest(
        manifestBytes: ByteArray,
        automotiveDescResId: Int,
        oldPackageName: String,
        cloneApp: Boolean
    ): ByteArray {
        val buf = ByteBuffer.wrap(manifestBytes).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.short.toInt() and 0xFFFF
        val fileHeaderSize = buf.short.toInt() and 0xFFFF
        val fileSize = buf.int

        if (fileType != CHUNK_XML) return manifestBytes

        // Parse String Pool
        val spPos = buf.position()
        val spType = buf.short.toInt() and 0xFFFF
        val spHeaderSize = buf.short.toInt() and 0xFFFF
        val spChunkSize = buf.int
        val stringCount = buf.int
        val styleCount = buf.int
        val flags = buf.int
        val stringsStart = buf.int
        val stylesStart = buf.int

        val isUtf8 = (flags and (1 shl 8)) != 0
        val stringOffsets = IntArray(stringCount) { buf.int }
        val strings = ArrayList<String>(stringCount)

        val dataStart = spPos + stringsStart
        for (i in 0 until stringCount) {
            buf.position(dataStart + stringOffsets[i])
            strings.add(readString(buf, isUtf8))
        }

        // If Clone Mode is enabled, append ".aa" to package name & provider authorities
        if (cloneApp) {
            val newPackageName = "$oldPackageName.aa"
            for (i in strings.indices) {
                if (strings[i] == oldPackageName) {
                    strings[i] = newPackageName
                } else if (strings[i].startsWith("$oldPackageName.")) {
                    strings[i] = strings[i].replaceFirst(oldPackageName, newPackageName)
                }
            }
        }

        // Parse Resource Map
        buf.position(spPos + spChunkSize)
        val rmPos = buf.position()
        val rmType = buf.short.toInt() and 0xFFFF
        val rmHeaderSize = buf.short.toInt() and 0xFFFF
        val rmChunkSize = buf.int
        val resIdCount = (rmChunkSize - rmHeaderSize) / 4
        val resIds = ArrayList<Int>(resIdCount)
        for (i in 0 until resIdCount) {
            resIds.add(buf.int)
        }

        // Remaining XML body
        val bodyStart = rmPos + rmChunkSize
        val bodyBytes = ByteArray(fileSize - bodyStart)
        buf.position(bodyStart)
        buf.get(bodyBytes)

        fun ensureString(str: String, resId: Int? = null): Int {
            val existing = strings.indexOf(str)
            if (existing != -1) return existing
            strings.add(str)
            if (resId != null) {
                while (resIds.size < strings.size - 1) resIds.add(0)
                resIds.add(resId)
            }
            return strings.size - 1
        }

        val nsAndroidIdx = ensureString("http://schemas.android.com/apk/res/android")
        val nameAttrIdx = ensureString("name", ATTR_NAME_RES_ID)
        val valueAttrIdx = ensureString("value", ATTR_VALUE_RES_ID)
        val resourceAttrIdx = ensureString("resource", ATTR_RESOURCE_ID)
        val metaDataTagIdx = ensureString("meta-data")
        val carAppMetaIdx = ensureString("com.google.android.gms.car.application")
        val distrOptMetaIdx = ensureString("com.google.android.gms.car.application.DistractionOptimized")

        val injectedChunks = ByteArrayOutputStream()
        injectedChunks.write(buildMetaDataStartTag(nsAndroidIdx, metaDataTagIdx, nameAttrIdx, carAppMetaIdx, resourceAttrIdx, 0x01, automotiveDescResId))
        injectedChunks.write(buildEndTag(metaDataTagIdx))
        injectedChunks.write(buildMetaDataStartTag(nsAndroidIdx, metaDataTagIdx, nameAttrIdx, distrOptMetaIdx, valueAttrIdx, 0x12, -1))
        injectedChunks.write(buildEndTag(metaDataTagIdx))

        val modifiedBody = injectBeforeApplicationEnd(bodyBytes, strings, injectedChunks.toByteArray())

        val newStringPool = buildStringPool(strings, isUtf8)
        val newResMap = buildResourceMap(resIds)

        val totalSize = fileHeaderSize + newStringPool.size + newResMap.size + modifiedBody.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(CHUNK_XML.toShort())
        out.putShort(fileHeaderSize.toShort())
        out.putInt(totalSize)
        out.put(newStringPool)
        out.put(newResMap)
        out.put(modifiedBody)

        return out.array()
    }

    private fun readString(buf: ByteBuffer, isUtf8: Boolean): String {
        return if (isUtf8) {
            var u16len = buf.get().toInt() and 0xFF
            if ((u16len and 0x80) != 0) u16len = ((u16len and 0x7F) shl 8) or (buf.get().toInt() and 0xFF)
            var u8len = buf.get().toInt() and 0xFF
            if ((u8len and 0x80) != 0) u8len = ((u8len and 0x7F) shl 8) or (buf.get().toInt() and 0xFF)
            val bytes = ByteArray(u8len)
            buf.get(bytes)
            String(bytes, Charsets.UTF_8)
        } else {
            var u16len = buf.short.toInt() and 0xFFFF
            if ((u16len and 0x8000) != 0) u16len = ((u16len and 0x7FFF) shl 16) or (buf.short.toInt() and 0xFFFF)
            val bytes = ByteArray(u16len * 2)
            buf.get(bytes)
            String(bytes, Charsets.UTF_16LE)
        }
    }

    private fun buildStringPool(strings: List<String>, isUtf8: Boolean): ByteArray {
        val strData = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for (i in strings.indices) {
            offsets[i] = strData.size()
            val s = strings[i]
            if (isUtf8) {
                val utf8 = s.toByteArray(Charsets.UTF_8)
                writeLen8(strData, s.length)
                writeLen8(strData, utf8.size)
                strData.write(utf8)
                strData.write(0)
            } else {
                val utf16 = s.toByteArray(Charsets.UTF_16LE)
                writeLen16(strData, s.length)
                strData.write(utf16)
                strData.write(0)
                strData.write(0)
            }
        }
        while (strData.size() % 4 != 0) strData.write(0)

        val headerSize = 28
        val stringsStart = headerSize + offsets.size * 4
        val chunkSize = stringsStart + strData.size()
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(CHUNK_STRING_POOL.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(chunkSize)
        buf.putInt(strings.size)
        buf.putInt(0)
        buf.putInt(if (isUtf8) (1 shl 8) else 0)
        buf.putInt(stringsStart)
        buf.putInt(0)
        for (off in offsets) buf.putInt(off)
        buf.put(strData.toByteArray())
        return buf.array()
    }

    private fun writeLen8(out: ByteArrayOutputStream, len: Int) {
        if (len >= 0x80) {
            out.write(((len shr 8) and 0x7F) or 0x80)
            out.write(len and 0xFF)
        } else {
            out.write(len)
        }
    }

    private fun writeLen16(out: ByteArrayOutputStream, len: Int) {
        if (len >= 0x8000) {
            val high = ((len shr 16) and 0x7FFF) or 0x8000
            out.write(high and 0xFF)
            out.write((high shr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write((len shr 8) and 0xFF)
        } else {
            out.write(len and 0xFF)
            out.write((len shr 8) and 0xFF)
        }
    }

    private fun buildResourceMap(resIds: List<Int>): ByteArray {
        val headerSize = 8
        val chunkSize = headerSize + resIds.size * 4
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(CHUNK_RESOURCE_MAP.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(chunkSize)
        for (id in resIds) buf.putInt(id)
        return buf.array()
    }

    private fun buildMetaDataStartTag(
        nsIdx: Int, tagIdx: Int,
        attr1NameIdx: Int, attr1ValStrIdx: Int,
        attr2NameIdx: Int, attr2DataType: Int, attr2Data: Int
    ): ByteArray {
        val chunkSize = 36 + 20 * 2
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(CHUNK_START_TAG.toShort())
        buf.putShort(16.toShort())
        buf.putInt(chunkSize)
        buf.putInt(1)
        buf.putInt(-1)
        buf.putInt(-1)
        buf.putInt(tagIdx)
        buf.putShort(20.toShort())
        buf.putShort(20.toShort())
        buf.putShort(2.toShort())
        buf.putShort(0.toShort())
        buf.putShort(0.toShort())
        buf.putShort(0.toShort())

        buf.putInt(nsIdx)
        buf.putInt(attr1NameIdx)
        buf.putInt(attr1ValStrIdx)
        buf.putShort(8.toShort())
        buf.put(0.toByte())
        buf.put(0x03.toByte())
        buf.putInt(attr1ValStrIdx)

        buf.putInt(nsIdx)
        buf.putInt(attr2NameIdx)
        buf.putInt(-1)
        buf.putShort(8.toShort())
        buf.put(0.toByte())
        buf.put(attr2DataType.toByte())
        buf.putInt(attr2Data)

        return buf.array()
    }

    private fun buildEndTag(tagIdx: Int): ByteArray {
        val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(CHUNK_END_TAG.toShort())
        buf.putShort(16.toShort())
        buf.putInt(24)
        buf.putInt(1)
        buf.putInt(-1)
        buf.putInt(-1)
        buf.putInt(tagIdx)
        return buf.array()
    }

    private fun injectBeforeApplicationEnd(body: ByteArray, strings: List<String>, injection: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArrayOutputStream()
        while (buf.hasRemaining()) {
            val pos = buf.position()
            val type = buf.short.toInt() and 0xFFFF
            val headerSize = buf.short.toInt() and 0xFFFF
            val chunkSize = buf.int

            if (type == CHUNK_END_TAG) {
                val line = buf.int
                val comment = buf.int
                val ns = buf.int
                val nameIdx = buf.int
                if (nameIdx in strings.indices && strings[nameIdx] == "application") {
                    out.write(injection)
                }
            }
            buf.position(pos)
            val chunkBytes = ByteArray(chunkSize)
            buf.get(chunkBytes)
            out.write(chunkBytes)
        }
        return out.toByteArray()
    }
}

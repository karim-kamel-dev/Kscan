package com.example.exporters

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Serializes a [CanonicalMesh] into a spec-compliant Binary glTF 2.0 (.glb) file
 * with POSITION, NORMAL, COLOR_0, TEXCOORD_0, INDICES, and metric scale (1 unit = 1 meter).
 */
object GlbExporter {

    fun export(mesh: CanonicalMesh, outputFile: File): File {
        val bytes = serializeToBytes(mesh)
        outputFile.parentFile?.mkdirs()
        outputFile.writeBytes(bytes)
        return outputFile
    }

    fun serializeToBytes(mesh: CanonicalMesh): ByteArray {
        val vCount = mesh.vertexCount
        val iCount = mesh.indices.size
        val bounds = mesh.computeBounds()

        val posBytesLen = vCount * 3 * 4
        val normBytesLen = vCount * 3 * 4
        val colBytesLen = vCount * 3 * 4
        val uvBytesLen = vCount * 2 * 4
        val idxBytesLen = iCount * 4
        val rawBinLen = posBytesLen + normBytesLen + colBytesLen + uvBytesLen + idxBytesLen
        val paddedBinLen = (rawBinLen + 3) and 3.inv()

        val binBuf = ByteBuffer.allocate(paddedBinLen).order(ByteOrder.LITTLE_ENDIAN)
        for (f in mesh.positions) binBuf.putFloat(f * mesh.metricScale)
        for (f in mesh.normals) binBuf.putFloat(f)
        for (f in mesh.colors) binBuf.putFloat(f.coerceIn(0f, 1f))
        for (f in mesh.uvs) binBuf.putFloat(f)
        for (idx in mesh.indices) binBuf.putInt(idx)
        while (binBuf.position() < paddedBinLen) binBuf.put(0.toByte())

        val posOffset = 0
        val normOffset = posOffset + posBytesLen
        val colOffset = normOffset + normBytesLen
        val uvOffset = colOffset + colBytesLen
        val idxOffset = uvOffset + uvBytesLen

        val safeName = mesh.name.replace("\"", "_")
        val minX = String.format(Locale.US, "%.6f", bounds.minX * mesh.metricScale)
        val minY = String.format(Locale.US, "%.6f", bounds.minY * mesh.metricScale)
        val minZ = String.format(Locale.US, "%.6f", bounds.minZ * mesh.metricScale)
        val maxX = String.format(Locale.US, "%.6f", bounds.maxX * mesh.metricScale)
        val maxY = String.format(Locale.US, "%.6f", bounds.maxY * mesh.metricScale)
        val maxZ = String.format(Locale.US, "%.6f", bounds.maxZ * mesh.metricScale)

        val jsonString = buildString {
            append("""{"asset":{"version":"2.0","generator":"MeshCraft 3D Offline Exporter"},""")
            append(""""scene":0,"scenes":[{"nodes":[0]}],""")
            append(""""nodes":[{"mesh":0,"name":"$safeName"}],""")
            append(""""materials":[{"name":"ScannedSurfaceMaterial","doubleSided":true,"pbrMetallicRoughness":{"baseColorFactor":[1.0,1.0,1.0,1.0],"metallicFactor":0.05,"roughnessFactor":0.78}}],""")
            append(""""meshes":[{"name":"$safeName","primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"COLOR_0":2,"TEXCOORD_0":3},"indices":4,"material":0}]}],""")
            append(""""buffers":[{"byteLength":$paddedBinLen}],""")
            append(""""bufferViews":[""")
            append("""{"buffer":0,"byteOffset":$posOffset,"byteLength":$posBytesLen,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$normOffset,"byteLength":$normBytesLen,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$colOffset,"byteLength":$colBytesLen,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$uvOffset,"byteLength":$uvBytesLen,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$idxOffset,"byteLength":$idxBytesLen,"target":34963}],""")
            append(""""accessors":[""")
            append("""{"bufferView":0,"componentType":5126,"count":$vCount,"type":"VEC3","min":[$minX,$minY,$minZ],"max":[$maxX,$maxY,$maxZ]},""")
            append("""{"bufferView":1,"componentType":5126,"count":$vCount,"type":"VEC3"},""")
            append("""{"bufferView":2,"componentType":5126,"count":$vCount,"type":"VEC3"},""")
            append("""{"bufferView":3,"componentType":5126,"count":$vCount,"type":"VEC2"},""")
            append("""{"bufferView":4,"componentType":5125,"count":$iCount,"type":"SCALAR"}]}""")
        }

        val jsonRaw = jsonString.toByteArray(Charsets.UTF_8)
        val paddedJsonLen = (jsonRaw.size + 3) and 3.inv()
        val jsonPadded = ByteArray(paddedJsonLen) { 0x20 }
        System.arraycopy(jsonRaw, 0, jsonPadded, 0, jsonRaw.size)

        val totalLength = 12 + 8 + paddedJsonLen + 8 + paddedBinLen
        val out = ByteArrayOutputStream(totalLength)
        val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(0x46546C67) // "glTF"
        header.putInt(2)          // version 2
        header.putInt(totalLength)
        out.write(header.array())

        val jsonChunkHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        jsonChunkHeader.putInt(paddedJsonLen)
        jsonChunkHeader.putInt(0x4E4F534A) // "JSON"
        out.write(jsonChunkHeader.array())
        out.write(jsonPadded)

        val binChunkHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        binChunkHeader.putInt(paddedBinLen)
        binChunkHeader.putInt(0x004E4942) // "BIN\0"
        out.write(binChunkHeader.array())
        out.write(binBuf.array())

        return out.toByteArray()
    }
}

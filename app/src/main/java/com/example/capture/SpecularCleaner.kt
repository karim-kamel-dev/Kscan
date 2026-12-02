package com.example.capture

import com.example.model.DepthMap
import com.example.model.blueOf
import com.example.model.greenOf
import com.example.model.packArgb
import com.example.model.redOf
import kotlin.math.max
import kotlin.math.min

/**
 * Multi-layer image & depth cleanup pass for glossy, metallic, and specular surfaces.
 * Layer 1: Detects low-chroma / clipped-intensity specular pixels and replaces with chromatic neighborhood median.
 * Layer 2: Attenuates depth confidence on specular edges and applies edge-preserving smoothing.
 */
object SpecularCleaner {

    fun cleanDepthMap(input: DepthMap, strength: Float = 0.85f): Pair<DepthMap, Int> {
        val w = input.width
        val h = input.height
        val count = w * h
        if (count == 0) return input to 0

        val outColors = input.colorRgb.copyOf()
        val outDepths = input.depthsMeters.copyOf()
        val outConf = input.confidence.copyOf()
        var cleanedPixels = 0

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = y * w + x
                val rgb = input.colorRgb[idx]
                val r = redOf(rgb)
                val g = greenOf(rgb)
                val b = blueOf(rgb)

                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val chroma = maxC - minC
                val luma = (77 * r + 150 * g + 29 * b) shr 8

                val isSpecular = luma > 224 && chroma < 28
                if (isSpecular) {
                    cleanedPixels++
                    var sumR = 0
                    var sumG = 0
                    var sumB = 0
                    var validNeighbors = 0
                    var depthSum = 0f
                    var depthWeight = 0f

                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nIdx = (y + dy) * w + (x + dx)
                            val nRgb = input.colorRgb[nIdx]
                            val nr = redOf(nRgb)
                            val ng = greenOf(nRgb)
                            val nb = blueOf(nRgb)
                            val nLum = (77 * nr + 150 * ng + 29 * nb) shr 8
                            if (nLum <= 220) {
                                sumR += nr
                                sumG += ng
                                sumB += nb
                                validNeighbors++
                                val d = input.depthsMeters[nIdx]
                                val c = input.confidence[nIdx]
                                if (d > 0.1f && c > 0.1f) {
                                    depthSum += d * c
                                    depthWeight += c
                                }
                            }
                        }
                    }

                    if (validNeighbors > 0) {
                        val blend = strength.coerceIn(0f, 1f)
                        val newR = ((r * (1f - blend)) + ((sumR / validNeighbors) * blend)).toInt().coerceIn(0, 255)
                        val newG = ((g * (1f - blend)) + ((sumG / validNeighbors) * blend)).toInt().coerceIn(0, 255)
                        val newB = ((b * (1f - blend)) + ((sumB / validNeighbors) * blend)).toInt().coerceIn(0, 255)
                        outColors[idx] = packArgb(newR, newG, newB)
                        if (depthWeight > 0f) {
                            outDepths[idx] = depthSum / depthWeight
                            outConf[idx] = (outConf[idx] * 0.82f).coerceAtLeast(0.32f)
                        }
                    } else {
                        val scale = 205f / maxC.coerceAtLeast(1)
                        outColors[idx] = packArgb(
                            (r * scale).toInt().coerceIn(0, 255),
                            (g * scale).toInt().coerceIn(0, 255),
                            (b * scale).toInt().coerceIn(0, 255)
                        )
                        outConf[idx] = (outConf[idx] * 0.65f).coerceAtLeast(0.28f)
                    }
                }
            }
        }

        return DepthMap(
            width = w,
            height = h,
            depthsMeters = outDepths,
            confidence = outConf,
            colorRgb = outColors,
            intrinsics = input.intrinsics,
            scaleFactor = input.scaleFactor,
            shiftFactor = input.shiftFactor,
            arPointCorrespondences = input.arPointCorrespondences
        ) to cleanedPixels
    }
}

package com.example.precisionautoclicker.engine

import android.graphics.Bitmap
import com.example.precisionautoclicker.model.NumberActionRule
import com.example.precisionautoclicker.model.NumberMatchMode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

object NumberOcrHelper {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognizeNumber(bitmap: Bitmap): Pair<Int?, String> {
        val scaled = if (bitmap.height < 48 || bitmap.width < 48) {
            Bitmap.createScaledBitmap(bitmap, bitmap.width * 2, bitmap.height * 2, false)
        } else {
            bitmap
        }

        val rawText = suspendCancellableCoroutine<String> { cont ->
            val input = InputImage.fromBitmap(scaled, 0)
            recognizer.process(input)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result.text.trim())
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume("")
                }
        }

        if (scaled !== bitmap && !scaled.isRecycled) {
            scaled.recycle()
        }

        val parsed = parseTimerOrNumber(rawText)
        return parsed to rawText
    }

    /**
     * "01:25" -> 85초, "0:03" -> 3초, "12초" / "12" -> 12
     */
    fun parseTimerOrNumber(raw: String): Int? {
        if (raw.isBlank()) return null
        val cleaned = raw.replace("O", "0").replace("o", "0").replace("l", "1").replace("I", "1")
        val timeMatch = Regex("""(\d{1,2})\s*:\s*(\d{1,2})""").find(cleaned)
        if (timeMatch != null) {
            val mins = timeMatch.groupValues[1].toIntOrNull() ?: 0
            val secs = timeMatch.groupValues[2].toIntOrNull() ?: 0
            return mins * 60 + secs
        }
        val numMatch = Regex("""\d+""").find(cleaned)
        return numMatch?.value?.toIntOrNull()
    }

    /**
     * 예: "2=1, 1=2, 0=3" 또는 "<=3=1, 0=2"
     */
    fun parseNumberRules(rulesText: String): List<NumberActionRule> {
        if (rulesText.isBlank()) return emptyList()
        val result = mutableListOf<NumberActionRule>()
        val tokens = rulesText.split(",", "\n", ";")
        for (rawToken in tokens) {
            var token = rawToken.trim()
            if (token.isEmpty()) continue
            var mode = NumberMatchMode.EQUALS
            if (token.startsWith("<=")) {
                mode = NumberMatchMode.LTE
                token = token.removePrefix("<=").trim()
            }
            val parts = token.split("=", "->")
            if (parts.size == 2) {
                val targetVal = parts[0].trim().toIntOrNull()
                val nodeOrder = parts[1].trim().toIntOrNull()
                if (targetVal != null && nodeOrder != null && nodeOrder >= 1) {
                    result.add(
                        NumberActionRule(
                            targetValue = targetVal,
                            matchMode = mode,
                            actionNodeOrder = nodeOrder
                        )
                    )
                }
            }
        }
        return result
    }
}

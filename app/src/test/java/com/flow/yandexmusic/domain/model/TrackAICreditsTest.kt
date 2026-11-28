package com.flow.yandexmusic.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackAICreditsTest {

    @Test
    fun `parses official Russian and English AI disclosures`() {
        val possibleRu = YMAIGenerationStatus.parse(
            listOf(
                YMTrackCreditItem(title = "Исполнитель", value = "Demo Artist"),
                YMTrackCreditItem(title = "Использование ИИ", value = "Возможно, трек создан с использованием ИИ")
            )
        )
        assertEquals(YMAIGenerationStatus.Possible("Возможно, трек создан с использованием ИИ"), possibleRu)
        assertTrue(possibleRu.isAIGenerated)
        assertEquals("ИИ?", possibleRu.badgeText(compact = true))
        assertEquals("Возможно, ИИ", possibleRu.badgeText(compact = false))

        val partialRu = YMAIGenerationStatus.parse(
            listOf(YMTrackCreditItem(title = "Использование ИИ", value = "Трек частично создан с использованием ИИ"))
        )
        assertEquals(YMAIGenerationStatus.Partial("Трек частично создан с использованием ИИ"), partialRu)
        assertEquals("~ИИ", partialRu.badgeText(compact = true))
        assertEquals("Частично ИИ", partialRu.badgeText(compact = false))

        val fullRu = YMAIGenerationStatus.parse(
            listOf(YMTrackCreditItem(title = "Использование ИИ", value = "Трек полностью создан с использованием ИИ"))
        )
        assertEquals(YMAIGenerationStatus.Full("Трек полностью создан с использованием ИИ"), fullRu)
        assertEquals("ИИ", fullRu.badgeText(compact = true))
        assertEquals("Создано ИИ", fullRu.badgeText(compact = false))

        val possibleEn = YMAIGenerationStatus.parse(
            listOf(YMTrackCreditItem(title = "AI use", value = "The track may have been created with the help of AI"))
        )
        assertEquals(YMAIGenerationStatus.Possible("The track may have been created with the help of AI"), possibleEn)

        val customFuture = YMAIGenerationStatus.parse(
            listOf(YMTrackCreditItem(title = "Использование ИИ", value = "Синтезирован нейросетью"))
        )
        assertEquals(YMAIGenerationStatus.Labeled("Синтезирован нейросетью"), customFuture)
        assertTrue(customFuture.isAIGenerated)
    }

    @Test
    fun `regular credits and negative sentinels resolve to Unlabeled and severity wins`() {
        val normal = YMAIGenerationStatus.parse(
            listOf(
                YMTrackCreditItem(title = "Исполнитель", value = "Poppy"),
                YMTrackCreditItem(title = "Лейбл", value = "Sumerian Records")
            )
        )
        assertEquals(YMAIGenerationStatus.Unlabeled, normal)
        assertFalse(normal.isAIGenerated)
        assertTrue(normal.isResolved)

        val negative = YMAIGenerationStatus.parse(
            listOf(YMTrackCreditItem(title = "Использование ИИ", value = "нет"))
        )
        assertEquals(YMAIGenerationStatus.Unlabeled, negative)

        val highestSeverity = YMAIGenerationStatus.parse(
            listOf(
                YMTrackCreditItem(title = "Использование ИИ", value = "Возможно, трек создан с использованием ИИ"),
                YMTrackCreditItem(title = "AI use", value = "The track was completely created using AI")
            )
        )
        assertEquals(YMAIGenerationStatus.Full("The track was completely created using AI"), highestSeverity)
    }

    @Test
    fun `disclaimer parser catches AI markers without false positives`() {
        val benign = YMAIGenerationStatus.parse(
            disclaimers = listOf(
                "explicit",
                "Ограничение аудиоверсии по информации правообладателя",
                "mainstream"
            )
        )
        assertNull(benign)

        val aiTag = YMAIGenerationStatus.parse(disclaimers = listOf("AI_GENERATED"))
        assertTrue(aiTag?.isAIGenerated == true)

        val aiPhrase = YMAIGenerationStatus.parse(disclaimers = listOf("Трек частично создан с использованием ИИ"))
        assertEquals(YMAIGenerationStatus.Partial("Трек частично создан с использованием ИИ"), aiPhrase)
    }
}

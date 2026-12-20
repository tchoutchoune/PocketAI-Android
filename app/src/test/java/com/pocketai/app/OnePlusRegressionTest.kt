package com.pocketai.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnePlusRegressionTest {
    @Test fun affectedPhoneAlwaysUsesCpuEvenWithFreeRamAndPerformanceMode() {
        ShadowBuild.setModel("CPH2747")
        val profile = HardwareProfile(12L shl 30, 8L shl 30, 8, 2, "1.4", false, 0)
        for (mode in listOf("balanced", "eco", "performance", "cpu")) {
            val options = profile.recommend(1280835840L, mode)
            assertEquals(0, options.gpuLayers)
            assertFalse(profile.adviseModel(1280835840L, mode).gpuCandidate)
            assertEquals(0, BackendHealthPolicy.applyLearnedProfile(options, LearnedBackendProfile(25, true), mode).gpuLayers)
        }
        ShadowBuild.setModel("Other")
        assertTrue(profile.recommend(1280835840L).gpuLayers > 0)
    }

    @Test fun capturedMixedGarbageStopsEarly() {
        val sample = """=%C%9"7,3G4."%0<H:CD34=A80=C-;'+#C%C2+-8)>FB?>EF'ACBB<997*%0G3>"9A84D7F&3+E;-F7:+GG$""".trimEnd('$')
        val guard = OutputHealthGuard()
        assertTrue(sample.length >= 64)
        assertEquals("mixed_ascii_corruption", sample.firstNotNullOfOrNull { guard.observe(it.toString()) })
    }

    @Test fun noFalsePositiveForOrdinaryCodeOrHashes() {
        for (sample in listOf("0123456789ABCDEF".repeat(5), "Voici le résultat de la commande docker service ls. ".repeat(3),
            "val n = list.filter { it > 0 }.sum()".repeat(3))) {
            val guard = OutputHealthGuard()
            sample.forEach { assertNull(guard.observe(it.toString())) }
        }
    }

    @Test fun deviceCalendarAnswersOnlyStandaloneDateQuestions() {
        val date = LocalDate.of(2026, 12, 20)
        for (q in listOf("Bonjour, quel jour est on ?", "Quel jour est-on ?", "Quelle est la date d’aujourd’hui ?"))
            assertEquals("Nous sommes le dimanche 20 décembre 2026.", LocalDateAnswer.answer(q, date))
        assertEquals("Nous sommes le jeudi 1 janvier 2026.", LocalDateAnswer.answer("On est quel jour ?", LocalDate.of(2026,1,1)))
        assertNull(LocalDateAnswer.answer("Quel jour est-on à Tokyo ?", date))
        assertNull(LocalDateAnswer.answer("Quelle est la date de création de Linux ?", date))
    }
}

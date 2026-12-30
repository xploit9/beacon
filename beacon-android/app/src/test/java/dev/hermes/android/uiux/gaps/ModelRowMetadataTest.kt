package dev.hermes.android.uiux.gaps

import dev.hermes.android.core.json
import dev.hermes.android.ui.ModelMetaKind
import dev.hermes.android.ui.modelRowChips
import dev.hermes.android.ui.modelRowMeta
import dev.hermes.android.ui.modelPriceTiers
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 360: model metadata is mapped without inventing anything Hermes did not send. */
class ModelRowMetadataTest {
    private val group = json(
        "provider_id" to "fixture-provider",
        "capabilities" to json(
            "model-a" to json("fast" to true, "reasoning" to true, "reasoning_efforts" to JSONArray(listOf("low", "high")), "can_disable_reasoning" to false),
        ),
        "pricing" to json(
            "model-a" to json("input" to "${'$'}3.00", "output" to "${'$'}15.00", "discount_percent" to 20),
            "model-b" to json("free" to true),
            "model-c" to json("input" to "${'$'}9.00", "output" to "${'$'}45.00"),
            "model-d" to json("input" to "${'$'}27.00", "output" to "${'$'}90.00"),
        ),
        "featured_models" to JSONArray(listOf("model-a")),
        "usage_multipliers" to json("model-a" to 3),
    )

    @Test fun priceTiersAreComputedForTheEntireProvider() {
        assertEquals(mapOf("model-a" to 1, "model-c" to 2, "model-d" to 3), modelPriceTiers(group))
        assertTrue(modelPriceTiers(json()).isEmpty())
    }

    @Test fun metadataAndChipsComeOnlyFromSentFacts() {
        val a = modelRowMeta(group, "model-a")
        assertTrue(a.fast)
        assertTrue(a.thinks)
        assertFalse(a.free)
        assertEquals(1, a.priceTier)
        assertEquals(3.0, a.usageMultiplier!!, 0.0)
        assertTrue(a.featured)
        assertEquals(20, a.discountPercent)
        assertEquals(
            listOf(ModelMetaKind.Fast, ModelMetaKind.Thinks, ModelMetaKind.Price, ModelMetaKind.UsageMultiplier),
            modelRowChips(a).map { it.kind },
        )
        assertEquals(listOf("${'$'}", "3×"), modelRowChips(a).filter { it.kind == ModelMetaKind.Price || it.kind == ModelMetaKind.UsageMultiplier }.map { it.value })

        val b = modelRowMeta(group, "model-b")
        assertTrue(b.free)
        assertNull(b.priceTier)
        assertEquals(listOf(ModelMetaKind.Free), modelRowChips(b).map { it.kind })
        assertEquals(2, modelRowMeta(group, "model-c").priceTier)
        assertEquals(3, modelRowMeta(group, "model-d").priceTier)
    }

    @Test fun missingMetadataDrawsNothing() {
        val plain = modelRowMeta(group, "model-plain")
        assertFalse(plain.fast)
        assertFalse(plain.thinks)
        assertFalse(plain.free)
        assertFalse(plain.featured)
        assertNull(plain.priceTier)
        assertNull(plain.usageMultiplier)
        assertNull(plain.discountPercent)
        assertTrue(modelRowChips(plain).isEmpty())
    }
}

package com.example.mealplanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShoppingExtraTest {
    private val milk = Ingredient(
        id = "milk", name = "Mælk",
        quantityType = QuantityType.VOLUME, preferredUnit = MeasurementUnit.LITRE
    )
    private val coffee = Ingredient(
        id = "coffee", name = "Kaffe",
        quantityType = QuantityType.MASS, preferredUnit = MeasurementUnit.GRAM
    )

    private fun planned(ingredient: Ingredient, required: Double, extra: Double = 0.0) =
        ShoppingItem(ingredient, requiredBase = required + extra, pantryBase = 0.0, extraBase = extra)

    // --- manual rules -----------------------------------------------------

    @Test
    fun anExtraForAnIngredientWithoutRecipesBecomesAManualLineWithThatAmount() {
        val items = ManualShoppingRules.additionalItems(
            planned = emptyList(),
            ingredients = listOf(milk),
            pantry = mapOf("milk" to 250.0),
            inclusion = emptyMap(),
            extras = mapOf("milk" to 1000.0)
        )
        val line = items.single()
        assertTrue(line.manualOnly)
        assertEquals(1000.0, line.requiredBase, 0.0)
        assertEquals(1000.0, line.extraBase, 0.0)
        assertEquals(250.0, line.pantryBase, 0.0)
    }

    @Test
    fun anExtraDoesNotDuplicateAnIngredientThatRecipesAlreadyNeed() {
        val items = ManualShoppingRules.additionalItems(
            planned = listOf(planned(milk, 500.0, extra = 1000.0)),
            ingredients = listOf(milk),
            pantry = emptyMap(),
            inclusion = mapOf("milk" to true),
            extras = mapOf("milk" to 1000.0)
        )
        assertTrue(items.isEmpty())
    }

    @Test
    fun anExplicitlyExcludedIngredientStaysOffTheListEvenWithAnExtra() {
        val items = ManualShoppingRules.additionalItems(
            planned = emptyList(),
            ingredients = listOf(milk),
            pantry = emptyMap(),
            inclusion = mapOf("milk" to false),
            extras = mapOf("milk" to 1000.0)
        )
        assertTrue(items.isEmpty())
    }

    @Test
    fun manualLinesWithoutAnExtraKeepTheirOldBehaviour() {
        val items = ManualShoppingRules.additionalItems(
            planned = emptyList(),
            ingredients = listOf(coffee),
            pantry = emptyMap(),
            inclusion = mapOf("coffee" to true)
        )
        val line = items.single()
        assertEquals(0.0, line.requiredBase, 0.0)
        assertEquals(0.0, line.extraBase, 0.0)
    }

    // --- offline queue ----------------------------------------------------

    @Test
    fun extraMutationSurvivesTheOfflineQueueRoundTripAndSyncsAsShopping() {
        val mutation = QueuedMutation.SetShoppingExtra("week-1", "milk", 1000.0)
        assertEquals(
            mutation,
            QueuedMutationCodec.decode(QueuedMutationCodec.encode(mutation))
        )
        assertEquals("shopping-extra:week-1:milk", mutation.key())
        assertEquals(setOf(CloudSyncDomain.SHOPPING), mutation.domains())
        // A later edit of the same ingredient replaces the queued one.
        assertEquals(
            mutation.key(),
            QueuedMutation.SetShoppingExtra("week-1", "milk", 0.0).key()
        )
    }

    // --- snapshot cache ---------------------------------------------------

    @Test
    fun cachedSnapshotKeepsExtrasAndOlderCachesWithoutThemStillLoad() {
        val snapshot = CloudSnapshot.EMPTY.copy(
            ingredients = listOf(milk),
            shoppingExtra = mapOf("milk" to 1000.0),
            viewWeekStart = java.time.LocalDate.now()
                .with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        )
        val encoded = RoomSnapshotCodec.encode(snapshot)
        assertEquals(
            mapOf("milk" to 1000.0),
            RoomSnapshotCodec.decode(encoded)!!.shoppingExtra
        )

        val withoutField = encoded.replace(Regex("\"shoppingExtra\":\\{[^}]*\\},?"), "")
        assertFalse(withoutField.contains("shoppingExtra"))
        assertTrue(RoomSnapshotCodec.decode(withoutField)!!.shoppingExtra.isEmpty())
    }

    // --- price estimate ---------------------------------------------------

    private val product = BilkaProduct(
        id = "p-milk", name = "Letmælk", brand = "Arla",
        packageQuantity = 1.0, packageUnit = "l",
        packageBaseAmount = 1000.0, quantityKind = BilkaQuantityKind.VOLUME,
        priceOre = 1295
    )
    private val catalog = BilkaProductCatalog(
        candidates = emptyList(),
        defaults = listOf(BilkaListDefault("milk", "p-milk")),
        products = listOf(product)
    )
    private val context = BilkaShoppingContext(
        defaults = listOf(BilkaShoppingDefault("milk", "p-milk")),
        purchases = emptyList()
    )

    @Test
    fun estimateRoundsExtraPlusRecipeNeedUpToWholePackages() {
        // Recipes need 0.5 l and the household wants 1 l extra: 1.5 l -> 2 packs.
        val estimate = estimateShoppingPrice(
            items = listOf(planned(milk, 500.0, extra = 1000.0)),
            context = context, catalog = catalog
        )
        assertEquals(2 * 1295L, estimate.totalOre)
        assertEquals(1, estimate.pricedLines)
        assertEquals(0, estimate.unpricedLines)
    }

    @Test
    fun withoutTheExtraOnePackageIsEnough() {
        val estimate = estimateShoppingPrice(
            items = listOf(planned(milk, 500.0)), context = context, catalog = catalog
        )
        assertEquals(1295L, estimate.totalOre)
    }

    @Test
    fun linesWithoutAStandardProductAreCountedAsUnpricedNotAsFree() {
        val estimate = estimateShoppingPrice(
            items = listOf(planned(milk, 500.0), planned(coffee, 200.0)),
            context = context, catalog = catalog
        )
        assertEquals(1295L, estimate.totalOre)
        assertEquals(1, estimate.pricedLines)
        assertEquals(1, estimate.unpricedLines)
    }

    @Test
    fun itemsCoveredByThePantryCostNothingAndAreNotCounted() {
        val covered = ShoppingItem(milk, requiredBase = 500.0, pantryBase = 800.0)
        val estimate = estimateShoppingPrice(listOf(covered), context, catalog)
        assertEquals(0L, estimate.totalOre)
        assertEquals(0, estimate.pricedLines)
        assertEquals(0, estimate.unpricedLines)
    }

    @Test
    fun wholeWeekPlanSurvivesPantryCreditsPartialPurchasesAndOverbuying() {
        val shelf = catalog.copy(products = listOf(product.copy(priceOre = 1200)))
        val planned = ShoppingItem(milk, requiredBase = 2700.0, pantryBase = 500.0)
        val before = estimateShoppingPrice(listOf(planned), context, shelf)
        assertEquals(3600L, before.totalOre) // need 3 packs, not the receipt count
        for ((lastCount, currentStock) in listOf(1 to 1500.0, 5 to 6500.0)) {
            val receipt = BilkaShoppingPurchase(milk.id, product.id, packageCount = lastCount,
                purchasedAmountBase = lastCount * 1000.0, paidTotalOre = 1500L * lastCount,
                pantryBeforeFirstPurchase = 500.0)
            val after = estimateShoppingPrice(listOf(planned.copy(pantryBase = currentStock)),
                context.copy(purchases = listOf(receipt)), shelf)
            assertEquals(before, after)
        }
    }

    @Test
    fun noCatalogMeansNothingIsPricedAndNothingBreaks() {
        val estimate = estimateShoppingPrice(listOf(planned(milk, 500.0)), null, null)
        assertEquals(0, estimate.pricedLines)
        assertEquals(1, estimate.unpricedLines)
    }

    @Test
    fun historicalOrUnconvertiblePurchaseIsUnknownEvenWithAPaidReceipt() {
        val row = ShoppingItem(milk, requiredBase = 750.0, pantryBase = 1250.0)
        val legacy = BilkaShoppingPurchase(milk.id, product.id, packageCount = 1,
            purchasedAmountBase = 1000.0, paidTotalOre = 1500)
        fun checkUnknown(p: BilkaShoppingPurchase, selected: BilkaProduct) {
            val estimate = estimateShoppingPrice(listOf(row), context.copy(purchases = listOf(p)),
                catalog.copy(products = listOf(selected)))
            assertEquals(ShoppingPriceEstimate(0L, 0, 1), estimate)
        }
        checkUnknown(legacy, product)
        checkUnknown(legacy.copy(pantryBeforeFirstPurchase = 250.0), product.copy(priceOre = null))
        checkUnknown(legacy.copy(pantryBeforeFirstPurchase = 250.0), product.copy(packageBaseAmount = null))
        val exact = estimateShoppingPrice(listOf(row),
            context.copy(purchases = listOf(legacy.copy(pantryBeforeFirstPurchase = 250.0))),
            catalog.copy(products = listOf(product.copy(priceOre = 1200))))
        assertEquals(1200L, exact.totalOre)
    }

    @Test
    fun aRecordedPurchaseOfAManuallyNamedProductHasNoPrice() {
        val bought = BilkaShoppingContext(
            defaults = emptyList(),
            purchases = listOf(
                BilkaShoppingPurchase(
                    ingredientId = "milk", manualProductName = "Landmælk", packageCount = 1,
                    purchasedAmountBase = 1000.0
                )
            )
        )
        val estimate = estimateShoppingPrice(listOf(planned(milk, 500.0)), bought, catalog)
        assertEquals(0, estimate.pricedLines)
        assertEquals(1, estimate.unpricedLines)
    }
    @Test
    fun pastaShoppingShowsWholePacksAfterPantryAndPricesTheSamePacks() {
        val pasta = coffee.copy(id = "pasta", name = "Pasta")
        val pack = product.copy(
            id = "p-pasta", name = "Pasta", packageQuantity = 500.0, packageUnit = "g",
            packageBaseAmount = 500.0, quantityKind = BilkaQuantityKind.MASS, priceOre = 1200
        )
        val defaults = BilkaShoppingContext(listOf(BilkaShoppingDefault("pasta", pack.id)), emptyList())
        val products = BilkaProductCatalog(emptyList(), emptyList(), listOf(pack))
        val row = ShoppingItem(pasta, requiredBase = 1100.0, pantryBase = 250.0)
        val estimate = estimateShoppingPrice(listOf(row), defaults, products)
        assertEquals(2400L, estimate.totalOre)
        assertEquals("Køb 2 pakker à 500 g · ca. " + kroner(2400), bilkaShoppingLine(row, defaults, products))
    }

    @Test
    fun manuallyAddedExtraUsesTheSameRetailPackCountAsARecipe() {
        val row = ManualShoppingRules.additionalItems(
            emptyList(), listOf(milk), pantry = mapOf(milk.id to 250.0),
            inclusion = mapOf(milk.id to true), extras = mapOf(milk.id to 1400.0)
        ).single()
        assertTrue(row.manualOnly)
        assertEquals("Køb 2 pakker à 1 l · ca. " + kroner(2590), bilkaShoppingLine(row, context, catalog))
        assertEquals(2590L, estimateShoppingPrice(listOf(row), context, catalog).totalOre)
    }

    @Test
    fun unconfirmedWeightForASpoonMeasureDoesNotInventAPackOrFreeLine() {
        // Volume-based recipe (2 tbsp = 30 ml), 50 g retail pack, no confirmed density.
        val spicePack = product.copy(
            packageQuantity = 50.0, packageUnit = "g", packageBaseAmount = 50.0,
            quantityKind = BilkaQuantityKind.MASS
        )
        val products = BilkaProductCatalog(emptyList(), emptyList(), listOf(spicePack))
        val row = ShoppingItem(milk.copy(name = "Krydderi"), requiredBase = 30.0, pantryBase = 0.0)
        val estimate = estimateShoppingPrice(listOf(row), context, products)
        assertEquals(0, estimate.pricedLines)
        assertEquals(1, estimate.unpricedLines)
        assertEquals("Ugens forventede indkøbspris er ukendt", estimate.headline())
        assertTrue(bilkaShoppingLine(row, context, products)!!.contains("skal bekræftes"))
    }

    @Test
    fun amountFreeManualShoppingDoesNotClaimEnoughInStockOrInventAPrice() {
        val row = ShoppingItem(milk, requiredBase = 0.0, pantryBase = 3000.0, manualOnly = true)
        val estimate = estimateShoppingPrice(listOf(row), context, catalog)
        assertEquals(0, estimate.pricedLines)
        assertEquals(1, estimate.unpricedLines)
        assertEquals("Indkøbsmængde ikke angivet", bilkaShoppingLine(row, context, catalog))
        assertEquals("Indkøbsmængde ikke angivet", bilkaShoppingLine(row, null, null))
        val paid = context.copy(purchases = listOf(BilkaShoppingPurchase(
            ingredientId = milk.id, packageCount = 2, purchasedAmountBase = 2000.0, paidTotalOre = 2000
        )))
        assertTrue(bilkaShoppingLine(row, paid, null)!!.contains("Sidst købt"))
        assertEquals(ShoppingPriceEstimate(0L, 0, 1), estimateShoppingPrice(listOf(row), paid, null))
    }

    @Test
    fun mixedWeeklyPriceIsAPartialSubtotalAndNoPurchaseHasNoHeadline() {
        val estimate = estimateShoppingPrice(listOf(planned(milk, 500.0), planned(coffee, 50.0)), context, catalog)
        assertEquals("Delestimat: ca. " + kroner(1295), estimate.headline())
        assertEquals(null, estimateShoppingPrice(emptyList(), context, catalog).headline())
    }

}

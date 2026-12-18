package com.example.mealplanner

/** Expected shelf cost of whole packs for included weekly plan lines, not receipts or remaining spend. */
internal data class ShoppingPriceEstimate(
    val totalOre: Long,
    /** Lines whose cost is part of [totalOre]. */
    val pricedLines: Int,
    /** Lines where the required purchase or its price is unknown. */
    val unpricedLines: Int
)

// A manually selected item with no amount is not a request for zero packs.
internal val ShoppingItem.hasUnspecifiedShoppingAmount: Boolean
    get() = manualOnly && extraBase <= 0.0

/** A partial subtotal must not look like the price of every item on the list. */
internal fun ShoppingPriceEstimate.headline(): String? = when {
    pricedLines == 0 && unpricedLines == 0 -> null
    pricedLines == 0 -> "Ugens forventede indkøbspris er ukendt"
    unpricedLines > 0 -> "Delestimat: ca. " + kroner(totalOre)
    else -> "Forventet ugepris: ca. " + kroner(totalOre)
}

internal fun estimateShoppingPrice(
    items: List<ShoppingItem>,
    context: BilkaShoppingContext?,
    catalog: BilkaProductCatalog?
): ShoppingPriceEstimate {
    var total = 0L
    var priced = 0
    var unpriced = 0

    for (item in items) {
        val ingredientId = item.ingredient.id
        val recorded = context?.purchase(ingredientId)
        // Buying credits the pantry immediately. Only the original stock observed before
        // this week's first checkout is a valid basis for sizing the week's whole packs.
        // Old receipts lack that snapshot: never reconstruct it from today's pantry.
        val stock = when {
            context == null -> null
            recorded?.purchasedAmountBase != null -> recorded.pantryBeforeFirstPurchase
            else -> item.pantryBase
        }
        if (stock == null || item.hasUnspecifiedShoppingAmount) {
            unpriced++
            continue
        }
        if (BilkaPackageMath.missing(item.requiredBase, stock) <= 0.0) continue

        val standard = context?.default(ingredientId)
        val product = standard?.let { catalog?.product(it.productId) }
        if (standard == null || product == null) {
            unpriced++
            continue
        }
        val packBase = BilkaPackageMath.applicablePackBase(
            item.ingredient, product, standard.packageBaseAmountOverride
        )
        val packages = BilkaPackageMath.packageCount(
            item.requiredBase, stock, packBase
        )
        val cost = packages?.let { BilkaPackageMath.estimatedCostOre(product.priceOre, it) }
        if (cost == null) {
            unpriced++
        } else {
            total += cost
            priced++
        }
    }
    return ShoppingPriceEstimate(total, priced, unpriced)
}

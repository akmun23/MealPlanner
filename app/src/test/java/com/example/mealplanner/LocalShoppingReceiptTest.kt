package com.example.mealplanner

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalShoppingReceiptTest {
    @org.junit.Before
    fun initializeManifestProviders() {
        org.robolectric.Robolectric.setupContentProvider(androidx.startup.InitializationProvider::class.java)
    }

    @Test
    fun receiptAndStockSurviveRecreationAndIntentionalSecondPurchase() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val household = "local-household-1"
        val rice = Ingredient(id = "rice", name = "Ris", quantityType = QuantityType.MASS,
            preferredUnit = MeasurementUnit.GRAM)
        val seed = CloudSnapshot.EMPTY.copy(ingredients = listOf(rice),
            shoppingChecked = mapOf(rice.id to true), pantry = mapOf(rice.id to 5.0))
        val first = MealPlannerState(context, household, this)
        withTimeout(10_000) { while (first.isLoading) delay(5) }
        first.restoreLocalBackup(SnapshotBackupCodec.encode(seed))
        val week = requireNotNull(first.weeklyPlanId)
        // Neither the checked box nor existing stock is a confirmed purchase.
        assertFalse(first.hasLocalShoppingReceipt(rice.id))
        assertFalse(first.recordLocalShoppingPurchase("wrong-week", rice.id, 100.0))
        assertFalse(first.recordLocalShoppingPurchase(week, rice.id, -1.0))
        // Recreate while the old state's Room write is in flight.
        val purchase = async(start = CoroutineStart.UNDISPATCHED) {
            first.recordLocalShoppingPurchase(week, rice.id, 25.0)
        }
        val reopened = MealPlannerState(context, household, this)
        try {
            assertTrue(purchase.await())
            withTimeout(10_000) { while (reopened.isLoading) delay(5) }
            assertFalse(first.needsLocalReload)
            assertTrue(reopened.needsLocalReload)
            assertFalse(reopened.canReopenLocalView)
            assertFalse(reopened.reopenLocalView())
            assertFalse(reopened.recordLocalShoppingPurchase(week, rice.id, 99.0))
            assertTrue(first.hasLocalShoppingReceipt(rice.id))
            assertEquals(30.0, first.pantry.getValue(rice.id), 0.0)
            assertTrue(first.recordLocalShoppingPurchase(week, rice.id, 10.0))
            val staleImport = runCatching { reopened.restoreLocalBackup(SnapshotBackupCodec.encode(seed)) }
            assertTrue(staleImport.isFailure)
            val saved = requireNotNull(RoomSnapshotCache(context, household).load())
            assertEquals(setOf(rice.id), saved.localShoppingReceipts)
            assertEquals(40.0, saved.pantry.getValue(rice.id), 0.0)
            first.close()
            assertTrue(reopened.canReopenLocalView)
            assertTrue(reopened.reopenLocalView())
            assertFalse(reopened.needsLocalReload)
            assertTrue(reopened.hasLocalShoppingReceipt(rice.id))
            assertEquals(40.0, reopened.pantry.getValue(rice.id), 0.0)
            assertTrue(reopened.recordLocalShoppingPurchase(week, rice.id, 2.0))
            assertEquals(42.0, requireNotNull(RoomSnapshotCache(context, household).load()).pantry.getValue(rice.id), 0.0)
        } finally {
            first.close()
            reopened.close()
        }
    }
}

package com.tortugapower.audiobookplayer.logic

import com.revenuecat.purchases.CustomerInfo
import com.revenuecat.purchases.EntitlementInfos
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Date

/** Who is told, before deleting their account, that the store goes on charging. Each subscription as RevenueCat sends it */
@RunWith(RobolectricTestRunner::class)
class RenewingSubscriptionTest {

    @Test fun `only a subscription that will be charged again renews`() {
        val cases = mapOf(
            "renewing" to subscription(),
            "on a trial" to subscription("period_type" to "trial"),
            "bought on an iPhone" to subscription("store" to "app_store"),
            "its last payment failed" to subscription("billing_issues_detected_at" to PAST),
            "its last payment failed, in the store's grace period" to
                subscription("billing_issues_detected_at" to PAST, "expires_date" to PAST, "grace_period_expires_date" to FUTURE),
            "its last payment failed, and the grace period is over" to
                subscription("billing_issues_detected_at" to PAST, "expires_date" to PAST, "grace_period_expires_date" to PAST),
            "its last payment failed, then cancelled" to
                subscription("billing_issues_detected_at" to PAST, "unsubscribe_detected_at" to PAST),
            "cancelled, until the period ends" to subscription("unsubscribe_detected_at" to PAST),
            "over" to subscription("expires_date" to PAST),
            "a gift" to subscription("store" to "promotional"),
            "a lifetime plan" to subscription("expires_date" to null),
            "prepaid" to subscription("period_type" to "prepaid"),
        )

        assertEquals(
            listOf("renewing", "on a trial", "bought on an iPhone", "its last payment failed", "its last payment failed, in the store's grace period"),
            cases.filterValues { customer(mapOf("pro_yearly" to it)).hasRenewingSubscription }.keys.toList()
        )
        assertEquals("none", false, customer(emptyMap()).hasRenewingSubscription)
        assertEquals(
            "another one renews", true,
            customer(mapOf("old" to cases.getValue("over"), "lite_monthly" to cases.getValue("renewing"))).hasRenewingSubscription
        )
    }

    private fun subscription(vararg changes: Pair<String, String?>): JSONObject {
        val fields = mapOf<String, String?>(
            "purchase_date" to PAST, "original_purchase_date" to PAST, "expires_date" to FUTURE,
            "store" to "play_store", "period_type" to "normal", "ownership_type" to "PURCHASED",
            "unsubscribe_detected_at" to null, "billing_issues_detected_at" to null,
        ) + changes
        return JSONObject(fields.mapValues { it.value ?: JSONObject.NULL }).put("is_sandbox", false)
    }

    private fun customer(subscriptions: Map<String, JSONObject>): CustomerInfo {
        val subscriber = JSONObject(mapOf("subscriptions" to JSONObject(subscriptions as Map<*, *>), "non_subscriptions" to JSONObject()))
        val json = JSONObject(mapOf("subscriber" to subscriber, "request_date" to "2027-01-01T00:00:00Z"))
        val now = Date()
        return CustomerInfo(EntitlementInfos(emptyMap(), com.revenuecat.purchases.VerificationResult.NOT_REQUESTED), emptyMap(), emptyMap(), now, 3, now, "user", null, now, json)
    }

    private companion object {
        const val PAST = "2026-01-01T00:00:00Z"
        const val FUTURE = "2099-01-01T00:00:00Z"
    }
}

package com.charlen2024.nearlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteRetryBudgetTest {
    @Test
    fun routeChangeDuringBackoffStartsFreshBoundedBudget() {
        val budget = RouteRetryBudget(maxAttempts = 8, initialGeneration = 4)

        repeat(7) { expected ->
            assertEquals(expected + 1, budget.beginAttempt(currentGeneration = 4))
            budget.observeAfterAttempt(startingGeneration = 4, currentGeneration = 4)
        }

        assertEquals("the new route starts at attempt one", 1, budget.beginAttempt(currentGeneration = 5))
    }

    @Test
    fun routeChangeDuringAttemptResetsEvenWhenOldRouteUsedItsLastAttempt() {
        val budget = RouteRetryBudget(maxAttempts = 2, initialGeneration = 10)

        assertEquals(1, budget.beginAttempt(currentGeneration = 10))
        assertEquals(2, budget.beginAttempt(currentGeneration = 10))
        budget.observeAfterAttempt(startingGeneration = 10, currentGeneration = 11)

        assertEquals("an in-flight handoff must not exhaust the new route", 1, budget.beginAttempt(currentGeneration = 11))
    }

    @Test
    fun stableRouteStillStopsAtConfiguredLimit() {
        val budget = RouteRetryBudget(maxAttempts = 3, initialGeneration = 7)

        repeat(3) { assertEquals(it + 1, budget.beginAttempt(currentGeneration = 7)) }
        assertNull(budget.beginAttempt(currentGeneration = 7))
    }
}

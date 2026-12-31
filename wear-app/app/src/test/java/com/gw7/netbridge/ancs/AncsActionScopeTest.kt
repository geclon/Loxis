package com.gw7.netbridge.ancs

import org.junit.Assert.*
import org.junit.Test

class AncsActionScopeTest {
    @Test fun rereadAndReconnectCannotReplayAnOldUid() {
        val scope = AncsActionScope()
        val old = AncsTap(scope.advance(9), 1)
        assertTrue(scope.reserve(old))
        val changed = AncsTap(scope.advance(9), 1)
        assertFalse(scope.consume(old))
        assertFalse(scope.reserve(old))
        assertTrue(scope.reserve(changed))
        scope.reset()
        val reused = AncsTap(scope.advance(9), 1)
        assertNotEquals(changed.key.session, reused.key.session)
        assertFalse(scope.consume(changed))
        assertTrue(scope.reserve(reused))
        scope.forget(9); scope.forget(9)
        assertFalse(scope.consume(reused))
    }

    @Test fun oneGestureOneCommandNoAlternateKindOrFakeToken() {
        val scope = AncsActionScope()
        val key = scope.advance(12)
        assertFalse(scope.reserve(AncsTap(key.copy(token="wrong"),1)))
        assertFalse(scope.reserve(AncsTap(key, AncsTap.LOCAL)))
        assertFalse(scope.consume(AncsTap(key,0)))
        assertTrue(scope.reserve(AncsTap(key,1)))
        assertFalse(scope.reserve(AncsTap(key,0)))
        assertFalse(scope.consume(AncsTap(key,0)))
        assertTrue(scope.consume(AncsTap(key,1)))
        assertFalse(scope.consume(AncsTap(key,1)))
        assertFalse(scope.reserve(AncsTap(key,1)))
    }

    @Test fun boundedEvictionInvalidatesOnlyTheEvictedCapability() {
        val scope = AncsActionScope(2)
        val old = scope.advance(1); val retained = scope.advance(2); scope.advance(3)
        assertFalse(scope.current(old)); assertTrue(scope.current(retained))
    }
}

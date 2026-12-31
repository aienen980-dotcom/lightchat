package com.lightchat.app.data.db

import com.lightchat.app.domain.MemoryScopeRef
import com.lightchat.app.model.MemoryScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Portable query contract; actual SQL execution is verified by MemoryRetrievalSqlProbe. */
class MemoryRetrievalQueryTest {
    @Test fun emptyScopeSetDoesNotQueryTheStore() {
        assertNull(MemoryRetrievalQuery.candidates(emptyList(), 1000L, setOf("rust")))
    }

    @Test fun scopesStatusesExpiryAndTermsAreExactBoundPredicates() {
        val hostileScope = "conv' OR 1=1 --"
        val hostileTerm = "%_x' OR 1=1 --"
        val scopes = listOf(
            MemoryScopeRef(MemoryScope.GLOBAL, ""),
            MemoryScopeRef(MemoryScope.CONVERSATION, hostileScope),
            MemoryScopeRef(MemoryScope.GLOBAL, ""), // duplicates do not widen the predicate
        )
        val s = requireNotNull(MemoryRetrievalQuery.candidates(
            scopes, 1000L, setOf("rust", hostileTerm),
        ))
        assertEquals(listOf("GLOBAL", "", "CONVERSATION", hostileScope, "ACTIVE", "1000", hostileTerm, "rust"), s.args)
        assertEquals(s.args.size, s.sql.count { it == '?' })
        assertTrue(s.sql.contains("(scope_type = ? AND scope_id = ?) OR (scope_type = ? AND scope_id = ?)"))
        assertTrue(s.sql.contains("status = ?"))
        assertTrue(s.sql.contains("(valid_until IS NULL OR valid_until > ?)"))
        assertTrue(s.sql.contains("(pinned <> 0 OR instr(normalized_content, ?) > 0 OR instr(normalized_content, ?) > 0)"))
        assertFalse(s.sql.contains(hostileScope))
        assertFalse(s.sql.contains(hostileTerm))
        assertFalse(s.sql.contains("memory_sources"))
        assertFalse(s.sql.contains(" LIMIT "))
    }

    @Test fun emptyTermsSelectPinnedOnly() {
        val s = requireNotNull(MemoryRetrievalQuery.candidates(
            listOf(MemoryScopeRef(MemoryScope.GLOBAL)), 42L, emptySet(),
        ))
        assertTrue(s.sql.contains("pinned <> 0"))
        assertFalse(s.sql.contains("instr("))
        assertEquals(listOf("GLOBAL", "", "ACTIVE", "42"), s.args)
    }

    @Test fun excessiveTermsFallBackToExactEligibilityWithoutTruncation() {
        val terms = (1..65).map { "term$it" }.toSet()
        val s = requireNotNull(MemoryRetrievalQuery.candidates(
            listOf(MemoryScopeRef(MemoryScope.ASSISTANT, "profile-1")), 1000L, terms,
        ))
        assertFalse(s.sql.contains("instr("))
        assertFalse("Must not drop unpinned candidates when the term filter is disabled",
            s.sql.contains("pinned <> 0"))
        assertEquals(listOf("ASSISTANT", "profile-1", "ACTIVE", "1000"), s.args)
        assertTrue(s.sql.contains("(valid_until IS NULL OR valid_until > ?)"))
        assertFalse(s.sql.contains(" LIMIT "))
    }
}

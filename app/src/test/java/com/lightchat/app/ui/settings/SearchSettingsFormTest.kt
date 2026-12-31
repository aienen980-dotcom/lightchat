package com.lightchat.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchSettingsFormTest {

    @Test fun `results accept the inclusive bounds and trim whitespace`() {
        assertEquals(1, SearchSettingsForm.parseResults("1"))
        assertEquals(5, SearchSettingsForm.parseResults(" 5 "))
        assertEquals(8, SearchSettingsForm.parseResults("08"))
        assertNull(SearchSettingsForm.parseResults("0"))
        assertNull(SearchSettingsForm.parseResults("9"))
        assertNull(SearchSettingsForm.parseResults(""))
        assertNull(SearchSettingsForm.parseResults("abc"))
    }

    @Test fun `timeout accepts the inclusive bounds and rejects invalid values`() {
        assertEquals(5, SearchSettingsForm.parseTimeout("5"))
        assertEquals(15, SearchSettingsForm.parseTimeout("15"))
        assertEquals(60, SearchSettingsForm.parseTimeout(" 60 "))
        assertNull(SearchSettingsForm.parseTimeout("4"))
        assertNull(SearchSettingsForm.parseTimeout("61"))
        assertNull(SearchSettingsForm.parseTimeout("-1"))
        assertNull(SearchSettingsForm.parseTimeout(""))
        assertNull(SearchSettingsForm.parseTimeout("1.5"))
    }
}

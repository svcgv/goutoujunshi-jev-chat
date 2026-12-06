package com.jev.probe.overlay

import com.jev.probe.core.kb.Contact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BindingPickerTest {
    @Test
    fun sameNamedContactsRemainDistinguishableAndSelectByExactId() {
        val state = BindingPickerState.create(
            contacts = listOf(
                Contact(id = "contact-a1", name = "同名对象"),
                Contact(id = "contact-b2", name = "同名对象")
            ),
            selectedId = "contact-b2"
        )

        assertEquals("contact-b2", state.selectedOption?.id)
        assertNotEquals(state.options[0].label, state.options[1].label)
        assertTrue(state.options[0].label.contains("contact-a1"))
        assertTrue(state.options[1].label.contains("contact-b2"))

        val reselected = state.select("contact-a1")
        assertEquals("contact-a1", reselected.selectedOption?.id)
        assertEquals(false, reselected.expanded)
    }

    @Test
    fun anEmptyBookStillOffersAUsableNewObjectPath() {
        val state = BindingPickerState.create(emptyList(), selectedId = null)

        assertTrue(state.options.isEmpty())
        assertNull(state.selectedOption)
        assertEquals(BindingSelectionKind.NEW, state.selectionKind)
        assertTrue(state.toggleExpanded().expanded)
    }

    @Test
    fun explicitIdentityAndNameAreRequiredBeforeBinding() {
        val picker = BindingPickerState.create(emptyList(), selectedId = null)
        val draft = BindingDraft("", picker, typedName = "", identityConfirmed = false)

        assertEquals("请勾选确认这是同一对象的一对一会话", draft.validationError())
        assertEquals(
            "请填写对象称呼",
            draft.copy(identityConfirmed = true).validationError()
        )
        val existingDraft = draft.copy(
            picker = BindingPickerState.create(
                listOf(Contact(id = "对象-new", name = "新名字")),
                selectedId = "对象-new"
            ),
            identityConfirmed = true
        )
        assertEquals("对象-new", existingDraft.savedContactId())
        assertEquals("新名字", existingDraft.savedName())
    }

    @Test
    fun aLargeObjectBookKeepsEveryRowReachableThroughThePanelScroll() {
        val contacts = (1..12).map { index ->
            Contact(id = "scroll-$index", name = "滚动对象$index")
        }
        val expanded = BindingPickerState.create(contacts, selectedId = null)
            .toggleExpanded()

        assertTrue(expanded.expanded)
        assertEquals(12, expanded.options.size)
        assertEquals("scroll-12", expanded.options.last().id)
        assertEquals(12, expanded.options.map { it.id }.distinct().size)
    }

    @Test
    fun rebuildingForAConfigurationChangeKeepsTheSelectionButClosesTheList() {
        val picker = BindingPickerState.create(
            listOf(Contact(id = "contact-a1", name = "同名对象")),
            selectedId = "contact-a1"
        ).toggleExpanded()

        val rebuilt = picker.afterConfigurationChange()

        assertEquals("contact-a1", rebuilt.selectedOption?.id)
        assertEquals(false, rebuilt.expanded)
    }
}

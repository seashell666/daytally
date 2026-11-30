package com.beike.daytally.okok;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OkokHomeRulesTest {
    @Test
    public void cardManagerButtonIsKeptWhileOtherHomeBlocksStayCleaned() {
        assertFalse(OkokRules.INSTANCE.shouldHideResource(
                "card_manager_iv", OkokRules.HOME_ACTIVITY));
        assertTrue(OkokRules.INSTANCE.shouldHideResource(
                "punch_cards", OkokRules.HOME_ACTIVITY));
        assertTrue(OkokRules.INSTANCE.shouldHideResource(
                "find_card_container", OkokRules.HOME_ACTIVITY));
    }

    @Test
    public void discoverAndShoppingTabsAreRemovedFromHomeTabBar() {
        assertTrue(OkokRules.INSTANCE.shouldRemoveView(
                "community_rb", OkokRules.HOME_ACTIVITY));
        assertTrue(OkokRules.INSTANCE.shouldRemoveView(
                "find_rb", OkokRules.HOME_ACTIVITY));
        assertFalse(OkokRules.INSTANCE.shouldRemoveView(
                "dynamic_rb", OkokRules.HOME_ACTIVITY));
        assertFalse(OkokRules.INSTANCE.shouldRemoveView(
                "me_rb", OkokRules.HOME_ACTIVITY));
    }

    @Test
    public void onlyTheDisabledIdlessRadioInMainTabIsTreatedAsThePlusSpacer() {
        assertTrue(OkokRules.INSTANCE.shouldHideHomeTabSpacer(
                OkokRules.HOME_ACTIVITY, true, false, false, "main_tab"));
        assertFalse(OkokRules.INSTANCE.shouldHideHomeTabSpacer(
                OkokRules.HOME_ACTIVITY, true, false, true, "main_tab"));
        assertFalse(OkokRules.INSTANCE.shouldHideHomeTabSpacer(
                OkokRules.HOME_ACTIVITY, true, true, false, "main_tab"));
        assertFalse(OkokRules.INSTANCE.shouldHideHomeTabSpacer(
                OkokRules.HOME_ACTIVITY, false, false, false, "main_tab"));
        assertFalse(OkokRules.INSTANCE.shouldHideHomeTabSpacer(
                OkokRules.HOME_ACTIVITY, true, false, false, "other_group"));
    }
}

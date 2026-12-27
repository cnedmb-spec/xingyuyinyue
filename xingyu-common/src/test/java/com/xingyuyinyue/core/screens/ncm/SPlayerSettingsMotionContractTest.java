package com.xingyuyinyue.core.screens.ncm;

import com.xingyuyinyue.core.rendering.ui.motion.SettingsMotion;
import com.xingyuyinyue.testsupport.SettingsMotionContract;
import org.junit.jupiter.api.Test;

class SPlayerSettingsMotionContractTest {
    @Test
    void switchReversesFromTheLastRenderedValue() {
        var knob = SettingsMotion.switchKnob(false);
        SettingsMotionContract.verifySwitch(knob::update);
    }

    @Test
    void listStaggerStopsGrowingAfterTheSixthRow() {
        SettingsMotionContract.verifyStagger(SettingsMotion::itemEnter);
    }
}

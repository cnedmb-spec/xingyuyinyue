package com.xingyuyinyue.core.module.impl;

import com.xingyuyinyue.api.enums.EnumModuleCategory;
import com.xingyuyinyue.api.features.ExtensionModule;
import com.xingyuyinyue.api.interfaces.EventHandler;
import com.xingyuyinyue.api.interfaces.modules.values.BooleanValue;
import com.xingyuyinyue.api.interfaces.modules.values.ModeValue;
import com.xingyuyinyue.core.interfaces.SharedConstants;
import com.xingyuyinyue.core.ncm.music.CloudMusic;
import com.xingyuyinyue.core.ncm.music.Quality;
import com.xingyuyinyue.core.settings.ClientSettings;
import com.xingyuyinyue.core.screens.onboarding.OnboardingManager;

/**
 */
public class OpenNCMScreen extends ExtensionModule implements SharedConstants, EventHandler {

    public OpenNCMScreen() {
        super("星域音乐", "Open 星域音乐 GUI", EnumModuleCategory.MISC);
        this.setEventHandler(this);

        this.addValues(this.quality, this.boundaries, this.lyricDebug);

        this.boundaries.setValueCallback(b -> ClientSettings.SHOW_WIDGET_BOUNDARY = b);
        this.lyricDebug.setValueCallback(b -> ClientSettings.DEBUG_MODE = b);

        this.quality.setValueCallback(str -> {

            for (Quality value : Quality.values()) {
                if (value.getQuality().equalsIgnoreCase(str)) {
                    CloudMusic.quality = value;
                    break;
                }
            }

        });
    }

    public ModeValue quality = api.getValueManager().createModes("Music Quality", "LossLess", new String[] { "Standard", "Higher", "ExHigh", "LossLess", "HiRes", "JyEffect", "Sky", "JyMaster" });
    public BooleanValue boundaries = api.getValueManager().createBoolean("Show UI Widget Boundary", false);
    public BooleanValue lyricDebug = api.getValueManager().createBoolean("Per-word lyrics debug", false);

    @Override
    public void onTick() {
        this.setEnabled(false);
    }

    @Override
    public void onEnabled() {
        OnboardingManager.openPlayerEntry();
    }
}

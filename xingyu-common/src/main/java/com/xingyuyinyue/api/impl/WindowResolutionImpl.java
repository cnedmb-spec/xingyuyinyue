package com.xingyuyinyue.api.impl;

import com.xingyuyinyue.compat.mc.ScaledResolution;
import com.xingyuyinyue.api.interfaces.render.WindowResolution;

public class WindowResolutionImpl implements WindowResolution {

    private final ScaledResolution resolution;

    public WindowResolutionImpl() {
        // 1.8.9: new ScaledResolution(Minecraft.getMinecraft())
        this.resolution = new ScaledResolution();
    }

    @Override
    public int getScaleFactor() {
        return resolution.getScaleFactor();
    }

    @Override
    public int getWidth() {
        return resolution.getScaledWidth();
    }

    @Override
    public int getHeight() {
        return resolution.getScaledHeight();
    }
}

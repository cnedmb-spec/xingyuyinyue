package com.xingyuyinyue.api.impl;

import com.xingyuyinyue.compat.mc.FontRenderer;
import com.xingyuyinyue.api.interfaces.render.Font;
import com.xingyuyinyue.api.interfaces.render.FontUtil;

public class FontUtilImpl implements FontUtil {

    private Font vanillaFont;

    @Override
    public Font getVanillaFont() {
        if (vanillaFont == null) {
            // 1.8.9: new VanillaFont(Minecraft.getMinecraft().fontRendererObj)
            vanillaFont = new VanillaFont(FontRenderer.vanilla());
        }
        return vanillaFont;
    }
}

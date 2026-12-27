package com.xingyuyinyue.api.impl;

import com.xingyuyinyue.api.interfaces.render.RenderUtil;

import java.awt.Color;
import com.xingyuyinyue.render.skija.SkijaGfx;
import com.xingyuyinyue.render.skija.SkijaShapes;

public class RenderUtilImpl implements RenderUtil {

    @Override
    public void drawRect(double x, double y, double width, double height, Color color) {
        SkijaShapes.rect(x, y, x + width, y + height, SkijaGfx.argb(color));
    }
}

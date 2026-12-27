package com.xingyuyinyue.core.rendering;

import com.xingyuyinyue.api.OpenAPI;
import com.xingyuyinyue.api.features.ExtensionScreen;
import com.xingyuyinyue.api.interfaces.EventHandler;
import com.xingyuyinyue.api.interfaces.modules.values.ValueManager;
import com.xingyuyinyue.api.interfaces.render.FontUtil;
import com.xingyuyinyue.api.interfaces.render.GLStateManager;
import com.xingyuyinyue.api.interfaces.render.RenderUtil;
import com.xingyuyinyue.api.interfaces.render.ShaderUtil;
import com.xingyuyinyue.core.management.FontManager;
import com.xingyuyinyue.render.skija.SkijaNatives;
import com.xingyuyinyue.testsupport.ApiHost;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 各组离屏测试独立接管宿主，避免先运行的无界面播放测试影响渲染初始化。 */
abstract class MusicCardRenderFixture {
    private static OpenAPI previous;

    @BeforeAll
    static void fonts() {
        assertTrue(SkijaNatives.ensureLoaded());
        previous = ApiHost.install(new OpenAPI() {
            public void registerEvent(EventHandler handler) { }
            public void unregisterEvent(EventHandler handler) { }
            public void registerFeature(Object feature) { }
            public void displayScreen(ExtensionScreen screen) { }
            public void printMessage(String message) { }
            public ValueManager getValueManager() { return new com.xingyuyinyue.api.impl.ValueManagerImpl(); }
            public GLStateManager getGLStateManager() { return new com.xingyuyinyue.api.impl.GLStateManagerImpl(); }
            public ShaderUtil getShaderUtil() { return null; }
            public FontUtil getFontUtil() { return null; }
            public RenderUtil getRenderUtil() { return null; }
        });
        FontManager.loadFonts();
    }

    @AfterAll
    static void restoreHost() {
        ApiHost.restore(previous);
        previous = null;
    }
}

package com.xingyuyinyue.core.interfaces;

import com.xingyuyinyue.api.Extension;
import com.xingyuyinyue.api.OpenAPI;

/**
 * 各类之间共享的通用常量。
 *
 * 原项目对应 {@code com.xingyuyinyue.api.OpenAPI api = ExtensionEntry.getAPI();}，
 * 此处经 com.xingyuyinyue.api.Extension.getAPI() 适配到本 Mod 的 OpenAPI 单例。
 * 注意：OpenAPI 单例在 {@code XingyuYinyueMod.preInit} 注入，首次加载本接口的实现类
 * （CloudMusic / 各 Widget）必须晚于 preInit，否则 api 会捕获为 null。
 */
public interface SharedConstants {

    OpenAPI api = Extension.getAPI();

}

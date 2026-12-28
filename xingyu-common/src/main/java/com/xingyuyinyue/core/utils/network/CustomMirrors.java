package com.xingyuyinyue.core.utils.network;

import com.xingyuyinyue.core.settings.ConfigPaths;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 组件下载镜像的统一扩展口：分发者可以在不改源码的情况下给任意组件加速。
 *
 * <p>优先级从高到低：
 * <ol>
 *   <li>JVM 参数 {@code -Dxingyu.mirrors.<id>=https://...,https://...}</li>
 *   <li>游戏目录 {@code config/xingyu/mirrors/<id>.txt}（一行一个前缀，{@code #} 开头是注释）</li>
 *   <li>源码内置的 {@code prefixes}（星河自有 Release 优先，原源兜底）</li>
 * </ol>
 * 所有镜像仍然共用钉死的字节数与 SHA-256，给错内容一律拒收。
 */
public final class CustomMirrors {

    private CustomMirrors() {
    }

    public static List<String> resolve(String id, List<String> prefixes) {
        return resolve(id, prefixes, null, null);
    }

    /** 兼容旧版 Skija 专属镜像参数与配置文件，避免「设了却不生效」。 */
    public static List<String> resolve(String id, List<String> prefixes,
                                       String legacyProperty, File legacyFile) {
        var list = new ArrayList<String>();
        String property = System.getProperty("xingyu.mirrors." + id);
        if (legacyProperty != null) {
            String legacy = System.getProperty(legacyProperty);
            if (legacy != null && !legacy.isBlank()) {
                property = property == null || property.isBlank() ? legacy : property + "," + legacy;
            }
        }
        if (property != null && !property.isBlank()) {
            list.addAll(List.of(property.split("[,\\s;]+")));
        }
        File file = new File(ConfigPaths.ONBOARDING.getParentFile(), "mirrors/" + id + ".txt");
        addFile(list, file);
        if (legacyFile != null) addFile(list, legacyFile);
        var out = new ArrayList<String>();
        var seen = new LinkedHashSet<String>();
        for (String raw : list) {
            String prefix = normalize(raw);
            if (prefix != null && seen.add(prefix)) out.add(prefix);
        }
        for (String prefix : prefixes) {
            if (seen.add(prefix)) out.add(prefix);
        }
        return out;
    }

    private static void addFile(List<String> list, File file) {
        if (file == null || !file.isFile()) return;
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) list.add(trimmed);
            }
        } catch (IOException ignored) {
            // 读不到自定义清单就只用内置镜像
        }
    }

    public static String normalize(String raw) {
        String prefix = raw == null ? "" : raw.trim();
        if (!prefix.startsWith("https://") && !prefix.startsWith("http://")) return null;
        return prefix.endsWith("/") ? prefix : prefix + "/";
    }
}

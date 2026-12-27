package com.xingyuyinyue.automix.model;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class FoliaRuntimeSourcesTest {
    @Test void desktopRuntimesUseCfThenOurOwnReleaseMirror() {
        for (String platform : List.of("win32-x64", "darwin-arm64", "linux-x64")) {
            String name = "folia-runtime-" + platform + ".zip";
            assertEquals(List.of(
                    "https://github.com/cnedmb-spec/xingyuyinyue/releases/download/assets-v1/" + name,
                    "https://gh-proxy.com/https://github.com/cnedmb-spec/xingyuyinyue/releases/download/assets-v1/" + name,
                    "https://gh-proxy.com/https://github.com/zihe114514/xingyuyinyue-updates/releases/download/folia-runtime-v1/" + name,
                    "https://file.melodifymc.cc.cd/folia/" + name),
                    FoliaModelManager.downloadSources(name));
        }
    }
}

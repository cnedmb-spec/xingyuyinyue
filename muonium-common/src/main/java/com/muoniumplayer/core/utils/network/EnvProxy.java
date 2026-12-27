package com.muoniumplayer.core.utils.network;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * 让 {@link java.net.http.HttpClient} 遵守 {@code HTTPS_PROXY} / {@code HTTP_PROXY} / {@code NO_PROXY}
 * 环境变量。JDK 的 {@link ProxySelector#getDefault()} 只读 {@code -Dhttps.proxyHost} 系统属性，
 * 不读环境变量；而 Node 22 的 {@code NODE_USE_ENV_PROXY=1} 与本机客户端走的是环境变量，
 * 两边不统一会导致「外部取码工具拿到了 Cookie，却因为 Java 侧连不上账号接口而判登录失败」。
 */
public final class EnvProxy {

    private EnvProxy() {
    }

    /** 返回一个始终优先尊重环境代理的选择器；没配环境代理时退回 JVM 默认选择器。 */
    public static ProxySelector selector() {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                Proxy proxy = fromEnv(uri);
                return proxy != null ? List.of(proxy) : ProxySelector.getDefault().select(uri);
            }

            @Override
            public void connectFailed(URI uri, java.net.SocketAddress address, java.io.IOException failure) {
                ProxySelector fallback = ProxySelector.getDefault();
                if (fallback != null) fallback.connectFailed(uri, address, failure);
            }
        };
    }

    private static Proxy fromEnv(URI uri) {
        String scheme = uri == null || uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri == null || uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) return null;
        // 汽水/抖音是国内直连服务，走用户代理的共享出口 IP 反而更容易触发 Passport 限流。
        if (host.equals("qishui.com") || host.endsWith(".qishui.com")
                || host.equals("douyinpic.com") || host.endsWith(".douyinpic.com")) {
            return Proxy.NO_PROXY;
        }
        if (bypass(host)) return Proxy.NO_PROXY;

        String env = "https".equals(scheme) ? firstOf("HTTPS_PROXY", "https_proxy")
                : "http".equals(scheme) ? firstOf("HTTP_PROXY", "http_proxy") : null;
        if (env == null || env.isBlank()) return null;
        String value = env.trim().replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "").split("/")[0];
        int colon = value.lastIndexOf(':');
        if (colon <= 0 || colon == value.length() - 1) return null;
        try {
            return new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(value.substring(0, colon), Integer.parseInt(value.substring(colon + 1))));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static boolean bypass(String host) {
        String noProxy = firstOf("NO_PROXY", "no_proxy");
        if (noProxy == null || noProxy.isBlank()) return false;
        for (String raw : noProxy.split("[,;\\s]+")) {
            String entry = raw.trim().toLowerCase(Locale.ROOT);
            if (entry.equals("*")) return true;
            if (entry.startsWith(".")) entry = entry.substring(1);
            if (entry.isEmpty()) continue;
            if (host.equals(entry) || host.endsWith("." + entry)) return true;
        }
        return false;
    }

    private static String firstOf(String a, String b) {
        String first = System.getenv(a);
        return first != null && !first.isBlank() ? first : System.getenv(b);
    }
}

package org.imtp.desktop.service;

import javafx.stage.Stage;
import org.imtp.common.packet.body.TokenInfo;

import java.util.concurrent.CompletableFuture;

/**
 * Atlas 统一登录（SSO / OAuth2 / OIDC）扩展接口：
 * <p>
 * 后续对接 Atlas 统一认证中心时，只需实现本接口并在 {@code MainApp} / {@code LoginView} 中注入：
 * <ol>
 *   <li>在 {@link #authenticate(Stage)} 中拉起 Atlas 授权流程（如本地 Loopback + 系统浏览器 PKCE 授权码交换，或内嵌授权页）；</li>
 *   <li>使用授权码换取 IMTP 后端签发的 {@link TokenInfo} 并完成返回的 {@link CompletableFuture}；</li>
 *   <li>{@code LoginView} 会自动接管后续的 Netty 建连与 TCP 通道鉴权，无需改动任何登录界面代码。</li>
 * </ol>
 */
public interface AtlasAuthProvider {

    /**
     * 当前是否已完成 Atlas 统一登录服务端点配置
     */
    boolean isConfigured();

    /**
     * 展示在登录按钮上的提供商名称
     */
    default String displayName() {
        return "Atlas 统一登录";
    }

    /**
     * 发起 Atlas 统一认证并异步返回 IMTP {@link TokenInfo}
     */
    CompletableFuture<TokenInfo> authenticate(Stage ownerStage);

    /**
     * 默认占位实现：未接入 Atlas 前安全返回未配置异常，保留登录页入口与完整调用链路
     */
    static AtlasAuthProvider placeholder() {
        return new AtlasAuthProvider() {
            @Override
            public boolean isConfigured() {
                return false;
            }

            @Override
            public CompletableFuture<TokenInfo> authenticate(Stage ownerStage) {
                return CompletableFuture.failedFuture(
                        new UnsupportedOperationException("Atlas 统一登录入口已预留，配置认证参数后即可一键接入"));
            }
        };
    }
}

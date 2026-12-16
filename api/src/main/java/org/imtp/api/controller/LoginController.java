package org.imtp.api.controller;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.imtp.api.config.security.AuthCookieUtils;
import org.imtp.api.config.security.SecurityProperties;
import org.imtp.common.response.Result;
import org.imtp.common.response.ResultGenerator;
import org.imtp.api.config.security.authentication.email.EmailAuthenticationToken;
import org.imtp.api.config.security.authentication.refreshtoken.RefreshAuthenticationToken;
import org.imtp.api.domain.dto.LoginDTO;
import org.imtp.api.domain.entity.TokenInfo;
import org.imtp.api.service.LoginService;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * @Description
 * @Author ys
 * @Date 2024/7/15 9:26
 */
@RestController
@Slf4j
public class LoginController {

    @Resource
    private LoginService loginService;

    @Resource
    private SecurityProperties securityProperties;

    @PostMapping(path = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Result<?> login(@RequestBody @Validated LoginDTO loginDTO, HttpServletResponse response) {
        TokenInfo tokenInfo;
        switch (loginDTO.getLoginType()) {
            case NORMAL:
                UsernamePasswordAuthenticationToken authenticationToken = new UsernamePasswordAuthenticationToken(loginDTO.getUsername(), loginDTO.getCredential());
                tokenInfo = loginService.login(authenticationToken, loginDTO.getClientType());
                break;
            case EMAIL:
                EmailAuthenticationToken emailAuthenticationToken = new EmailAuthenticationToken(loginDTO.getUsername(), loginDTO.getCredential());
                tokenInfo = loginService.login(emailAuthenticationToken, loginDTO.getClientType());
                break;
            default:
                throw new UnsupportedOperationException("不支持的登录方式:" + loginDTO.getLoginType());
        }
        if (tokenInfo == null) {
            throw new BadCredentialsException("Bad Credentials");
        }
        return ResultGenerator.ok(AuthCookieUtils.applyWebAuthCookiesIfNeeded(response, tokenInfo, securityProperties));
    }

    @GetMapping("/refreshToken")
    public Result<?> refreshToken(HttpServletResponse response) {
        SecurityContext securityContext = SecurityContextHolder.getContext();
        Authentication authentication = securityContext.getAuthentication();
        TokenInfo tokenInfo = null;
        if (authentication instanceof RefreshAuthenticationToken refreshAuthenticationToken) {
            tokenInfo = loginService.login(authentication, refreshAuthenticationToken.getClientType());
        }
        if (tokenInfo == null) {
            throw new BadCredentialsException("Bad Credentials");
        }
        return ResultGenerator.ok(AuthCookieUtils.applyWebAuthCookiesIfNeeded(response, tokenInfo, securityProperties));
    }

}

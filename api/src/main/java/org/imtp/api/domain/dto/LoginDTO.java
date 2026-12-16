package org.imtp.api.domain.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.ClientType;
import org.imtp.api.enums.LoginType;

/**
 * @Description
 * @Author ys
 * @Date 2024/7/15 9:59
 */
@Getter
@Setter
public class LoginDTO {

    private String username;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String credential;

    private LoginType loginType = LoginType.NORMAL;

    private ClientType clientType = ClientType.WEB;
}
